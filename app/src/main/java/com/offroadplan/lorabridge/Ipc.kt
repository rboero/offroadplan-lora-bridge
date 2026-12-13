package com.offroadplan.lorabridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The wire format of docs/IPC.md (v1): our own JSON, never Meshtastic bytes. Unknown fields are ignored. */
object Ipc {
    const val VERSION = 1
    const val WHAT = 1
    const val KEY_VERSION = "v"
    const val KEY_JSON = "json"
    const val MAX_JSON_BYTES = 64 * 1024

    val CANNED = listOf("All OK", "Flat tire", "Stuck", "Need help", "SOS")
    private const val NEEDS_ATTENTION = "Needs attention"
    private val RESOLVED = Regex("""^Resolved: (.{0,30}) \(![0-9a-f]{8}\)$""")

    object Code {
        const val REGION_NEEDS_CONFIRM = "region_needs_confirm"
        const val NODE_NOT_FOUND = "node_not_found"
        const val NOT_BONDED = "not_bonded"
        const val WRONG_NODE = "wrong_node"
        const val PAIRING_FAILED = "pairing_failed"
        const val WRITE_FAILED = "write_failed"
        const val NOT_CONNECTED = "not_connected"
        const val NOT_ALLOWED = "not_allowed"
        const val BAD_REQUEST = "bad_request"
        const val UNSUPPORTED_VERSION = "unsupported_version"
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** A client message, or null when it is not a JSON object with a `type`. */
    fun parse(text: String): JsonObject? {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return null
        val element = try {
            json.parseToJsonElement(text)
        } catch (e: Exception) {
            return null
        }
        val obj = element as? JsonObject ?: return null
        return obj.takeIf { it["type"].str() != null }
    }

    /** Whether [text] is one of the texts `send_text` may carry (contract 5.6). */
    fun allowedText(text: String): Boolean =
        text in CANNED || text == NEEDS_ATTENTION ||
            (RESOLVED.matches(text) && RESOLVED.find(text)!!.groupValues[1].toByteArray(Charsets.UTF_8).size <= 30)

    fun message(type: String, vararg fields: Pair<String, Any?>): String =
        JsonObject(mapOf("type" to JsonPrimitive(type)) + fields.filter { it.second != null }.associate { it.first to toJson(it.second) }).toString()

    fun error(code: String, requestId: String? = null): String = message("error", "request_id" to requestId, "code" to code)

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is List<*> -> JsonArray(value.map(::toJson))
        is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJson(it.value) })
        else -> JsonPrimitive(value.toString())
    }

    fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
}
