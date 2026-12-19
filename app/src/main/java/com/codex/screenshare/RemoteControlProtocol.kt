package com.codex.screenshare

import org.json.JSONObject
import org.json.JSONTokener

internal object RemoteControlProtocol {
    const val TOPIC = "phone-control.v1"
    const val RESULT_TOPIC = "phone-control-result.v1"
    const val READY_TOPIC = "phone-control-ready.v1"

    fun readyProbe(operator: String, sender: String?, topic: String?, data: ByteArray) =
        operator.isNotBlank() && sender == operator && topic == READY_TOPIC &&
            data.size == 1 && data[0] == 1.toByte()
    enum class Outcome {
        COMPLETED, CANCELLED, REJECTED, BUSY, FRAME_MISMATCH, UNAVAILABLE, PROTECTED,
        TEXT_INPUT, OVERLAY, OUTSIDE, NO_WINDOW
    }

    fun result(sequence: Int, outcome: Outcome): ByteArray {
        require(sequence > 0)
        return JSONObject().put("v", 1).put("seq", sequence).put("result", outcome.name)
            .toString().toByteArray(Charsets.UTF_8)
    }
    private const val MAX_BYTES = 512
    const val SCALE = 10_000

    data class Point(val x: Int, val y: Int)
    enum class Navigation { BACK, HOME }
    data class Command(
        val sequence: Int, val frameWidth: Int, val frameHeight: Int,
        val from: Point, val to: Point, val durationMs: Int, val navigation: Navigation? = null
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
            val type = json.opt("type")
            if (type == "home" || type == "back") {
                val zero = Point(0, 0)
                return Command(sequence, frameWidth, frameHeight, zero, zero, 60,
                    if (type == "home") Navigation.HOME else Navigation.BACK)
            }
            val from = Point(json.int("x", 0..SCALE), json.int("y", 0..SCALE))
            when (type) {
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
