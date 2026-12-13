package com.offroadplan.lorabridge

import android.content.Context
import android.util.Base64
import com.offroadplan.lorabridge.node.Snapshots

/** The one live bridge of this process, shared by the service and the screen. */
object Bridge {
    lateinit var core: BridgeCore; private set
    lateinit var gateway: RadioGateway; private set

    @Synchronized fun init(context: Context) {
        if (::core.isInitialized) return
        val app = context.applicationContext
        gateway = RadioGateway(app, PrefsSnapshots(app)) { core.publish(it) }
        core = BridgeCore(gateway)
    }
}

/** The rider's own node settings, kept in the app's private storage until `clear` gives them back. */
class PrefsSnapshots(context: Context) : Snapshots {
    private val prefs = context.getSharedPreferences("snapshots", Context.MODE_PRIVATE)
    override fun get(nodeNum: Long): ByteArray? = prefs.getString(nodeNum.toString(), null)?.let { Base64.decode(it, Base64.NO_WRAP) }
    override fun put(nodeNum: Long, bytes: ByteArray) { prefs.edit().putString(nodeNum.toString(), Base64.encodeToString(bytes, Base64.NO_WRAP)).commit() }
    override fun remove(nodeNum: Long) { prefs.edit().remove(nodeNum.toString()).commit() }
}
