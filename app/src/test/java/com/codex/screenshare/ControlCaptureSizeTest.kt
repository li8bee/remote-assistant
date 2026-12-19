package com.codex.screenshare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ControlCaptureSizeTest {
    private fun checkFrame(width: Int, height: Int, expectedFrame: Pair<Int, Int>) {
        val (w, h) = controlCaptureSize(width, height)
        assertTrue(w in 2..1280 && h in 2..w)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
        // Mirror LocalScreencastVideoTrack.getCaptureDimensions in LiveKit Android 2.32.0.
        val frame = if (width > height) w to h else h to w
        assertEquals(expectedFrame, frame)
        val (frameWidth, frameHeight) = frame
        assertTrue(frameWidth <= width && frameHeight <= height)
        val relativeRatio = (frameWidth.toDouble() / frameHeight) / (width.toDouble() / height)
        assertTrue(abs(relativeRatio - 1) <= 0.03)
    }

    @Test fun portraitIsSwappedOnceByLiveKit() = checkFrame(1080, 2400, 576 to 1280)

    @Test fun landscapeKeepsTheConfiguredDimensions() = checkFrame(2400, 1080, 1280 to 576)

    @Test fun oddDimensionsAreRoundedDownWithoutUpscaling() {
        checkFrame(721, 1201, 720 to 1200)
        checkFrame(1201, 721, 1200 to 720)
        checkFrame(999, 999, 998 to 998)
    }

    @Test fun oddDimensionsAreEvenAfterDownscaling() = checkFrame(1081, 2401, 576 to 1280)
}
