package com.nuvio.tv.xr.mvstereo

import com.nuvio.tv.xr.detect.StereoLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeFrameSequentialTest {
    private val fps = 47.952045f
    private val hint = listOf("3D (FILENAME)", "3D (STREAM_DESCRIPTION)")

    @Test fun avatarLikeFileQualifies() {
        assertTrue(NativeFrameSequential.qualifies(StereoLayout.MONO, hint, fps))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.MONO, emptyList(), fps))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.MONO, hint, 23.976f))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.SBS_HALF, hint, fps))
    }

    @Test fun eyesAlternateOnFrameIndexDespiteRoundedTimestamps() {
        // MP4/MKV timestamps rounded to ms still alternate L, R, L, R by frame index.
        val eyes = (0 until 200).map { i ->
            val exactUs = (i * 1_000_000.0 / fps).toLong()
            NativeFrameSequential.eyeOf((exactUs / 1000) * 1000, fps)
        }
        assertEquals((0 until 200).map { it % 2 }, eyes)
    }

    @Test fun eyesStayInPhaseLateInTheFile() {
        val i = 250_000  // about 87 minutes
        val us = (i * 1_000_000.0 / fps).toLong()
        assertEquals(i % 2, NativeFrameSequential.eyeOf(us, fps))
        assertEquals((i + 1) % 2, NativeFrameSequential.eyeOf(us + 20_854, fps))
    }
}
