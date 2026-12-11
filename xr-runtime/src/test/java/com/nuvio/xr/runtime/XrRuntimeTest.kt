package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class XrRuntimeTest {
    @Test
    fun `loadNative returns false instead of throwing when the library is missing`() {
        // The JVM test classpath has no libnuvio_xr; this is the non-XR-device path.
        assertFalse(XrRuntime.loadNative())
        assertFalse(XrRuntime.isNativeLoaded)
        assertFalse(XrRuntime.loadNative())  // cached, still no throw
    }

    @Test
    fun `immersive session registration gates OpenXR probes`() {
        assertFalse(XrRuntime.isImmersiveSessionActive)
        XrRuntime.immersiveSessionStarting()
        try {
            kotlin.test.assertTrue(XrRuntime.isImmersiveSessionActive)
        } finally {
            XrRuntime.immersiveSessionClosed()
        }
        assertFalse(XrRuntime.isImmersiveSessionActive)
        XrRuntime.immersiveSessionClosed()  // extra close never goes negative
        assertFalse(XrRuntime.isImmersiveSessionActive)
    }

    @Test
    fun `log lines are structured and quote values with spaces`() {
        val line = XrLog.format("session", "state", arrayOf("state" to XrSessionState.FOCUSED, "reason" to "user quit", "n" to null))
        assertEquals("[session] state state=FOCUSED reason=\"user quit\" n=null", line)
    }
}
