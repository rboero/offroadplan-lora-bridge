package com.offroadplan.lorabridge

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** The bridge's own small screen. For now: what it is, its licence and where the source is. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            setPadding(48, 96, 48, 48)
            text = "OffroadPlan LoRa Bridge ${BuildConfig.VERSION_NAME}\n\nWorks with Meshtastic® nodes. Not affiliated with the Meshtastic project.\n\n" +
                "GPL-3.0. Source: https://github.com/rboero/offroadplan-lora-bridge\n\nThis app has no internet access."
        })
    }
}
