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

    private val core get() = Bridge.core

    override fun onCreate() {
        Bridge.init(this)
        core.onSession = { up ->
            sessionUp = up
            if (up) {
                try { startForegroundService(Intent(this, BridgeService::class.java)) } catch (e: RuntimeException) { /* not allowed now: the bound link still works, without the notification */ }
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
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

    private fun foreground() {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "LoRa node link", android.app.NotificationManager.IMPORTANCE_LOW))
        val open = android.app.PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        val n = android.app.Notification.Builder(this, CHANNEL).setContentTitle("OffroadPlan LoRa Bridge")
            .setContentText("Keeping the link to your LoRa node").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setContentIntent(open).build()
        startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    /** Another app can start this exported service: only the start our own hello caused gets a notification. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (sessionUp) {
            try { foreground() } catch (e: RuntimeException) { stopSelf() /* e.g. Bluetooth permission not granted yet on Android 14+: an unpromoted start must end */ }
        }
        return START_NOT_STICKY
    }

    private companion object {
        const val CHANNEL = "link"
        @Volatile var sessionUp = false
    }
}
