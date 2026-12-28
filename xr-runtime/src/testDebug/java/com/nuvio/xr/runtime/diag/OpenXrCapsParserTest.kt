package com.nuvio.xr.runtime.diag

import com.nuvio.xr.runtime.XrRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenXrCapsParserTest {

    @Test
    fun `parses a full native capability document`() {
        val info = OpenXrCapsParser.parse(TestReports.QUEST_OPENXR_JSON)
        assertEquals("AVAILABLE", info.status)
        assertEquals("Oculus", info.runtimeName)
        assertEquals("81.951.0", info.runtimeVersion)
        assertEquals("1.1.0", info.instanceApiVersion)
        assertEquals(7, info.instanceExtensions.size)
        assertEquals(4, info.instanceExtensions.first { it.name == "XR_FB_passthrough" }.version)
        assertEquals("Oculus Quest2", info.system?.name)
        assertEquals(10291L, info.system?.vendorId)
        val stereo = info.viewConfigurations.single()
        assertEquals(2, stereo.views.size)
        assertEquals(1440, stereo.views[0].recommendedWidth)
        assertEquals(listOf("XR_ENVIRONMENT_BLEND_MODE_OPAQUE"), stereo.blendModes)
        assertEquals("3.0.0", info.glesMin)
        assertEquals(listOf(35907L, 32856L, 34842L), info.session?.swapchainFormats)
        assertEquals(listOf(60f, 72f, 80f, 90f, 120f), info.session?.displayRefreshRates)
        assertEquals(72f, info.session?.currentDisplayRefreshRate)
        assertEquals(listOf("PASSTHROUGH"), info.passthrough?.capabilities)
        assertNull(info.sessionSkipped)
    }

    @Test
    fun `missing runtime is reported as NO_RUNTIME`() {
        val info = OpenXrCapsParser.parse(
            """{"loaderHeaderVersion":"1.1.65","apiLayers":[],"result":-51,"resultName":"XR_ERROR_RUNTIME_UNAVAILABLE","stage":"extensions"}""",
        )
        assertEquals("NO_RUNTIME", info.status)
        assertEquals("1.1.65", info.loaderHeaderVersion)
        assertTrue(info.instanceExtensions.isEmpty())
        assertNull(info.system)
    }

    @Test
    fun `missing HMD is NO_HMD and unknown failures are ERROR`() {
        assertEquals(
            "NO_HMD",
            OpenXrCapsParser.parse("""{"result":-35,"resultName":"XR_ERROR_FORM_FACTOR_UNAVAILABLE","stage":"system"}""").status,
        )
        assertEquals(
            "ERROR",
            OpenXrCapsParser.parse("""{"result":-41,"resultName":"XR_ERROR_LIMIT_REACHED","stage":"instance"}""").status,
        )
    }

    @Test
    fun `skipped, native-unavailable and malformed inputs never throw`() {
        val skipped = OpenXrCapsParser.parse("""{"skipped":"${XrRuntime.SKIPPED_IMMERSIVE_SESSION}"}""")
        assertEquals("SKIPPED", skipped.status)
        assertTrue(skipped.statusDetail.contains("one XrInstance per process"))
        assertEquals("NATIVE_UNAVAILABLE", OpenXrCapsParser.parse("""{"nativeUnavailable":"no lib"}""").status)
        assertEquals("ERROR", OpenXrCapsParser.parse("not json").status)
        assertEquals("ERROR", OpenXrCapsParser.parse("[1,2]").status)
        // Wrong types are ignored field by field.
        val odd = OpenXrCapsParser.parse("""{"result":0,"stage":"done","runtimeName":5,"instanceExtensions":"x","system":[]}""")
        assertEquals("AVAILABLE", odd.status)
        assertNull(odd.runtimeName)
        assertTrue(odd.instanceExtensions.isEmpty())
        assertNull(odd.system)
    }

    @Test
    fun `collecting without native code reports NATIVE_UNAVAILABLE`() {
        // JVM: libnuvio_xr is missing, which is the same path as an unsupported ABI on a device.
        val info = OpenXrCapsParser.parse(XrRuntime.collectOpenXrCapabilitiesJson(android.content.ContextWrapper(null), true))
        assertEquals("NATIVE_UNAVAILABLE", info.status)
    }
}
