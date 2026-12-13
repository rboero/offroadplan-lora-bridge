package com.offroadplan.lorabridge

import com.offroadplan.lorabridge.Ipc.str
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** What the bridge does to the node. The Bluetooth and Meshtastic side implements it; the core only validates and routes. */
interface NodeGateway {
    /** [type] is scan, identify, set_names, prepare, clear or send_text; [message] is already validated. */
    fun handle(type: String, message: JsonObject, reply: (String) -> Unit)

    /** `stop`: drop the node and end the foreground service. */
    fun stop()

    /** The `status` message for the local node. */
    fun status(): String
}

/** The IPC rules of docs/IPC.md, free of Android so they are unit-tested: trust, order, validation, buffering. */
class BridgeCore(private val gateway: NodeGateway, private val bufferMax: Int = 2000) {
    /** Called with true when a client says hello and false when its session ends (the service keeps its notification in step). */
    var onSession: ((Boolean) -> Unit)? = null
    private var client: ((String) -> Unit)? = null
    private var clientUid = -1
    private val buffer = ArrayDeque<String>()

    /** Handles one message from a caller. [reply] is that message's `replyTo`. */
    @Synchronized fun onMessage(trusted: Boolean, uid: Int, version: Int, text: String, reply: (String) -> Unit) {
        if (!trusted) return reply(Ipc.error(Ipc.Code.NOT_ALLOWED))
        if (version > Ipc.VERSION) return reply(Ipc.error(Ipc.Code.UNSUPPORTED_VERSION))
        if (version < 1) return reply(Ipc.error(Ipc.Code.BAD_REQUEST))
        val message = Ipc.parse(text)
        val type = message?.get("type").str()
        val requestId = message?.get("request_id").str()
        if (type == "hello") {
            // A hello names the one client the buffer and the live events go to; it needs a version to say.
            if (message!!["app_version"].str() == null) return reply(Ipc.error(Ipc.Code.BAD_REQUEST))
            client = reply
            clientUid = uid
            onSession?.invoke(true)
            reply(gateway.status())
            while (buffer.isNotEmpty()) reply(buffer.removeFirst())
            return
        }
        // Nothing is answered, or sent, until a hello arrives, and only the sender of that hello is served.
        if (client == null) return
        if (uid != clientUid) return reply(Ipc.error(Ipc.Code.NOT_ALLOWED, requestId))
        if (message == null || type == null) return reply(Ipc.error(Ipc.Code.BAD_REQUEST))
        client = reply
        when (type) {
            "stop" -> {
                while (buffer.isNotEmpty()) reply(buffer.removeFirst())
                gateway.stop()
                client = null
                clientUid = -1
                onSession?.invoke(false)
            }
            "scan", "identify", "set_names", "clear", "prepare", "send_text" ->
                if (!valid(type, message)) reply(Ipc.error(Ipc.Code.BAD_REQUEST, requestId))
                else try { gateway.handle(type, message, reply) } catch (e: RuntimeException) { reply(Ipc.error(Ipc.Code.BAD_REQUEST, requestId)) }
            else -> reply(Ipc.error(Ipc.Code.BAD_REQUEST, requestId))
        }
    }

    /** Something the node heard: sent to the bound client, else kept (oldest dropped past [bufferMax]). */
    @Synchronized fun publish(event: String) {
        val c = client
        if (c != null) c(event) else {
            buffer.addLast(event)
            while (buffer.size > bufferMax) buffer.removeFirst()
        }
    }

    /** The client went away (unbound): later events are kept again. */
    @Synchronized fun clientGone() {
        client = null
        clientUid = -1
        onSession?.invoke(false)
    }

    @Synchronized fun buffered(): Int = buffer.size

    private fun valid(type: String, m: JsonObject): Boolean {
        if (m["request_id"].str() == null) return false
        return when (type) {
            "scan" -> true
            "identify" -> m["handle"].str() != null
            "clear" -> number(m["node_num"])
            "set_names" -> number(m["node_num"]) &&
                (m["radio_name"].str()?.toByteArray(Charsets.UTF_8)?.size ?: Int.MAX_VALUE) <= 39 &&
                (m["tag"].str()?.length ?: Int.MAX_VALUE) <= 4
            "send_text" -> m["text"].str()?.let(Ipc::allowedText) == true
            "prepare" -> validPrepare(m)
            else -> false
        }
    }

    /** A JSON number, not a quoted one. */
    private fun number(e: kotlinx.serialization.json.JsonElement?): Boolean =
        e is kotlinx.serialization.json.JsonPrimitive && !e.isString && e.content.toLongOrNull() != null

    private fun validPrepare(m: JsonObject): Boolean {
        if (!number(m["node_num"]) || m["region"].str() == null || m["modem_preset"].str() == null) return false
        val position = m["position"] as? JsonObject
        if (position == null || listOf("smart_min_interval_s", "smart_min_distance_m", "interval_s").any { position[it] != null && !number(position[it]) }) return false
        if (m["position"] !is JsonObject || !m.containsKey("own_node") || !m.containsKey("names")) return false
        val channel = try { m["channel"]?.jsonObject } catch (e: Exception) { null } ?: return false
        if (!number(channel["position_precision"])) return false
        val name = channel["name"].str() ?: return false
        if (name.toByteArray(Charsets.UTF_8).size !in 1..11) return false
        val key = try { Base64.getDecoder().decode(channel["psk"].str() ?: return false) } catch (e: IllegalArgumentException) { return false }
        if (key.size != 32) return false
        val canned = (m["canned"] as? kotlinx.serialization.json.JsonArray)?.map { it.str() } ?: return false
        return canned == Ipc.CANNED
    }
}
