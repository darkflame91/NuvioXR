package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.XrMissing
import com.nuvio.xr.runtime.input.InteractionProfiles.EXT_HAND
import com.nuvio.xr.runtime.input.InteractionProfiles.EXT_PICO
import com.nuvio.xr.runtime.input.InteractionProfiles.EXT_PICO_ULTRA
import com.nuvio.xr.runtime.input.InteractionProfiles.EXT_VIVE_FOCUS3
import com.nuvio.xr.runtime.input.InteractionProfiles.HAND
import com.nuvio.xr.runtime.input.InteractionProfiles.PICO_4
import com.nuvio.xr.runtime.input.InteractionProfiles.PICO_NEO3
import com.nuvio.xr.runtime.input.InteractionProfiles.PICO_ULTRA
import com.nuvio.xr.runtime.input.InteractionProfiles.SIMPLE
import com.nuvio.xr.runtime.input.InteractionProfiles.TOUCH
import com.nuvio.xr.runtime.input.InteractionProfiles.VIVE_FOCUS3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InteractionProfilesTest {
    private fun profiles(enabled: List<String>, api11: Boolean = false, missing: Set<String> = emptySet()) =
        InteractionProfiles.suggestions(enabled, api11, missing).filter { it.startsWith("/") }

    @Test
    fun `each profile only where the runtime knows it`() {
        assertEquals(listOf(TOUCH, SIMPLE), profiles(emptyList()), "OpenXR 1.0 without any extension")
        assertEquals(listOf(TOUCH, HAND), profiles(listOf(EXT_HAND)))
        assertEquals(listOf(TOUCH, PICO_4, PICO_NEO3, SIMPLE), profiles(listOf(EXT_PICO)))
        assertEquals(listOf(TOUCH, PICO_4, PICO_NEO3, HAND), profiles(listOf(EXT_HAND), api11 = true), "in the core since 1.1")
        assertEquals(listOf(TOUCH, PICO_4, PICO_NEO3, PICO_ULTRA, HAND),
            profiles(listOf(EXT_HAND, EXT_PICO, EXT_PICO_ULTRA)))
        assertEquals(listOf(TOUCH, VIVE_FOCUS3, SIMPLE), profiles(listOf(EXT_VIVE_FOCUS3)), "HTC: hands are never enabled there")
    }

    @Test
    fun `HTC headsets get no bare hands, all others keep them`() {
        val offered = listOf(EXT_HAND, EXT_VIVE_FOCUS3, "XR_FB_passthrough")
        assertEquals(listOf(EXT_VIVE_FOCUS3, "XR_FB_passthrough"), InteractionProfiles.usable(offered, "HTC"))
        for (other in listOf("Oculus", "Pico", "samsung", null)) assertEquals(offered, InteractionProfiles.usable(offered, other))
    }

    @Test
    fun `the test mode leaves hands, and without them the simple controller`() {
        assertEquals(listOf(HAND), profiles(listOf(EXT_HAND, EXT_PICO), true, setOf(XrMissing.TOUCH)))
        // "hands" hides the extension itself, so it is not enabled.
        assertEquals(listOf(SIMPLE), profiles(listOf(EXT_PICO), true, setOf(XrMissing.TOUCH, XrMissing.HANDS)))
    }

    /** One path that a profile does not have, and the runtime refuses its whole list. From the OpenXR registry (xr.xml). */
    @Test
    fun `only paths the profile has, for both hands`() {
        val buttons = setOf("aim /input/aim/pose", "trigger /input/trigger/value", "thumbstick /input/thumbstick")
        val left = buttons + setOf("primary /input/x/click", "secondary /input/y/click")
        val right = buttons + setOf("primary /input/a/click", "secondary /input/b/click")
        val hand = setOf("aim /input/aim/pose", "trigger /input/pinch_ext/value")
        val simple = setOf("aim /input/aim/pose", "trigger /input/select/click", "secondary /input/menu/click")
        val expected = mapOf(TOUCH to (left to right), PICO_4 to (left to right), PICO_NEO3 to (left to right),
            PICO_ULTRA to (left to right), VIVE_FOCUS3 to (left to right), HAND to (hand to hand), SIMPLE to (simple to simple))
        val seen = HashMap<String, MutableList<String>>()
        for (extensions in listOf(emptyList(), listOf(EXT_HAND, EXT_PICO, EXT_PICO_ULTRA, EXT_VIVE_FOCUS3))) {
            var profile = ""
            for (line in InteractionProfiles.suggestions(extensions, false, emptySet())) {
                if (line.startsWith("/")) profile = line.also { seen[it] = ArrayList() } else seen.getValue(profile) += line
            }
        }
        assertEquals(expected.keys, seen.keys)
        for ((profile, bindings) in seen) {
            fun of(hand: String) = bindings.filter { " /user/hand/$hand/" in it }.map { it.replace("/user/hand/$hand", "") }.toSet()
            assertEquals(expected.getValue(profile), of("left") to of("right"), profile)
        }
    }

    @Test
    fun `a pinch presses at 0,8 and lets go at 0,6, on the trigger's own limits`() {
        assertEquals(0.6f, Pinch.toTrigger(0.8f), 1e-5f)
        assertEquals(0.35f, Pinch.toTrigger(0.6f), 1e-5f)
        assertEquals(0f, Pinch.toTrigger(0f))
        assertEquals(1f, Pinch.toTrigger(1f))
        assertTrue(Pinch.toTrigger(0.79f) < 0.6f && Pinch.toTrigger(0.61f) > 0.35f)
        val steps = (0..100).map { Pinch.toTrigger(it / 100f) }
        assertEquals(steps.sorted(), steps, "never backwards")
    }

    @Test
    fun `the native frame says which hand is bare, and only its value is a pinch`() {
        val values = FloatArray(2 * ControllerFrame.HAND_FLOATS + ControllerFrame.HEAD_FLOATS)
        values[0] = 1f
        values[9] = 0.7f
        values[14] = 1f
        values[ControllerFrame.HAND_FLOATS] = 1f
        values[ControllerFrame.HAND_FLOATS + 9] = 0.7f
        val frame = ControllerFrame.fromArray(values)
        assertTrue(frame.left.byHand && !frame.right.byHand)
        assertEquals(Pinch.toTrigger(0.7f), frame.left.trigger)
        assertEquals(0.7f, frame.right.trigger)
    }
}
