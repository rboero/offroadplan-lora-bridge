package com.offroadplan.lorabridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.offroadplan.lorabridge.Ipc.str
import com.offroadplan.lorabridge.ble.BleNode
import com.offroadplan.lorabridge.node.NodeSession
import com.offroadplan.lorabridge.node.Snapshots
import kotlinx.serialization.json.JsonObject

/** Turns the IPC requests into Bluetooth and Meshtastic work, and the node's events into IPC events. */
@SuppressLint("MissingPermission")
class RadioGateway(private val context: Context, private val snapshots: Snapshots, private val publish: (String) -> Unit) : NodeGateway {
    private val main = Handler(Looper.getMainLooper())
    private val handles = HashMap<String, BluetoothDevice>()
    private var session: NodeSession = newSession()
    private val ble = BleNode(context, { bytes -> session.onFromRadio(bytes); changed?.invoke() }, { up -> if (!up) session = newSession(); publish(status()); changed?.invoke() })
    private var pendingIdentify: ((Boolean) -> Unit)? = null

    /** The screen listens for the region wait and the connection. */
    var changed: (() -> Unit)? = null
    val pendingRegion: String? get() = session.pendingConfirm
    fun confirmRegion() { session.confirmRegion(); changed?.invoke() }
    val node get() = session

    private fun newSession(): NodeSession = NodeSession(object : com.offroadplan.lorabridge.node.NodeTransport {
        override val bonded get() = ble.bonded
        override fun write(toRadio: ByteArray) = ble.write(toRadio)
    }, snapshots, publish)

    private fun allowed(): Boolean = Build.VERSION.SDK_INT < 31 ||
        (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)

    override fun status(): String = session.status(BuildConfig.VERSION_NAME)

    override fun stop() { ble.close(); session = newSession(); changed?.invoke() }

    override fun handle(type: String, message: JsonObject, reply: (String) -> Unit) {
        val id = message["request_id"].str()
        fun fail(code: String) = reply(Ipc.error(code, id))
        if (!allowed()) return fail(Ipc.Code.NOT_CONNECTED)
        when (type) {
            "scan" -> ble.scan(SCAN_MS) { results ->
                handles.clear()
                val list = results.mapIndexed { i, r -> handles["h$i"] = r.device; mapOf("handle" to "h$i", "label" to (r.device.name ?: "Meshtastic"), "rssi" to r.rssi) }
                reply(Ipc.message("found", "request_id" to id, "devices" to list))
            }
            "identify" -> {
                val device = handles[message["handle"].str()] ?: return fail(Ipc.Code.NODE_NOT_FOUND)
                ble.connect(device) { ok ->
                    if (!ok) return@connect fail(if (device.bondState == BluetoothDevice.BOND_BONDED) Ipc.Code.NOT_CONNECTED else Ipc.Code.PAIRING_FAILED)
                    session = newSession()
                    session.start()
                    waitReady(20) { ready -> if (ready) reply(session.identity(id)) else fail(Ipc.Code.NOT_CONNECTED) }
                }
            }
            "set_names" -> done(reply, id, "done", session.setNames(message["node_num"].str()!!.toLong(), message["radio_name"].str()!!, message["tag"].str()!!))
            "prepare" -> {
                val err = session.prepare(message)
                if (err == null) done(reply, id, "prepared", null, "node_num" to session.myNum)
                else fail(err)
                changed?.invoke()
            }
            "clear" -> {
                val num = message["node_num"].str()!!.toLong()
                // Out of range: nothing is written and the answer says so; OffroadPlan asks again when the node is back.
                if (!ble.connected || session.myNum != num) reply(Ipc.message("cleared", "request_id" to id, "node_num" to num, "ok" to false, "pending" to true))
                else {
                    val err = session.clear(num)
                    reply(Ipc.message("cleared", "request_id" to id, "node_num" to num, "ok" to (err == null), "pending" to false, "error" to err))
                }
            }
            "send_text" -> done(reply, id, "sent", session.sendText(message["text"].str()!!))
        }
    }

    private fun done(reply: (String) -> Unit, id: String?, type: String, err: String?, vararg extra: Pair<String, Any?>) =
        reply(Ipc.message(type, "request_id" to id, "ok" to (err == null), "error" to err, *extra))

    private fun waitReady(seconds: Int, then: (Boolean) -> Unit) {
        if (session.isReady) return then(true)
        if (seconds <= 0 || !ble.connected) return then(false)
        main.postDelayed({ waitReady(seconds - 1, then) }, 1000)
    }

    private companion object { const val SCAN_MS = 8000L }
}
