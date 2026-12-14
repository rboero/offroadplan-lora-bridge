package com.offroadplan.lorabridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.util.Log
import com.offroadplan.lorabridge.ScanReport
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.offroadplan.lorabridge.node.NodeTransport
import java.util.UUID

/** The Meshtastic GATT service (contract 5.2). One node at a time; every call runs on the main thread. */
@SuppressLint("MissingPermission") // the screen asks for BLUETOOTH_SCAN and BLUETOOTH_CONNECT; the gateway checks before calling
class BleNode(private val context: Context, private val onFromRadio: (ByteArray) -> Unit, private val onLink: (Boolean) -> Unit) : NodeTransport {
    private val main = Handler(Looper.getMainLooper())
    private val adapter get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var toRadio: BluetoothGattCharacteristic? = null
    private var fromRadio: BluetoothGattCharacteristic? = null
    private var draining = false
    private var wantDrain = false
    private val ops = ArrayDeque<() -> Boolean>()
    private var busy = false
    private var connectDone: ((Boolean) -> Unit)? = null
    private var linkUp = false
    private var bondReceiver: BroadcastReceiver? = null
    private val waiters = mutableListOf<(Boolean) -> Unit>()
    private val watchdog = Runnable { fail() }

    /** Counts each new link, so an answer or a bond from an older attempt can never act on the current one. */
    var generation = 0; private set

    override val bonded: Boolean get() = device?.bondState == BluetoothDevice.BOND_BONDED
    val connected: Boolean get() = gatt != null && linkUp

    // ---- scan ----

    /** Android 8 to 11 cannot scan without the location permission, which this app never asks for: it lists the already-paired nodes instead. */
    fun pairedNodes(): List<BluetoothDevice> = if (Build.VERSION.SDK_INT >= 31) emptyList() else adapter?.bondedDevices.orEmpty().filter { it.name?.startsWith("Meshtastic") == true }

    /**
     * Looks for nodes for [millis] by their service UUID; when that finds none (and Android did not refuse the scan), once
     * more without a filter, keeping only names that start with "Meshtastic". Every step is logged under "lorabridge" and
     * reported in a [ScanReport].
     */
    /** Meshtastic nodes the system already knows: paired (any Android) or connected through some app. They can stop advertising. */
    @android.annotation.SuppressLint("MissingPermission")
    fun knownNodes(): List<BluetoothDevice> {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val connected = try { manager.getConnectedDevices(android.bluetooth.BluetoothProfile.GATT) } catch (e: SecurityException) { emptyList() }
        val bonded = try { adapter?.bondedDevices.orEmpty() } catch (e: SecurityException) { emptySet() }
        return (bonded + connected).filter { ScanReport.looksLikeNode(it.name) }.distinctBy { it.address }
    }

