package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RefreshRateSelectorTest {
    private val quest = listOf(60f, 72f, 80f, 90f, 120f)
    private fun sel(fps: Double?, rates: List<Float> = quest) = RefreshRateSelector.select(fps, rates)

    @Test fun film_rates_pick_72() {
        assertEquals(72f, sel(23.976))
        assertEquals(72f, sel(24.0))
    }

    @Test fun ntsc_and_30_60() {
        assertEquals(90f, sel(29.97))
        assertEquals(90f, sel(30.0))
        assertEquals(120f, sel(59.94))
        assertEquals(120f, sel(60.0))
    }

    @Test fun pal_rates() {
        assertEquals(120f, sel(25.0)) // no multiple offered -> highest
        assertEquals(75f, sel(25.0, listOf(72f, 75f, 90f)))
        assertEquals(100f, sel(25.0, listOf(72f, 90f, 100f)))
        assertEquals(120f, sel(50.0)) // no multiple -> highest
        assertEquals(100f, sel(50.0, listOf(72f, 100f, 120f)))
    }

    @Test fun unknown_fps_requests_nothing() {
        assertNull(sel(null))
        assertNull(sel(0.0))
        assertNull(sel(-24.0))
        assertNull(sel(Double.NaN))
        assertNull(sel(Double.POSITIVE_INFINITY))
    }

    @Test fun empty_or_invalid_list() {
        assertNull(sel(24.0, emptyList()))
        assertNull(sel(24.0, listOf(0f, Float.NaN)))
    }

    @Test fun lists_without_ideal_rate() {
        assertEquals(90f, sel(24.0, listOf(60f, 90f))) // no 72 multiple -> highest
        assertEquals(60f, sel(24.0, listOf(60f))) // nothing >= 72 -> highest overall
        assertEquals(120f, sel(24.0, listOf(120f, 90f, 60f))) // 120 = 5x24 is the smallest exact >= 72
        assertEquals(72f, sel(24.0, listOf(120f, 72f)))
    }
}
