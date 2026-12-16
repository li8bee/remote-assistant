package com.codex.screenshare

import org.junit.Assert.*
import org.junit.Test

class RemoteControlProtocolTest {
    private val tap = """{"v":1,"seq":1,"frameWidth":720,"frameHeight":1600,"type":"tap","x":2400,"y":5000}"""
    private fun parse(s: String) = RemoteControlProtocol.parse(s.toByteArray())

    @Test fun onlyAcceptsTopicAndExplicitOperator() {
        val operator = "operator-session-A"
        val topic = RemoteControlProtocol.TOPIC
        assertTrue(RemoteControlProtocol.acceptsSender(operator, operator, topic))
        assertFalse(RemoteControlProtocol.acceptsSender(operator, null, topic))
        assertFalse(RemoteControlProtocol.acceptsSender(operator, "operator-session-B", topic))
        assertFalse(RemoteControlProtocol.acceptsSender(operator, operator, "room-chat"))
        assertFalse(RemoteControlProtocol.acceptsSender("", "", topic))
    }

    @Test fun parsesTapAndSwipe() {
        val a = checkNotNull(parse(tap))
        assertEquals(1, a.sequence)
        assertEquals(RemoteControlProtocol.Point(2400, 5000), a.from)
        assertEquals(a.from, a.to)
        val swipe = tap.dropLast(1).replace("tap", "swipe") + ""","toX":4000,"toY":9000,"durationMs":350}"""
        val b = checkNotNull(parse(swipe))
        assertEquals(RemoteControlProtocol.Point(4000, 9000), b.to)
        assertEquals(350, b.durationMs)
    }

    @Test fun rejectsUnsupportedMalformedAndOutOfBoundsCommands() {
        listOf("", tap + "{}", " ".repeat(513), tap.replace("tap", "shell"),
            tap.replace("tap", "swipe"), tap.replace("2400", "-1"), tap.replace("2400", "10001"),
            tap.replace("2400", "1.5"), tap.replace("2400", "\"2400\""),
            tap.replace("\"seq\":1", "\"seq\":0"), tap.replace("\"v\":1", "\"v\":2"),
            tap.replace("\"frameWidth\":720", "\"frameWidth\":0")).forEach { assertNull(parse(it)) }
    }
}
