package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrSessionStateTest {
    @Test
    fun `maps every OpenXR session state value`() {
        val expected = listOf("UNKNOWN", "IDLE", "READY", "SYNCHRONIZED", "VISIBLE", "FOCUSED", "STOPPING", "LOSS_PENDING", "EXITING")
        expected.forEachIndexed { value, name -> assertEquals(name, XrSessionState.fromNative(value).name) }
    }

    @Test
    fun `unknown values map to UNKNOWN`() {
        assertEquals(XrSessionState.UNKNOWN, XrSessionState.fromNative(42))
        assertEquals(XrSessionState.UNKNOWN, XrSessionState.fromNative(-1))
    }

    @Test
    fun `only VISIBLE and FOCUSED are visible`() {
        assertTrue(XrSessionState.VISIBLE.isVisible)
        assertTrue(XrSessionState.FOCUSED.isVisible)
        assertFalse(XrSessionState.SYNCHRONIZED.isVisible)
        assertFalse(XrSessionState.READY.isVisible)
    }
}
