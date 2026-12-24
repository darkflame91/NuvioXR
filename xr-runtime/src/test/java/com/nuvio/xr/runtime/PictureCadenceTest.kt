package com.nuvio.xr.runtime

import kotlin.test.assertEquals
import org.junit.Test

class PictureCadenceTest {
    private fun run(hz: Double, fps: Float, gaps: List<Int>): Pair<Long, Long> {
        val period = (1e9 / hz).toLong()
        val c = PictureCadence()
        var t = 5_000_000_000L
        c.onPicture(t, period, fps)
        for (g in gaps) {
            t += g * period
            c.onPicture(t, period, fps)
        }
        return c.pictures to c.uneven
    }

    @Test fun aFilmAt72HzNeedsThreeFramesEach() {
        assertEquals(6L to 0L, run(72.0, 24f, listOf(3, 3, 3, 3, 3, 3)))
        assertEquals(6L to 0L, run(72.0, 23.976f, listOf(3, 3, 3, 3, 3, 3)))
        assertEquals(6L to 4L, run(72.0, 24f, listOf(3, 2, 5, 2, 3, 4)))
    }

    @Test fun aRateThatDoesNotDivideTheDisplaysAlternates() {
        assertEquals(4L to 0L, run(60.0, 24f, listOf(2, 3, 2, 3)))
        assertEquals(4L to 2L, run(60.0, 24f, listOf(1, 4, 2, 3)))
        assertEquals(6L to 0L, run(72.0, 60f, listOf(1, 1, 1, 1, 1, 2)))
    }

    @Test fun pausesAndUnknownRatesAreNotJudged() {
        assertEquals(2L to 0L, run(72.0, 24f, listOf(3, 255, 3)))
        assertEquals(0L to 0L, run(72.0, 0f, listOf(3, 2, 5)))
    }
}
