package com.codex.screenshare

// LiveKit's LocalScreencastVideoTrack swaps the configured dimensions for portrait displays.
internal fun controlCaptureSize(width: Int, height: Int): Pair<Int, Int> {
    val longSide = maxOf(width, height)
    val shortSide = minOf(width, height)
    require(shortSide >= 2)
    val limit = minOf(longSide, 1280)
    val scaledShort = (shortSide.toLong() * limit / longSide).toInt().coerceAtLeast(2)
    return (limit / 2 * 2) to (scaledShort / 2 * 2)
}
