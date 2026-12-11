package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrProbeResultTest {
    private fun native(result: Int, name: String, stage: String, runtime: String = "", system: String = "") =
        arrayOf<String?>(result.toString(), name, stage, runtime, if (runtime.isEmpty()) "" else "1.2.3", system, "17")

    @Test
    fun `successful probe is AVAILABLE with runtime and system names`() {
        val result = XrProbeResult.fromNative(native(0, "XR_SUCCESS", "done", "Oculus", "Oculus Quest2"))
        assertEquals(XrProbeResult.Status.AVAILABLE, result.status)
        assertTrue(result.isAvailable)
        assertEquals("Oculus", result.runtimeName)
        assertEquals("1.2.3", result.runtimeVersion)
        assertEquals("Oculus Quest2", result.systemName)
        assertEquals(17, result.extensionCount)
    }

    @Test
    fun `runtime unavailable is NO_RUNTIME`() {
        val result = XrProbeResult.fromNative(native(-51, "XR_ERROR_RUNTIME_UNAVAILABLE", "extensions"))
        assertEquals(XrProbeResult.Status.NO_RUNTIME, result.status)
        assertNull(result.runtimeName)
    }

    @Test
    fun `any failure before an instance exists is NO_RUNTIME`() {
        assertEquals(XrProbeResult.Status.NO_RUNTIME, XrProbeResult.fromNative(native(-2, "XR_ERROR_RUNTIME_FAILURE", "loader")).status)
        assertEquals(XrProbeResult.Status.NO_RUNTIME, XrProbeResult.fromNative(native(-6, "XR_ERROR_INITIALIZATION_FAILED", "extensions")).status)
    }

    @Test
    fun `form factor errors are NO_HMD`() {
        assertEquals(XrProbeResult.Status.NO_HMD, XrProbeResult.fromNative(native(-35, "XR_ERROR_FORM_FACTOR_UNAVAILABLE", "system", "Oculus")).status)
        assertEquals(XrProbeResult.Status.NO_HMD, XrProbeResult.fromNative(native(-34, "XR_ERROR_FORM_FACTOR_UNSUPPORTED", "system", "Oculus")).status)
    }

    @Test
    fun `other instance errors are ERROR`() {
        assertEquals(XrProbeResult.Status.ERROR, XrProbeResult.fromNative(native(-9, "XR_ERROR_EXTENSION_NOT_PRESENT", "instance")).status)
    }

    @Test
    fun `malformed arrays never throw`() {
        assertEquals(XrProbeResult.Status.NATIVE_UNAVAILABLE, XrProbeResult.fromNative(null).status)
        assertEquals(XrProbeResult.Status.NATIVE_UNAVAILABLE, XrProbeResult.fromNative(arrayOf("0")).status)
        val garbage = XrProbeResult.fromNative(arrayOf(null, null, null, null, null, null, null))
        assertEquals(XrProbeResult.Status.ERROR, garbage.status)
        assertEquals(0, garbage.extensionCount)
    }
}
