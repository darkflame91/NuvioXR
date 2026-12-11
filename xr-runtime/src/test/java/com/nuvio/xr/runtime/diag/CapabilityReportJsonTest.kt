package com.nuvio.xr.runtime.diag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CapabilityReportJsonTest {

    private fun encodeAndParse(report: CapabilityReport): JsonObject =
        Json.parseToJsonElement(CapabilityReportJson.encode(report)).jsonObject

    @Test
    fun `report round-trips through valid JSON with schema header`() {
        val json = encodeAndParse(TestReports.report())
        assertEquals("nuvioxr.capabilities", json["schema"]!!.jsonPrimitive.content)
        assertEquals(CapabilityReport.SCHEMA_VERSION, json["schemaVersion"]!!.jsonPrimitive.int)
        assertEquals("run-1", json["runId"]!!.jsonPrimitive.content)
        assertEquals("1.0 \"beta\"", json["app"]!!.jsonObject["versionName"]!!.jsonPrimitive.content)
        assertEquals(34, json["device"]!!.jsonObject["sdkInt"]!!.jsonPrimitive.int)
        assertEquals(
            true,
            json["device"]!!.jsonObject["xrSystemFeatures"]!!.jsonObject["oculus.hardware.standalone_vr"]!!.jsonPrimitive.boolean,
        )
        val errors = json["errors"]!!.jsonArray
        assertEquals("audio", errors.single().jsonObject["section"]!!.jsonPrimitive.content)
    }

    @Test
    fun `displays list modes and distinct refresh rates`() {
        val display = encodeAndParse(TestReports.report())["displays"]!!.jsonArray.single().jsonObject
        assertEquals(listOf(72.0, 90.0), display["supportedRefreshRates"]!!.jsonArray.map { it.jsonPrimitive.double })
        assertEquals(2, display["modes"]!!.jsonArray.size)
        assertEquals(JsonNull, display["hdr"]!!.jsonObject["maxLuminance"])
    }

    @Test
    fun `codecs carry names next to raw numbers and a per-mime summary`() {
        val codecs = encodeAndParse(TestReports.report())["codecs"]!!.jsonObject
        assertEquals(3, codecs["decoderCount"]!!.jsonPrimitive.int)

        val hevcType = codecs["decoders"]!!.jsonArray[0].jsonObject["types"]!!.jsonArray[0].jsonObject
        val pl = hevcType["profileLevels"]!!.jsonArray[1].jsonObject
        assertEquals(2, pl["profile"]!!.jsonPrimitive.int)
        assertEquals("Main10", pl["profileName"]!!.jsonPrimitive.content)
        assertEquals("Main 5.2", pl["levelName"]!!.jsonPrimitive.content)
        assertEquals(listOf("Main10HDR10"), hevcType["hdrProfiles"]!!.jsonArray.map { it.jsonPrimitive.content })
        val size4k = hevcType["video"]!!.jsonObject["sizes"]!!.jsonArray.first {
            it.jsonObject["size"]!!.jsonPrimitive.content == "3840x2160"
        }.jsonObject
        assertEquals(120.0, size4k["maxFps"]!!.jsonPrimitive.double)

        val summary = codecs["summary"]!!.jsonObject
        val hevc = summary["video/hevc"]!!.jsonArray.single().jsonObject
        assertEquals("c2.qti.hevc.decoder", hevc["name"]!!.jsonPrimitive.content)
        assertEquals(true, hevc["hardware"]!!.jsonPrimitive.boolean)
        assertEquals("8192x4320", hevc["maxSize"]!!.jsonPrimitive.content)
        assertEquals(30.0, hevc["maxFps8k"]!!.jsonPrimitive.double)
        assertEquals(true, hevc["tunneled"]!!.jsonPrimitive.boolean)
        assertEquals(false, summary["video/avc"]!!.jsonArray.single().jsonObject["hardware"]!!.jsonPrimitive.boolean)
        // Every key type is present, empty when no decoder handles it.
        assertEquals(JsonArray(emptyList()), summary["video/mv-hevc"])
        assertEquals(JsonArray(emptyList()), codecs["multiviewTypes"])

        val aac = codecs["decoders"]!!.jsonArray[2].jsonObject["types"]!!.jsonArray[0].jsonObject
        assertEquals(8, aac["audio"]!!.jsonObject["maxInputChannelCount"]!!.jsonPrimitive.int)
    }

    @Test
    fun `openxr section names swapchain formats and lists notable extensions`() {
        val xr = encodeAndParse(TestReports.report())["openxr"]!!.jsonObject
        assertEquals("AVAILABLE", xr["status"]!!.jsonPrimitive.content)
        assertEquals("Oculus", xr["runtimeName"]!!.jsonPrimitive.content)
        assertEquals(7, xr["instanceExtensionCount"]!!.jsonPrimitive.int)
        val notable = xr["notableExtensions"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("XR_FB_display_refresh_rate" in notable)
        assertTrue("XR_FB_passthrough" in notable)
        assertTrue("XR_KHR_composition_layer_equirect2" in notable)
        assertTrue("XR_KHR_android_surface_swapchain" in notable)
        assertTrue("XR_EXT_debug_utils" !in notable)
        val session = xr["session"]!!.jsonObject
        assertEquals(
            listOf("GL_SRGB8_ALPHA8", "GL_RGBA8", "GL_RGBA16F"),
            session["swapchainFormats"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(5, session["displayRefreshRates"]!!.jsonArray.size)
        assertEquals(true, xr["passthrough"]!!.jsonObject["supportsPassthrough"]!!.jsonPrimitive.boolean)
        assertEquals("says \"hi\" — ok", xr["apiLayers"]!!.jsonArray[0].jsonObject["description"]!!.jsonPrimitive.content)
    }

    @Test
    fun `no-runtime report keeps an explicit openxr status and null details`() {
        val report = TestReports.report(
            OpenXrCapsParser.parse("""{"loaderHeaderVersion":"1.1.65","result":-51,"resultName":"XR_ERROR_RUNTIME_UNAVAILABLE","stage":"extensions"}"""),
        ).copy(device = null, audio = null, decoders = emptyList(), displays = emptyList())
        val json = encodeAndParse(report)
        val xr = json["openxr"]!!.jsonObject
        assertEquals("NO_RUNTIME", xr["status"]!!.jsonPrimitive.content)
        assertTrue(xr["statusDetail"]!!.jsonPrimitive.content.startsWith("no OpenXR runtime"))
        assertEquals(JsonNull, xr["system"])
        assertEquals(JsonNull, xr["session"])
        assertEquals(JsonNull, json["device"])
        assertEquals(JsonNull, json["audio"])
        assertEquals(0, json["codecs"]!!.jsonObject["decoderCount"]!!.jsonPrimitive.int)
    }
}
