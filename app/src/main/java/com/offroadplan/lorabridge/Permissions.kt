package com.offroadplan.lorabridge

import android.Manifest

/**
 * The runtime permissions the bridge needs, by Android version: Nearby devices (scan, connect) from 12, Notifications from
 * 13. Android 8 to 11 take Bluetooth at install time. Plain functions, so the rules are tested without a phone.
 */
object Permissions {
    /** Every permission the bridge asks for at [sdk]. */
    fun wanted(sdk: Int): List<String> = buildList {
        if (sdk >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
        if (sdk >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** What is still to be granted. */
    fun missing(sdk: Int, granted: (String) -> Boolean): List<String> = wanted(sdk).filterNot(granted)

    /**
     * After a request: the page of the app's settings is needed when the system answered nothing at all ([noAnswer]: a
     * cancelled request, or one that could not be shown), or when what is missing can no longer be asked for
     * ([rationale] false: refused for good).
     */
    fun needsSettings(noAnswer: Boolean, left: List<String>, rationale: (String) -> Boolean): Boolean =
        left.isNotEmpty() && (noAnswer || left.none(rationale))

    /** The two lines the screen shows, so a rider (and we) can see what is missing. */
    fun summary(sdk: Int, granted: (String) -> Boolean): String {
        if (wanted(sdk).isEmpty()) return "Permissions: nothing to allow on this Android version."
        fun state(vararg names: String): String = if (names.all(granted)) "allowed" else "NOT allowed"
        val nearby = if (sdk >= 31) "Nearby devices: " + state(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else null
        val notifications = if (sdk >= 33) "Notifications: " + state(Manifest.permission.POST_NOTIFICATIONS) else null
        return listOfNotNull(nearby, notifications).joinToString("\n")
    }
}
