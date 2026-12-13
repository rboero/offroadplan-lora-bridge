package com.offroadplan.lorabridge.node

import com.google.protobuf.ByteString
import com.offroadplan.lorabridge.Ipc
import com.offroadplan.lorabridge.Ipc.str
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.meshtastic.proto.AdminProtos.AdminMessage
import org.meshtastic.proto.ChannelProtos.Channel
import org.meshtastic.proto.ChannelProtos.ChannelSettings
import org.meshtastic.proto.ChannelProtos.ModuleSettings
import org.meshtastic.proto.ConfigProtos.Config
import org.meshtastic.proto.MeshProtos.Data
import org.meshtastic.proto.MeshProtos.FromRadio
import org.meshtastic.proto.MeshProtos.MeshPacket
import org.meshtastic.proto.MeshProtos.Position
import org.meshtastic.proto.MeshProtos.ToRadio
import org.meshtastic.proto.MeshProtos.User
import org.meshtastic.proto.Portnums.PortNum
import org.meshtastic.proto.TelemetryProtos.Telemetry

/** The Bluetooth link to one node, as the session sees it. */
interface NodeTransport {
    /** The link is encrypted (the system bond). The key is never written over one that is not. */
    val bonded: Boolean

    /** Writes one ToRadio message. False when it failed. */
    fun write(toRadio: ByteArray): Boolean
}

/** A rider's own node settings, saved before the first trip (contract 5.5) and given back by `clear`. */
interface Snapshots {
    fun get(nodeNum: Long): ByteArray?
    fun put(nodeNum: Long, bytes: ByteArray)
    fun remove(nodeNum: Long)
}

class MemorySnapshots : Snapshots {
    private val map = HashMap<Long, ByteArray>()
    override fun get(nodeNum: Long) = map[nodeNum]
    override fun put(nodeNum: Long, bytes: ByteArray) { map[nodeNum] = bytes }
    override fun remove(nodeNum: Long) { map.remove(nodeNum) }
}

/**
 * The Meshtastic conversation with one connected node: the handshake, what the node hears (turned into our own messages,
 * never raw packets), and the settings writes of `prepare` and `clear`. It is the only place that knows Meshtastic.
 */
