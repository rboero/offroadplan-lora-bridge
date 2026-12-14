package com.offroadplan.lorabridge

/** What the last scan did, for the bridge's own screen and the log: when, which pass found what, and any Android error. */
data class ScanReport(
    val at: Long,
    /** Names (or "(no name)") of the radios the filtered pass saw. */
    val filtered: List<String>,
    /** Everything the unfiltered fallback saw (names), empty when it did not run. */
    val unfiltered: List<String> = emptyList(),
    val fallbackRan: Boolean = false,
    /** Android's ScanCallback error code, null when the scan itself ran. */
    val error: Int? = null,
    /** Meshtastic nodes the system already holds (paired, or connected to some app), with their address: they may not advertise. */
    val known: List<String> = emptyList(),
) {
    fun describe(time: String): String = buildString {
        append("Last scan $time: ")
        if (error != null) append("failed, ${errorName(error)}. ")
        append(if (filtered.isEmpty()) "no node by service" else "nodes by service: ${filtered.joinToString()}")
        if (fallbackRan) append("; by name: ${if (unfiltered.isEmpty()) "nothing at all" else unfiltered.joinToString()}")
        append(if (known.isEmpty()) "; none paired or connected at system level" else "; paired or connected: ${known.joinToString()}")
        append(".")
    }

    companion object {
        /** A Meshtastic node's BLE name starts with this ("Meshtastic 5cd0"). */
        fun looksLikeNode(name: String?) = name?.startsWith("Meshtastic") == true

        fun errorName(code: Int) = when (code) {
            1 -> "already started (1)"
            2 -> "app registration failed (2)"
            3 -> "internal error (3)"
            4 -> "scanning not supported (4)"
            5 -> "out of hardware resources (5)"
            6 -> "scanning too frequently (6)"
            100 -> "Bluetooth is off or has no scanner (100)"
            101 -> "permission refused (101)"
            else -> "code $code"
        }
    }
}
