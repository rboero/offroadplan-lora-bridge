package com.offroadplan.lorabridge

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeCoreTest {
    private class FakeNode : NodeGateway {
        val handled = mutableListOf<String>()
        var stopped = false
        override fun handle(type: String, message: JsonObject, reply: (String) -> Unit) { handled += type }
        override fun stop() { stopped = true }
        override fun status() = Ipc.message("status", "connected" to false)
    }

    private val node = FakeNode()
    private val core = BridgeCore(node, bufferMax = 3)
    private val out = mutableListOf<String>()
    private val reply: (String) -> Unit = { out += it }

    private fun send(text: String, trusted: Boolean = true, v: Int = 1, uid: Int = 10) = core.onMessage(trusted, uid, v, text, reply)
    private val hello = """{"type":"hello","app_version":"1"}"""
    private fun types() = out.map { Ipc.parse(it)!!["type"].toString().trim('"') }
    private fun codes() = out.map { Ipc.parse(it)!!["code"].toString().trim('"') }

    @Test fun anUnknownCallerIsRefused() {
        send(hello, trusted = false)
        assertEquals(listOf(Ipc.Code.NOT_ALLOWED), codes())
        assertEquals(0, node.handled.size)
    }

    @Test fun aHigherVersionIsRefused() {
        send(hello, v = 2)
        assertEquals(listOf(Ipc.Code.UNSUPPORTED_VERSION), codes())
    }

    @Test fun nothingIsAnsweredOrDoneBeforeHello() {
        send("""{"type":"scan","request_id":"r1"}""")
        send("not json")
        assertTrue(out.isEmpty())
        assertTrue(node.handled.isEmpty())
    }

    @Test fun aHelloNeedsAVersionAndAVersionOfOne() {
        send("""{"type":"hello"}""")
        send(hello, v = 0)
        assertEquals(listOf(Ipc.Code.BAD_REQUEST, Ipc.Code.BAD_REQUEST), codes())
        core.publish(Ipc.message("text", "text" to "kept"))
        assertEquals(1, core.buffered())
    }

    @Test fun onlyTheSenderOfTheHelloIsServed() {
        send(hello, uid = 10)
        out.clear()
        send("""{"type":"stop"}""", uid = 11)
        assertEquals(listOf(Ipc.Code.NOT_ALLOWED), codes())
        assertTrue(!node.stopped)
        core.publish(Ipc.message("text", "text" to "live"))
        assertTrue(out.last().contains("live"))
    }

    @Test fun helloAnswersStatusThenTheBufferOldestFirst() {
        for (i in 1..5) core.publish(Ipc.message("text", "text" to "t$i"))
        assertEquals("only the newest 3 are kept", 3, core.buffered())
        send(hello)
        assertEquals(listOf("status", "text", "text", "text"), types())
        assertTrue(out[1].contains("t3") && out[3].contains("t5"))
        core.publish(Ipc.message("text", "text" to "live"))
        assertTrue(out.last().contains("live"))
    }

    @Test fun unknownFieldsAreIgnoredAndGarbageIsBadRequest() {
        send("""{"type":"hello","app_version":"1","future":{"x":1}}""")
        assertEquals("status", types().single())
        send("not json")
        assertEquals(Ipc.Code.BAD_REQUEST, codes().last())
    }

    @Test fun sendTextAcceptsOnlyTheFixedTexts() {
        send(hello)
        for (t in listOf("SOS", "Needs attention", "Resolved: Equipo 5 (!a1b2c3d4)")) send("""{"type":"send_text","request_id":"r","text":"$t"}""")
        assertEquals(3, node.handled.size)
        for (t in listOf("hello world", "sos", "Resolved: x (!ZZ)")) send("""{"type":"send_text","request_id":"r","text":"$t"}""")
        send("""{"type":"send_text","text":"SOS"}""")
        assertEquals(3, node.handled.size)
        assertEquals(4, codes().count { it == Ipc.Code.BAD_REQUEST })
    }

    private fun prepare(name: String = "ORPk3Xa9Q1", keyBytes: Int = 32, canned: List<String> = Ipc.CANNED): String {
        val psk = Base64.getEncoder().encodeToString(ByteArray(keyBytes) { it.toByte() })
        val c = canned.joinToString(",") { "\"$it\"" }
        return """{"type":"prepare","request_id":"p","node_num":123,"region":"EU_868","modem_preset":"LONG_FAST","channel":{"name":"$name","psk":"$psk","position_precision":32},"position":{"interval_s":120},"canned":[$c],"names":null,"own_node":false}"""
    }

    @Test fun prepareNeedsAShortNameA32ByteKeyAndTheFiveTexts() {
        send(hello)
        send(prepare())
        assertEquals(listOf("prepare"), node.handled)
        send(prepare(name = "ORPk3Xa9Q1ZZ"))
        send(prepare(keyBytes = 16))
        send(prepare(canned = listOf("SOS")))
        send(prepare().replace(""""node_num":123""", """"node_num":"123""""))
        send(prepare().replace(""""interval_s":120""", """"interval_s":"bad""""))
        assertEquals(listOf("prepare"), node.handled)
        assertEquals(5, codes().count { it == Ipc.Code.BAD_REQUEST })
    }

    @Test fun stopSendsTheBufferAndDropsTheNode() {
        send(hello)
        core.clientGone()
        core.publish(Ipc.message("text", "text" to "late"))
        send(hello)
        out.clear()
        send("""{"type":"stop"}""")
        assertTrue(node.stopped)
        core.publish(Ipc.message("text", "text" to "after"))
        assertEquals(1, core.buffered())
    }
}
