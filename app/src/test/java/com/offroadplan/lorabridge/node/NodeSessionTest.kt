package com.offroadplan.lorabridge.node

import com.google.protobuf.ByteString
import com.offroadplan.lorabridge.Ipc
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.meshtastic.proto.AdminProtos.AdminMessage
import org.meshtastic.proto.ChannelProtos.Channel
import org.meshtastic.proto.ConfigProtos.Config
import org.meshtastic.proto.MeshProtos.Data
import org.meshtastic.proto.MeshProtos.FromRadio
import org.meshtastic.proto.MeshProtos.MeshPacket
import org.meshtastic.proto.MeshProtos.MyNodeInfo
import org.meshtastic.proto.MeshProtos.Position
import org.meshtastic.proto.MeshProtos.ToRadio
import org.meshtastic.proto.Portnums.PortNum

class NodeSessionTest {
    private class Link(var isBonded: Boolean = true, var ok: Boolean = true) : NodeTransport {
        val sent = mutableListOf<ToRadio>()
        override val bonded get() = isBonded
        override fun write(toRadio: ByteArray): Boolean { if (ok) sent += ToRadio.parseFrom(toRadio); return ok }
        fun admins(): List<AdminMessage> = sent.filter { it.hasPacket() && it.packet.decoded.portnum == PortNum.ADMIN_APP }
            .map { AdminMessage.parseFrom(it.packet.decoded.payload) }
    }

    private val link = Link()
    private val snapshots = MemorySnapshots()
    private val events = mutableListOf<String>()
    private val session = NodeSession(link, snapshots, { events += it }, random = { ByteArray(32) { 7 } })
    private val num = 0xDEADBEEFL

    private fun feed(f: FromRadio.Builder.() -> Unit) = session.onFromRadio(FromRadio.newBuilder().apply(f).build().toByteArray())

    private fun connect(region: Config.LoRaConfig.RegionCode = Config.LoRaConfig.RegionCode.EU_868, channel: String = "") {
        feed { myInfo = MyNodeInfo.newBuilder().setMyNodeNum(num.toInt()).build() }
        feed { config = Config.newBuilder().setLora(Config.LoRaConfig.newBuilder().setRegion(region).setUsePreset(true)).build() }
        feed { this.channel = Channel.newBuilder().setIndex(0).setRole(Channel.Role.PRIMARY)
            .setSettings(org.meshtastic.proto.ChannelProtos.ChannelSettings.newBuilder().setName(channel)).build() }
        feed { configCompleteId = NodeSession.WANT_CONFIG_ID }
    }

    private fun prepare(n: Long = num, own: Boolean = false, name: String = "ORPk3Xa9Q1", key: Int = 32): JsonObject {
        val psk = Base64.getEncoder().encodeToString(ByteArray(key) { 9 })
        return Json.parseToJsonElement(
            """{"type":"prepare","request_id":"p","node_num":$n,"region":"EU_868","modem_preset":"LONG_FAST",
            "channel":{"name":"$name","psk":"$psk","position_precision":32},"position":{"smart_min_interval_s":60,"smart_min_distance_m":100,"interval_s":120},
            "canned":["All OK","Flat tire","Stuck","Need help","SOS"],"names":null,"own_node":$own}""",
        ) as JsonObject
    }

    private fun packet(port: PortNum, payload: ByteString, from: Long = 0x11, channel: Int = 0) = feed {
        packet = MeshPacket.newBuilder().setFrom(from.toInt()).setId(5).setChannel(channel)
            .setDecoded(Data.newBuilder().setPortnum(port).setPayload(payload)).build()
    }

    @Test fun theHandshakeAsksForTheConfigAndEndsReady() {
        assertTrue(session.start())
        assertEquals(NodeSession.WANT_CONFIG_ID, link.sent.single().wantConfigId)
        connect()
        assertTrue(session.isReady)
        assertEquals(num, session.myNum)
    }

    @Test fun theKeyIsNeverWrittenOverAnUnbondedLink() {
        connect(); link.isBonded = false
        assertEquals(Ipc.Code.NOT_BONDED, session.prepare(prepare()))
        assertTrue(link.sent.isEmpty())
    }

    @Test fun theKeyIsNeverWrittenToAnotherNode() {
        connect()
        assertEquals(Ipc.Code.WRONG_NODE, session.prepare(prepare(n = 1234)))
        assertTrue(link.sent.isEmpty())
    }

    @Test fun aRegionChangeWaitsForTheRidersConfirmation() {
        connect(region = Config.LoRaConfig.RegionCode.UNSET)
        assertEquals(Ipc.Code.REGION_NEEDS_CONFIRM, session.prepare(prepare()))
        assertTrue(link.sent.isEmpty())
        session.confirmRegion()
        assertNull(session.prepare(prepare()))
        val chan = link.admins().first { it.hasSetChannel() && it.setChannel.index == 0 }.setChannel
        assertEquals("ORPk3Xa9Q1", chan.settings.name)
        assertEquals(32, chan.settings.psk.size())
        assertEquals(Channel.Role.PRIMARY, chan.role)
        val lora = link.admins().first { it.hasSetConfig() && it.setConfig.hasLora() }.setConfig.lora
        assertEquals(Config.LoRaConfig.RegionCode.EU_868, lora.region)
    }

