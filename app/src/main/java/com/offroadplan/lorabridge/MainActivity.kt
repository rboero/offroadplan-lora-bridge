package com.offroadplan.lorabridge

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** The bridge's own screen: permissions, the link state, and the one place the rider confirms the radio region. */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var info: TextView
    private lateinit var confirm: Button
    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Bridge.init(this)
        info = TextView(this).apply { setPadding(0, 0, 0, 48) }
        confirm = Button(this).apply {
            text = "Set the radio region to EU 868"
            setOnClickListener { Bridge.gateway.confirmRegion(); refresh() }
        }
        val allow = Button(this).apply { text = "Allow Bluetooth and notifications"; setOnClickListener { askPermissions() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(info); addView(allow); addView(confirm)
        })
    }

    override fun onResume() { super.onResume(); main.post(tick) }
    override fun onPause() { super.onPause(); main.removeCallbacks(tick) }

    private fun askPermissions() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
    }

    private fun refresh() {
        val node = Bridge.gateway.node
        val pending = Bridge.gateway.pendingRegion
        info.text = "OffroadPlan LoRa Bridge ${BuildConfig.VERSION_NAME}\n\n" +
            (if (node.isReady) "Node connected (${node.firmware ?: "firmware unknown"})." else "No node connected.") + "\n\n" +
            (if (pending != null) "The node's radio region is $pending. Trip tracking needs EU 868 (Europe). Tap the button only if you are using the radio in Europe." else "") +
            "\n\nWorks with Meshtastic® nodes. Not affiliated with the Meshtastic project.\nGPL-3.0. Source: https://github.com/rboero/offroadplan-lora-bridge\nThis app has no internet access."
        confirm.visibility = if (pending != null) android.view.View.VISIBLE else android.view.View.GONE
    }
}
