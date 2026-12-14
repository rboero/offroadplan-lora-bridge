package com.offroadplan.lorabridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
    private lateinit var allow: Button
    private lateinit var cancelWait: Button
    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Bridge.init(this)
        info = TextView(this).apply { setPadding(0, 0, 0, 48) }
        cancelWait = Button(this).apply {
            text = "Cancel waiting for the radio"
            visibility = android.view.View.GONE
            setOnClickListener { Bridge.gateway.cancelWait(); refresh() }
        }
        confirm = Button(this).apply {
            text = "Set the radio region to EU 868"
            setOnClickListener { Bridge.gateway.confirmRegion(); refresh() }
        }
        allow = Button(this).apply { text = "Allow Bluetooth and notifications"; setOnClickListener { askPermissions() } }
        // Always there: where the request shows nothing (asked and refused before, or a system that hides it), the switches are here.
        val settings = Button(this).apply { text = "Open this app's permission settings"; setOnClickListener { openSettings() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(info); addView(cancelWait); addView(allow); addView(settings); addView(confirm)
        })
    }

    override fun onResume() { super.onResume(); main.post(tick) }
    override fun onPause() { super.onPause(); main.removeCallbacks(tick) }

    private fun missing() = Permissions.missing(Build.VERSION.SDK_INT) { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askPermissions() {
        val missing = missing()
        if (missing.isEmpty()) { refresh(); return }
        // The request shows nothing on some systems once it was refused: the result then comes at once, and says so.
        requestPermissions(missing.toTypedArray(), REQUEST)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST) return
        val left = missing()
        refresh()
        // Nothing answered (cancelled, or no dialog was possible), or refused with no way to ask again: the settings page.
        if (left.isNotEmpty() && Permissions.needsSettings(permissions.isEmpty() || grantResults.isEmpty(), left) { shouldShowRequestPermissionRationale(it) }) openSettings()
    }

    private fun openSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun refresh() {
        val node = Bridge.gateway.node
        val pending = Bridge.gateway.pendingRegion
        info.text = "OffroadPlan LoRa Bridge ${BuildConfig.VERSION_NAME}\n\n" +
            (if (node.isReady) "Node connected (${node.firmware ?: "firmware unknown"})." else Bridge.gateway.waitingFor?.let { "Waiting for the radio $it… (it connects as soon as it is on and free)" } ?: "No node connected.") + "\n\n" +
            Permissions.summary(Build.VERSION.SDK_INT) { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } + "\n\n" +
            (Bridge.gateway.lastScan?.let { it.describe(android.text.format.DateFormat.format("HH:mm:ss", it.at).toString()) + "\n\n" } ?: "No scan yet.\n\n") +
            (if (pending != null) "The node's radio region is $pending. Trip tracking needs EU 868 (Europe). Tap the button only if you are using the radio in Europe." else "") +
            "\n\nWorks with Meshtastic® nodes. Not affiliated with the Meshtastic project.\nGPL-3.0. Source: https://github.com/rboero/offroadplan-lora-bridge\nThis app has no internet access."
        // Nothing left to allow: the button goes (the status lines above say so).
        cancelWait.visibility = if (Bridge.gateway.waitingFor != null) android.view.View.VISIBLE else android.view.View.GONE
        allow.visibility = if (missing().isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        confirm.visibility = if (pending != null) android.view.View.VISIBLE else android.view.View.GONE
    }

    private companion object { const val REQUEST = 1 }
}
