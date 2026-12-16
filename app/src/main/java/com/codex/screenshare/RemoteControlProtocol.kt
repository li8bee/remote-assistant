package com.codex.screenshare

import org.json.JSONObject
import org.json.JSONTokener

internal object RemoteControlProtocol {
    const val TOPIC = "phone-control.v1"
    private const val MAX_BYTES = 512
    const val SCALE = 10_000

    data class Point(val x: Int, val y: Int)
    data class Command(
        val sequence: Int, val frameWidth: Int, val frameHeight: Int,
        val from: Point, val to: Point, val durationMs: Int
    )

    fun acceptsSender(operator: String, sender: String?, topic: String?): Boolean =
        operator.isNotBlank() && sender == operator && topic == TOPIC

    fun parse(bytes: ByteArray): Command? {
        if (bytes.size !in 1..MAX_BYTES) return null
        return runCatching {
            val parser = JSONTokener(bytes.toString(Charsets.UTF_8))
            val json = parser.nextValue() as? JSONObject ?: return null
            if (parser.nextClean() != '\u0000' || json.int("v", 1..1) != 1) return null
            val sequence = json.int("seq", 1..Int.MAX_VALUE)
            val frameWidth = json.int("frameWidth", 1..8192)
            val frameHeight = json.int("frameHeight", 1..8192)
            val from = Point(json.int("x", 0..SCALE), json.int("y", 0..SCALE))
            when (json.opt("type")) {
                "tap" -> Command(sequence, frameWidth, frameHeight, from, from, 60)
                "swipe" -> Command(sequence, frameWidth, frameHeight, from,
                    Point(json.int("toX", 0..SCALE), json.int("toY", 0..SCALE)),
                    json.int("durationMs", 100..600))
                else -> null
            }
        }.getOrNull()
    }

    private fun JSONObject.int(key: String, allowed: IntRange): Int {
        val n = (opt(key) as? Number)?.toDouble() ?: error("Invalid number")
        require(n.isFinite() && n == n.toInt().toDouble() && n.toInt() in allowed)
        return n.toInt()
    }
}