    @Test fun theSettingsAreWrittenInsideOneEditAndTheOtherChannelsAreDisabled() {
        connect()
        assertNull(session.prepare(prepare()))
        val a = link.admins()
        assertTrue(a.first().beginEditSettings); assertTrue(a.last().commitEditSettings)
        assertEquals(7, a.count { it.hasSetChannel() && it.setChannel.role == Channel.Role.DISABLED })
        assertEquals("All OK|Flat tire|Stuck|Need help|SOS", a.first { it.hasSetCannedMessageModuleMessages() }.setCannedMessageModuleMessages)
    }

    @Test fun aSecondPrepareDoesNotOverwriteTheRidersSavedSettings() {
        connect(channel = "MyOwn")
        assertNull(session.prepare(prepare(own = true)))
        val first = snapshots.get(num)!!
        feed { channel = Channel.newBuilder().setIndex(0).setSettings(org.meshtastic.proto.ChannelProtos.ChannelSettings.newBuilder().setName("ORPk3Xa9Q1")).build() }
        assertNull(session.prepare(prepare(own = true)))
        assertTrue(first.contentEquals(snapshots.get(num)!!))
        assertEquals("MyOwn", Snapshot.parse(first).channels[0]!!.first.name)
    }

    @Test fun clearGivesAnOwnNodeItsSettingsBackAndTheSnapshotGoesOnlyWhenToldTheWritesLanded() {
        connect(channel = "MyOwn")
        session.prepare(prepare(own = true)); link.sent.clear()
        assertNull(session.clear(num))
        assertEquals("MyOwn", link.admins().first { it.hasSetChannel() }.setChannel.settings.name)
        assertEquals(8, link.admins().count { it.hasSetChannel() })
        assertTrue("still saved until the writes are confirmed", snapshots.get(num) != null)
        session.forgetSnapshot(num)
        assertNull(snapshots.get(num))
    }

    @Test fun onlyTheContractsRadioSetupIsAcceptedAndOnlyAfterTheTap() {
        connect(region = Config.LoRaConfig.RegionCode.UNSET)
        assertEquals(Ipc.Code.BAD_REQUEST, session.prepare(Json.parseToJsonElement(prepare().toString().replace("EU_868", "US")) as JsonObject))
        assertEquals(Ipc.Code.REGION_NEEDS_CONFIRM, session.prepare(prepare()))
    }

    @Test fun aSnapshotSavedByTheFirstBuildStillRestores() {
        val old = java.io.ByteArrayOutputStream()
        fun part(b: ByteArray?) { old.write(if (b == null) 0 else 1); val n = b?.size ?: 0; old.write(n shr 8); old.write(n and 0xFF); if (b != null) old.write(b) }
        part(null); part(null); part(org.meshtastic.proto.ChannelProtos.ChannelSettings.newBuilder().setName("Mine").build().toByteArray())
        snapshots.put(num, old.toByteArray())
        connect(channel = "ORPk3Xa9Q1")
        assertNull(session.clear(num))
        assertEquals("Mine", link.admins().first { it.hasSetChannel() }.setChannel.settings.name)
    }

    @Test fun aCompletionForAnotherHandshakeIsIgnored() {
        feed { myInfo = MyNodeInfo.newBuilder().setMyNodeNum(num.toInt()).build() }
        feed { configCompleteId = 5 }
        assertTrue(!session.isReady)
    }

    @Test fun clearParksAGroupDeviceOnAnOffChannelWithARandomKey() {
        connect(channel = "ORPk3Xa9Q1")
        assertNull(session.clear(num))
        val chan = link.admins().first { it.hasSetChannel() }.setChannel.settings
        assertEquals("ORP-off", chan.name)
        assertEquals(32, chan.psk.size())
        assertTrue(link.admins().any { it.hasSetConfig() && it.setConfig.hasPosition() && !it.setConfig.position.positionBroadcastSmartEnabled })
    }

    @Test fun aFailedWriteIsReported() {
        connect(); link.ok = false
        assertEquals(Ipc.Code.WRITE_FAILED, session.prepare(prepare()))
    }

    @Test fun aPositionWithGpsTimeBecomesOurOwnMessageAndOneWithoutIsDropped() {
        connect(channel = "ORPk3Xa9Q1")
        val pos = Position.newBuilder().setLatitudeI(247136000).setLongitudeI(467753000).setTime(1_765_612_800).build()
        packet(PortNum.POSITION_APP, pos.toByteString())
        packet(PortNum.POSITION_APP, pos.toBuilder().clearTime().build().toByteString())
        val e = Json.parseToJsonElement(events.single()) as JsonObject
        assertEquals("position", e["type"].toString().trim('"'))
        assertTrue(e["lat"].toString().startsWith("24.7136"))
        assertEquals("1765612800000", e["t"].toString())
    }

    @Test fun onlyTheTripChannelIsReported() {
        connect(channel = "ORPk3Xa9Q1")
        packet(PortNum.TEXT_MESSAGE_APP, ByteString.copyFromUtf8("hi"), channel = 1)
        assertTrue(events.isEmpty())
        packet(PortNum.TEXT_MESSAGE_APP, ByteString.copyFromUtf8("hi"))
        assertEquals(1, events.size)
    }

    @Test fun sendTextGoesOutOnTheTripChannelAsABroadcast() {
        connect()
        assertNull(session.sendText("SOS"))
        val p = link.sent.last().packet
        assertEquals(0, p.channel); assertEquals(-1, p.to)
        assertEquals("SOS", p.decoded.payload.toStringUtf8())
    }
}