    fun scan(millis: Long, clock: () -> Long = System::currentTimeMillis, done: (List<ScanResult>, ScanReport) -> Unit) {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.w(TAG, "scan: no BLE scanner (Bluetooth off or not available)")
            return done(emptyList(), ScanReport(clock(), emptyList(), error = NO_SCANNER))
        }
        pass(scanner, millis, ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()) { byService, error ->
            Log.i(TAG, "scan by service: ${byService.size} found, error=$error")
            val names = byService.values.map { named(it) }
            if (byService.isNotEmpty() || error != null) {
                return@pass done(byService.values.toList(), ScanReport(clock(), names, error = error))
            }
            pass(scanner, millis, null) { all, error2 ->
                val seen = all.values.map { named(it) }
                val nodes = all.values.filter { ScanReport.looksLikeNode(it.scanRecord?.deviceName ?: it.device.name) }
                Log.i(TAG, "scan by name: ${all.size} devices seen, ${nodes.size} look like nodes, error=$error2, names=$seen")
                done(nodes, ScanReport(clock(), emptyList(), seen.distinct().take(20), fallbackRan = true, error = error2))
            }
        }
    }

    /** The name a result shows, or "(no name AA:BB:..)" so an unnamed one can be matched by its address. */
    private fun named(r: ScanResult) = r.scanRecord?.deviceName ?: r.device.name ?: "(no name ${r.device.address})"

    private fun pass(scanner: android.bluetooth.le.BluetoothLeScanner, millis: Long, filter: ScanFilter?, finished: (Map<String, ScanResult>, Int?) -> Unit) {
        val found = LinkedHashMap<String, ScanResult>()
        var error: Int? = null
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { found[result.device.address] = result }
            override fun onScanFailed(errorCode: Int) { error = errorCode; Log.w(TAG, "scan failed: ${ScanReport.errorName(errorCode)}") }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(if (filter == null) null else listOf(filter), settings, callback)
        } catch (e: SecurityException) {
            Log.w(TAG, "scan refused: ${e.message}")
            return finished(emptyMap(), SECURITY)
        }
        main.postDelayed({ try { scanner.stopScan(callback) } catch (e: SecurityException) { } ; finished(found, error) }, millis)
    }

    // ---- connect: bond first (PIN pairing is the system's), then GATT ----

    fun connect(target: BluetoothDevice, done: (Boolean) -> Unit) {
        close()
        device = target
        val mine = ++generation
        if (target.bondState == BluetoothDevice.BOND_BONDED) return openGatt(target, done)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (d?.address != target.address) return
                val state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                if (state != BluetoothDevice.BOND_BONDED && state != BluetoothDevice.BOND_NONE) return
                context.unregisterReceiver(this); bondReceiver = null
                // A newer identify (or a stop) took over while the rider was typing the PIN: this one ends here.
                if (mine != generation) return done(false)
                if (state == BluetoothDevice.BOND_BONDED) openGatt(target, done) else done(false)
            }
        }
        bondReceiver = receiver
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        if (!target.createBond()) { bondReceiver = null; context.unregisterReceiver(receiver); done(false) }
    }

    /**
     * A node already paired is connected with autoConnect: Android keeps trying and connects the moment the node
     * advertises again (no 30 s timeout), until [WAIT_CAP_MS] or a cancel. [waitingFor] names it meanwhile.
     */
    private fun openGatt(target: BluetoothDevice, done: (Boolean) -> Unit) {
        connectDone = done
        val auto = target.bondState == BluetoothDevice.BOND_BONDED
        waitingFor = if (auto) (target.name ?: target.address) else null
        Log.i(TAG, "connect ${target.address} autoConnect=$auto")
        gatt = target.connectGatt(context, auto, callback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) return finishConnect(false)
        if (auto) main.postDelayed(waitCap, WAIT_CAP_MS)
    }

    /** The name of the node this bridge is waiting for (autoConnect pending), else null. */
    @Volatile var waitingFor: String? = null; private set
    private val waitCap = Runnable { Log.i(TAG, "wait for the node gave up"); if (connectDone != null) fail() }

    /** The rider cancelled "waiting for the radio": the attempt ends as a failed connect. */
    fun cancelWait() {
        if (connectDone == null) return
        Log.i(TAG, "wait for the node cancelled")
        close(); finishConnect(false)
    }

    private fun finishConnect(ok: Boolean) {
        main.removeCallbacks(waitCap); waitingFor = null
        val d = connectDone; connectDone = null
        d?.invoke(ok)
    }

    fun close() {
        generation++
        bondReceiver?.let { try { context.unregisterReceiver(it) } catch (e: IllegalArgumentException) { } }; bondReceiver = null
        linkUp = false
        main.removeCallbacks(watchdog)
        ops.clear(); busy = false; draining = false; wantDrain = false
        gatt?.close(); gatt = null; toRadio = null; fromRadio = null
        val w = waiters.toList(); waiters.clear()
        w.forEach { it(false) }
    }

    /** One failed GATT step ends the link: nothing queued behind it may reach the node. */
    private fun fail() { val wasUp = linkUp; close(); onLink(false); if (!wasUp) finishConnect(false) }

    /** Calls [done] with true once every queued write has reached the node, or false if the link failed first. */
    fun whenIdle(done: (Boolean) -> Unit) {
        if (gatt == null) return done(false)
        if (ops.isEmpty() && !busy) done(true) else waiters += done
    }

    // ---- NodeTransport ----

    override fun write(toRadio: ByteArray): Boolean {
        val g = gatt ?: return false
        val c = this.toRadio ?: return false
        if (!bonded) return false
        enqueue {
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, toRadio, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
            else { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; @Suppress("DEPRECATION") run { c.value = toRadio; g.writeCharacteristic(c) } }
        }
        return true
    }

    /** Reads FromRadio until it answers empty (contract 5.2); called after the handshake write and on each FromNum notify. */
    fun drain() {
        if (draining) { wantDrain = true; return }
        val g = gatt ?: return
        val c = fromRadio ?: return
        draining = true
        enqueue { g.readCharacteristic(c) }
    }

    // ---- GATT operation queue: Android allows one at a time ----

    private fun enqueue(op: () -> Boolean) { ops.addLast(op); next() }

    private fun next() {
        if (busy) return
        val op = ops.removeFirstOrNull() ?: run {
            val w = waiters.toList(); waiters.clear(); w.forEach { it(true) }
            return
        }
        busy = true
        main.removeCallbacks(watchdog); main.postDelayed(watchdog, OP_TIMEOUT_MS)
        if (!op()) fail()
    }

    private fun opDone() { main.removeCallbacks(watchdog); busy = false; next() }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post g.close()
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!g.requestMtu(512)) g.discoverServices()
                } else {
                    fail()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { main.post { if (g === gatt) g.discoverServices() } }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                val s = g.getService(SERVICE)
                toRadio = s?.getCharacteristic(TO_RADIO); fromRadio = s?.getCharacteristic(FROM_RADIO)
                val num = s?.getCharacteristic(FROM_NUM)
                if (toRadio == null || fromRadio == null || num == null) { close(); return@post finishConnect(false) }
                g.setCharacteristicNotification(num, true)
                val cccd = num.getDescriptor(CCCD)
                enqueue {
                    if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0
                    else { @Suppress("DEPRECATION") run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) } }
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { if (g !== gatt) return@post; if (status != BluetoothGatt.GATT_SUCCESS) return@post fail(); opDone(); if (connectDone != null) { linkUp = true; onLink(true); finishConnect(true) } }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { if (g !== gatt) return@post; if (status != BluetoothGatt.GATT_SUCCESS) fail() else opDone() }
        }

        @Deprecated("API 33 uses the value overload")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION") handleRead(g, c.value, status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) = handleRead(g, value, status)

        @Deprecated("API 33 uses the value overload")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { main.post { drain() } }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { main.post { drain() } }
    }

    private fun handleRead(g: BluetoothGatt, value: ByteArray?, status: Int) {
        main.post {
            if (g !== gatt) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) return@post fail()
            opDone()
            if (value != null && value.isNotEmpty()) {
                onFromRadio(value)
                val c = fromRadio
                if (c != null) enqueue { g.readCharacteristic(c) }
            } else {
                draining = false
                if (wantDrain) { wantDrain = false; drain() }
            }
        }
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
        val TO_RADIO: UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
        val FROM_RADIO: UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
        val FROM_NUM: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
        const val OP_TIMEOUT_MS = 10_000L
        const val WAIT_CAP_MS = 5 * 60_000L
        const val TAG = "lorabridge"
        /** Our own codes beside Android's ScanCallback ones (1 to 6). */
        const val NO_SCANNER = 100
        const val SECURITY = 101
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
