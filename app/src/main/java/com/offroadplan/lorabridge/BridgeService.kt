package com.offroadplan.lorabridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger

/**
 * The one exported service (docs/IPC.md): a Messenger carrying our own JSON. Every message is checked against the
 * caller's signing certificate before anything is answered.
 */
class BridgeService : Service() {
    private lateinit var trust: Trust
    private lateinit var messenger: Messenger

    override fun onCreate() {
        trust = CertTrust(packageManager, BuildConfig.OFFROADPLAN_CERT_SHA256)
        messenger = Messenger(Handler(Looper.getMainLooper()) { msg -> handle(msg); true })
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onUnbind(intent: Intent): Boolean {
        core.clientGone()
        return false
    }

    private fun handle(msg: Message) {
        val to = msg.replyTo ?: return // nowhere to answer: nothing to do, and no session starts
        val reply: (String) -> Unit = { json ->
            try {
                to.send(Message.obtain(null, Ipc.WHAT).apply { data = Bundle().apply { putInt(Ipc.KEY_VERSION, Ipc.VERSION); putString(Ipc.KEY_JSON, json) } })
            } catch (e: android.os.RemoteException) {
                // The caller went away before the answer: its session ends.
                core.clientGone()
            }
        }
        if (msg.what != Ipc.WHAT) return
        val data = msg.data
        core.onMessage(trust.isTrusted(msg.sendingUid), msg.sendingUid, data.getInt(Ipc.KEY_VERSION, 0), data.getString(Ipc.KEY_JSON).orEmpty(), reply)
    }

    private companion object {
        // The Bluetooth side plugs in here; until then the bridge answers honestly that no node is connected.
        val core = BridgeCore(NoNodeGateway)
    }
}

/** No Bluetooth yet: every node request says so. */
object NoNodeGateway : NodeGateway {
    override fun handle(type: String, message: kotlinx.serialization.json.JsonObject, reply: (String) -> Unit) {
        reply(Ipc.error(Ipc.Code.NOT_CONNECTED, message["request_id"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }))
    }
    override fun stop() = Unit
    override fun status(): String = Ipc.message(
        "status", "bridge_version" to BuildConfig.VERSION_NAME, "connected" to false,
        "checks" to mapOf("region_ok" to false, "preset_ok" to false, "channel_ok" to false),
    )
}