class NodeSession(
    private val transport: NodeTransport,
    private val snapshots: Snapshots,
    private val emit: (String) -> Unit,
    private val random: () -> ByteArray = { ByteArray(32).also { SecureRandom().nextBytes(it) } },
) {
    var myNum: Long? = null; private set
    var firmware: String? = null; private set
    var batteryPct: Int? = null; private set
    private var lora: Config.LoRaConfig? = null
    private var position: Config.PositionConfig? = null
    private val channels = HashMap<Int, Channel>()
    private var owner: User? = null
    private var complete = false

    /** A region or preset change waiting for the rider's tap on the bridge's screen (contract 2). */
    var pendingConfirm: String? = null; private set
    private val confirmed = HashSet<Long>()
    private var canned: String? = null
    val cannedKnown: Boolean get() = canned != null

    fun start(): Boolean = transport.write(ToRadio.newBuilder().setWantConfigId(WANT_CONFIG_ID).build().toByteArray())

    /** Asks the node for its canned texts; the answer lands in [canned] for the snapshot. */
    fun askCanned(num: Long) {
        writeAll(num, listOf(AdminMessage.newBuilder().setGetCannedMessageModuleMessagesRequest(true).build()))
    }

    val channelName: String? get() = channels[0]?.settings?.name?.takeIf { it.isNotEmpty() }

    /** The rider tapped Set to EU_868 on the bridge's screen: the next `prepare` may write it. */
    fun confirmRegion() {
        myNum?.let { confirmed += it }
        pendingConfirm = null
    }

    fun onFromRadio(bytes: ByteArray) {
        val msg = try { FromRadio.parseFrom(bytes) } catch (e: com.google.protobuf.InvalidProtocolBufferException) { return }
        when (msg.payloadVariantCase) {
            FromRadio.PayloadVariantCase.MY_INFO -> myNum = msg.myInfo.myNodeNum.toLong() and 0xFFFFFFFFL
            FromRadio.PayloadVariantCase.CONFIG -> when (msg.config.payloadVariantCase) {
                Config.PayloadVariantCase.LORA -> lora = msg.config.lora
                Config.PayloadVariantCase.POSITION -> position = msg.config.position
                else -> Unit
            }
            FromRadio.PayloadVariantCase.CHANNEL -> channels[msg.channel.index] = msg.channel
            FromRadio.PayloadVariantCase.METADATA -> firmware = msg.metadata.firmwareVersion
            FromRadio.PayloadVariantCase.NODE_INFO -> if ((msg.nodeInfo.num.toLong() and 0xFFFFFFFFL) == myNum) owner = msg.nodeInfo.user
            FromRadio.PayloadVariantCase.CONFIG_COMPLETE_ID -> if (msg.configCompleteId == WANT_CONFIG_ID) complete = true
            FromRadio.PayloadVariantCase.PACKET -> heard(msg.packet)
            else -> Unit
        }
    }

    val isReady get() = complete && myNum != null

    fun status(version: String): String {
        val l = lora
        return Ipc.message(
            "status", "bridge_version" to version, "connected" to isReady, "node_num" to myNum, "region" to l?.region?.name,
            "modem_preset" to l?.modemPreset?.name, "channel_name" to channelName, "battery_pct" to batteryPct, "firmware" to firmware,
            "checks" to mapOf(
                "region_ok" to (l?.region == Config.LoRaConfig.RegionCode.EU_868),
                "preset_ok" to (l?.modemPreset == Config.LoRaConfig.ModemPreset.LONG_FAST),
                "channel_ok" to (channelName?.startsWith("ORP") == true),
            ),
        )
    }

    /** `identified` for the pairing step. */
    fun identity(requestId: String?): String = Ipc.message(
        "identified", "request_id" to requestId, "node_num" to myNum, "radio_name" to owner?.longName, "tag" to owner?.shortName,
        "model" to owner?.hwModel?.name, "firmware" to firmware,
    )

    // ---- what the node hears ----

    private fun heard(p: MeshPacket) {
        // The node's answer to our canned-texts request (for the rider's own settings snapshot).
        if (p.payloadVariantCase == MeshPacket.PayloadVariantCase.DECODED && p.decoded.portnum == PortNum.ADMIN_APP) {
            try {
                val a = AdminMessage.parseFrom(p.decoded.payload)
                if (a.payloadVariantCase == AdminMessage.PayloadVariantCase.GET_CANNED_MESSAGE_MODULE_MESSAGES_RESPONSE) canned = a.getCannedMessageModuleMessagesResponse
            } catch (e: com.google.protobuf.InvalidProtocolBufferException) { }
            return
        }
        if (p.payloadVariantCase != MeshPacket.PayloadVariantCase.DECODED || p.channel != 0) return
        val channel = channelName ?: return
        val from = p.from.toLong() and 0xFFFFFFFFL
        val key = dedupe(from, p.id)
        val now = System.currentTimeMillis()
        val d = p.decoded
        when (d.portnum) {
            PortNum.POSITION_APP -> {
                val pos = try { Position.parseFrom(d.payload) } catch (e: com.google.protobuf.InvalidProtocolBufferException) { return }
                // Without the node's own GPS time a position is not sent (contract 5.4).
                if (pos.time == 0 || !pos.hasLatitudeI() || !pos.hasLongitudeI()) return
                emit(Ipc.message(
                    "position", "channel" to channel, "dedupe_key" to key, "node_num" to from, "lat" to pos.latitudeI / 1e7,
                    "lng" to pos.longitudeI / 1e7, "t" to (pos.time.toLong() and 0xFFFFFFFFL) * 1000, "heard_t" to now,
                    "speed_mps" to if (pos.groundSpeed != 0) pos.groundSpeed else null, "hops" to if (p.hopStart > 0) p.hopStart - p.hopLimit else null,
                ))
            }
            PortNum.NODEINFO_APP -> {
                val user = try { User.parseFrom(d.payload) } catch (e: com.google.protobuf.InvalidProtocolBufferException) { return }
                emit(Ipc.message("node", "channel" to channel, "node_num" to from, "radio_name" to user.longName, "tag" to user.shortName, "model" to user.hwModel.name))
            }
            PortNum.TELEMETRY_APP -> {
                val t = try { Telemetry.parseFrom(d.payload) } catch (e: com.google.protobuf.InvalidProtocolBufferException) { return }
                if (!t.hasDeviceMetrics()) return
                val m = t.deviceMetrics
                if (from == myNum && m.hasBatteryLevel()) batteryPct = m.batteryLevel
                emit(Ipc.message(
                    "telemetry", "channel" to channel, "node_num" to from, "t" to (if (t.time != 0) (t.time.toLong() and 0xFFFFFFFFL) * 1000 else now),
                    "battery_pct" to if (m.hasBatteryLevel()) m.batteryLevel else null, "airtime_pct" to if (m.hasAirUtilTx()) m.airUtilTx else null,
                    "channel_busy_pct" to if (m.hasChannelUtilization()) m.channelUtilization else null,
                ))
            }
            PortNum.TEXT_MESSAGE_APP -> emit(Ipc.message("text", "channel" to channel, "dedupe_key" to key, "node_num" to from, "text" to d.payload.toStringUtf8(), "heard_t" to now))
            else -> Unit
        }
    }

    private fun dedupe(from: Long, id: Int): String =
        MessageDigest.getInstance("SHA-256").digest("$from:${id.toLong() and 0xFFFFFFFFL}".toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    // ---- writes ----

    /** Returns null when written, or the error code. */
    fun prepare(m: JsonObject): String? {
        val num = m["node_num"].str()!!.toLong()
        if (myNum != num) return Ipc.Code.WRONG_NODE
        if (!transport.bonded) return Ipc.Code.NOT_BONDED
        if (!complete) return Ipc.Code.NOT_CONNECTED
        // The contract allows one radio setup: EU_868 and LONG_FAST. Anything else is refused outright.
        if (m["region"].str() != "EU_868" || m["modem_preset"].str() != "LONG_FAST") return Ipc.Code.BAD_REQUEST
        val region = Config.LoRaConfig.RegionCode.EU_868
        val preset = Config.LoRaConfig.ModemPreset.LONG_FAST
        val current = lora ?: Config.LoRaConfig.getDefaultInstance()
        // A different region or preset (or a custom modulation) is never written until the rider taps the bridge's button.
        if ((current.region != region || current.modemPreset != preset || !current.usePreset) && num !in confirmed) {
            pendingConfirm = "${current.region.name}"
            return Ipc.Code.REGION_NEEDS_CONFIRM
        }
        val ch = m["channel"]!!.jsonObject
        val settings = ChannelSettings.newBuilder()
            .setName(ch["name"].str()!!)
            .setPsk(ByteString.copyFrom(Base64.getDecoder().decode(ch["psk"].str()!!)))
            .setModuleSettings(ModuleSettings.newBuilder().setPositionPrecision(ch["position_precision"].str()!!.toInt()))
            .build()
        // A rider's own settings are saved once, and never over a trip channel (a second prepare keeps the first snapshot).
        if (m["own_node"].str() == "true" && snapshots.get(num) == null && channelName?.startsWith("ORP") != true) {
            snapshots.put(num, snapshot())
        }
        val pos = m["position"]!!.jsonObject
        val writes = mutableListOf<AdminMessage>()
        writes += AdminMessage.newBuilder().setBeginEditSettings(true).build()
        writes += AdminMessage.newBuilder().setSetConfig(Config.newBuilder().setLora(
            current.toBuilder().setUsePreset(true).setRegion(region).setModemPreset(preset),
        )).build()
        writes += setChannel(0, settings, Channel.Role.PRIMARY)
        for (i in 1..7) writes += setChannel(i, ChannelSettings.getDefaultInstance(), Channel.Role.DISABLED)
        writes += AdminMessage.newBuilder().setSetConfig(Config.newBuilder().setPosition(
            (position ?: Config.PositionConfig.getDefaultInstance()).toBuilder()
                .setPositionBroadcastSmartEnabled(true)
                .setBroadcastSmartMinimumIntervalSecs(pos["smart_min_interval_s"].str()?.toInt() ?: 60)
                .setBroadcastSmartMinimumDistance(pos["smart_min_distance_m"].str()?.toInt() ?: 100)
                .setPositionBroadcastSecs(pos["interval_s"].str()?.toInt() ?: 120),
        )).build()
        val canned = (m["canned"] as JsonArray).mapNotNull { it.str() }.joinToString("|")
        writes += AdminMessage.newBuilder().setSetCannedMessageModuleMessages(canned).build()
        val names = m["names"] as? JsonObject
        if (names != null) {
            writes += AdminMessage.newBuilder().setSetOwner((owner ?: User.getDefaultInstance()).toBuilder()
                .setLongName(names["radio_name"].str() ?: "").setShortName(names["tag"].str() ?: "")).build()
        }
        writes += AdminMessage.newBuilder().setCommitEditSettings(true).build()
        return if (writeAll(num, writes)) null else Ipc.Code.WRITE_FAILED
    }

    /** `clear`: an own node gets its settings back; a group device gets a parked channel (contract 5.4). Null when written. */
    fun clear(num: Long): String? {
        if (myNum != num) return Ipc.Code.WRONG_NODE
        if (!transport.bonded) return Ipc.Code.NOT_BONDED
        val saved = snapshots.get(num)
        val writes = mutableListOf<AdminMessage>(AdminMessage.newBuilder().setBeginEditSettings(true).build())
        if (saved != null) {
            val s = Snapshot.parse(saved)
            s.lora?.let { writes += AdminMessage.newBuilder().setSetConfig(Config.newBuilder().setLora(it)).build() }
            s.position?.let { writes += AdminMessage.newBuilder().setSetConfig(Config.newBuilder().setPosition(it)).build() }
            for (i in 0..7) writes += setChannel(i, s.channels[i]?.first ?: ChannelSettings.getDefaultInstance(), s.channels[i]?.second ?: if (i == 0) Channel.Role.PRIMARY else Channel.Role.DISABLED)
            s.ownerLong?.let { l -> writes += AdminMessage.newBuilder().setSetOwner((owner ?: User.getDefaultInstance()).toBuilder().setLongName(l).setShortName(s.ownerShort ?: "")).build() }
            s.canned?.let { writes += AdminMessage.newBuilder().setSetCannedMessageModuleMessages(it).build() }
        } else {
            writes += setChannel(0, ChannelSettings.newBuilder().setName(PARKED).setPsk(ByteString.copyFrom(random())).build(), Channel.Role.PRIMARY)
            // Position broadcast off: the largest interval, to be confirmed on the owner's nodes (contract 12).
            writes += AdminMessage.newBuilder().setSetConfig(Config.newBuilder().setPosition(
                (position ?: Config.PositionConfig.getDefaultInstance()).toBuilder().setPositionBroadcastSmartEnabled(false).setPositionBroadcastSecs(-1),
            )).build()
        }
        writes += AdminMessage.newBuilder().setCommitEditSettings(true).build()
        return if (writeAll(num, writes)) null else Ipc.Code.WRITE_FAILED
    }

    /** The restore writes reached the node: only now is the saved copy given up. */
    fun forgetSnapshot(num: Long) = snapshots.remove(num)

    /** `set_names`: the radio's long and short name, on this node only. Null when written. */
    fun setNames(num: Long, radioName: String, tag: String): String? {
        if (myNum != num) return Ipc.Code.WRONG_NODE
        if (!transport.bonded) return Ipc.Code.NOT_BONDED
        if (!complete) return Ipc.Code.NOT_CONNECTED
        val writes = listOf(
            AdminMessage.newBuilder().setBeginEditSettings(true).build(),
            AdminMessage.newBuilder().setSetOwner((owner ?: User.getDefaultInstance()).toBuilder().setLongName(radioName).setShortName(tag)).build(),
            AdminMessage.newBuilder().setCommitEditSettings(true).build(),
        )
        return if (writeAll(num, writes)) null else Ipc.Code.WRITE_FAILED
    }

    /** A canned or app text on the trip channel (primary, broadcast). Null when written. */
    fun sendText(text: String): String? {
        if (!isReady) return Ipc.Code.NOT_CONNECTED
        val packet = MeshPacket.newBuilder().setTo(-1).setChannel(0).setId(random().let { (it[0].toInt() shl 24) or (it[1].toInt() and 0xFF shl 16) or (it[2].toInt() and 0xFF shl 8) or (it[3].toInt() and 0xFF) })
            .setDecoded(Data.newBuilder().setPortnum(PortNum.TEXT_MESSAGE_APP).setPayload(ByteString.copyFromUtf8(text))).build()
        return if (transport.write(ToRadio.newBuilder().setPacket(packet).build().toByteArray())) null else Ipc.Code.WRITE_FAILED
    }

    private fun setChannel(index: Int, s: ChannelSettings, role: Channel.Role) =
        AdminMessage.newBuilder().setSetChannel(Channel.newBuilder().setIndex(index).setSettings(s).setRole(role)).build()

    private fun writeAll(num: Long, messages: List<AdminMessage>): Boolean = messages.all { admin ->
        val packet = MeshPacket.newBuilder().setTo(num.toInt()).setChannel(0).setWantAck(true)
            .setDecoded(Data.newBuilder().setPortnum(PortNum.ADMIN_APP).setPayload(admin.toByteString()).setWantResponse(false)).build()
        transport.write(ToRadio.newBuilder().setPacket(packet).build().toByteArray())
    }

    private fun snapshot(): ByteArray = Snapshot(
        lora, position, channels.mapValues { it.value.settings to it.value.role }, owner?.longName, owner?.shortName, canned,
    ).toBytes()

    companion object {
        const val WANT_CONFIG_ID = 0x0F0F0F0F
        const val PARKED = "ORP-off"
    }
}

/** What `clear` gives an own node back: the radio and position settings, all eight channels, the names and the canned texts. */
class Snapshot(
    val lora: Config.LoRaConfig?, val position: Config.PositionConfig?, val channels: Map<Int, Pair<ChannelSettings, Channel.Role>>,
    val ownerLong: String?, val ownerShort: String?, val canned: String?,
) {
    fun toBytes(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(FORMAT)
        fun part(b: ByteArray?) { out.write(if (b == null) 0 else 1); val n = b?.size ?: 0; out.write(n shr 8); out.write(n and 0xFF); if (b != null) out.write(b) }
        part(lora?.toByteArray()); part(position?.toByteArray())
        for (i in 0..7) part(channels[i]?.let { Channel.newBuilder().setIndex(i).setSettings(it.first).setRole(it.second).build().toByteArray() })
        part(ownerLong?.toByteArray()); part(ownerShort?.toByteArray()); part(canned?.toByteArray())
        return out.toByteArray()
    }

    companion object {
        private const val FORMAT = 0xFE

        fun parse(bytes: ByteArray): Snapshot {
            // The first build saved three parts (radio, position, channel 0) with no marker: a saved copy is never lost to a format change.
            val legacy = (bytes[0].toInt() and 0xFF) != FORMAT
            var i = if (legacy) 0 else 1
            fun part(): ByteArray? {
                val present = bytes[i++].toInt() == 1
                val n = ((bytes[i++].toInt() and 0xFF) shl 8) or (bytes[i++].toInt() and 0xFF)
                return if (present) bytes.copyOfRange(i, i + n).also { i += n } else null
            }
            val lora = part()?.let { Config.LoRaConfig.parseFrom(it) }
            val pos = part()?.let { Config.PositionConfig.parseFrom(it) }
            val ch = HashMap<Int, Pair<ChannelSettings, Channel.Role>>()
            if (legacy) return Snapshot(lora, pos, part()?.let { ChannelSettings.parseFrom(it) }?.let { mapOf(0 to (it to Channel.Role.PRIMARY)) } ?: ch, null, null, null)
            for (k in 0..7) part()?.let { Channel.parseFrom(it) }?.let { ch[k] = it.settings to it.role }
            return Snapshot(lora, pos, ch, part()?.decodeToString(), part()?.decodeToString(), part()?.decodeToString())
        }
    }
}
