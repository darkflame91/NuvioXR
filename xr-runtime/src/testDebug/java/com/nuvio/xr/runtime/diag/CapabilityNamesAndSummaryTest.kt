package com.nuvio.xr.runtime.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CapabilityNamesAndSummaryTest {

    @Test
    fun `profile and level names`() {
        assertEquals("High", CapabilityNames.profileName("video/avc", 8))
        assertEquals("5.1", CapabilityNames.levelName("video/avc", 0x8000))
        assertEquals("Main10HDR10Plus", CapabilityNames.profileName("video/hevc", 0x2000))
        assertEquals("Main 1", CapabilityNames.levelName("video/hevc", 0x1))
        assertEquals("High 6.2", CapabilityNames.levelName("video/hevc", 0x2000000))
        assertEquals("Profile2HDR", CapabilityNames.profileName("video/x-vnd.on2.vp9", 0x1000))
        assertEquals("2", CapabilityNames.levelName("video/av01", 0x1))
        assertEquals("5.1", CapabilityNames.levelName("video/av01", 0x2000))
        assertEquals("7.3", CapabilityNames.levelName("video/av01", 0x800000))
        assertEquals("dvhe.st(8)", CapabilityNames.profileName("video/dolby-vision", 0x100))
        assertNull(CapabilityNames.profileName("video/unknown", 1))
        assertEquals("Main 5.2", CapabilityNames.maxLevelName("video/hevc", listOf(ProfileLevel(1, 0x4000), ProfileLevel(2, 0x40000))))
        assertNull(CapabilityNames.maxLevelName("video/hevc", emptyList()))
    }

    @Test
    fun `hdr profiles and multiview detection`() {
        assertEquals(
            listOf("Main10HDR10", "Main10HDR10Plus"),
            CapabilityNames.hdrProfiles("video/hevc", listOf(ProfileLevel(2, 1), ProfileLevel(0x1000, 1), ProfileLevel(0x2000, 1))),
        )
        assertEquals(listOf("dvhe.stn(5)"), CapabilityNames.hdrProfiles("video/dolby-vision", listOf(ProfileLevel(0x20, 1))))
        assertTrue(CapabilityNames.isMultiviewMime("video/mv-hevc"))
        assertTrue(CapabilityNames.isMultiviewMime("video/x-mvc"))
        assertFalse(CapabilityNames.isMultiviewMime("video/hevc"))
    }

    @Test
    fun `misc names`() {
        assertEquals("GL_SRGB8_ALPHA8", CapabilityNames.glFormatName(0x8C43))
        assertEquals("0x1234", CapabilityNames.glFormatName(0x1234))
        assertEquals("5.1 (0xfc)", CapabilityNames.channelMaskName(0xFC))
        assertEquals("3 ch (0x1c)", CapabilityNames.channelMaskName(0x1C))
        assertEquals("E_AC3_JOC", CapabilityNames.encodingName(18))
        assertEquals("ENCODING_99", CapabilityNames.encodingName(99))
        assertEquals("BUILTIN_SPEAKER", CapabilityNames.audioDeviceTypeName(2))
        assertEquals("MULTICHANNEL", CapabilityNames.immersiveAudioLevelName(1))
        assertFalse(CapabilityNames.isLikelyHardware("c2.android.hevc.decoder"))
        assertTrue(CapabilityNames.isLikelyHardware("c2.qti.hevc.decoder"))
        assertEquals("72", CapabilitySummary.fmt(72.0))
        assertEquals("59.9", CapabilitySummary.fmt(59.94))
        assertEquals("-", CapabilitySummary.fmt(null))
    }

    @Test
    fun `codec summary orders hardware first and falls back to the name heuristic`() {
        val swHevc = TestReports.HW_HEVC.copy(name = "c2.android.hevc.decoder", hardwareAccelerated = null, softwareOnly = null)
        val alias = TestReports.HW_HEVC.copy(name = "OMX.qcom.video.decoder.hevc", alias = true)
        val hevc = CodecSummary.summarize(listOf(swHevc, TestReports.HW_HEVC, alias))["video/hevc"]!!
        assertEquals(listOf("c2.qti.hevc.decoder", "c2.android.hevc.decoder"), hevc.map { it.name })
        assertEquals(listOf(true, false), hevc.map { it.hardware })
        assertEquals(120.0, hevc[0].fps4k)
        assertEquals(60.0, hevc[0].achievable4k)
        assertEquals(listOf("Main", "Main10", "Main10HDR10"), hevc[0].profiles)
    }

    @Test
    fun `summary sections are readable and complete`() {
        val sections = CapabilitySummary.sections(TestReports.report())
        assertEquals(listOf("OpenXR", "Video decoders", "Displays", "Audio", "Device", "Collection errors"), sections.map { it.title })
        val xr = sections[0].lines
        assertEquals("AVAILABLE: OpenXR runtime and HMD available", xr[0])
        assertTrue(xr.any { it.startsWith("Runtime: Oculus 81.951.0") })
        assertTrue(xr.any { it == "PRIMARY_STEREO: 2 views, recommended 1440x1584 (max 2880x3168), blend OPAQUE" })
        assertTrue(xr.any { it.startsWith("Refresh rates: 60, 72, 80, 90, 120 Hz (current 72)") })
        assertTrue(xr.any { it.startsWith("Swapchain formats: 3 (GL_SRGB8_ALPHA8") })
        val video = sections[1].lines
        assertTrue(video.any { it.startsWith("video/hevc c2.qti.hevc.decoder: max 8192x4320, 1080p 240 / 4K 120 / 8K 30 fps") })
        assertTrue(video.any { it.startsWith("video/avc c2.android.avc.decoder (sw)") })
        assertTrue("video/av01: no decoder" in video)
        assertTrue("Multiview (MV-HEVC/MVC) types: none" in video)
        assertTrue(sections[3].lines[0].startsWith("Spatializer: level NONE, available false"))
    }

    @Test
    fun `skipped openxr is explained in the summary`() {
        val report = TestReports.report(OpenXrCapsParser.parse("""{"skipped":"immersive session open"}"""))
        assertEquals("SKIPPED: immersive session open", CapabilitySummary.sections(report)[0].lines.single())
    }
}
