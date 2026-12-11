package com.nuvio.xr.runtime.diag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ProbeReportJsonTest {

    private fun report(): ProbeReport {
        var now = 1_000L
        val recorder = ProbeRecorder("b", "ExoPlayer → texture", "run-7", clockMs = { now })
        now += 250
        recorder.event("item", "http://127.0.0.1:8765/a.mp4")
        recorder.metric("contentFps", 30.0)
        recorder.metric("nan", Double.NaN)
        recorder.metric("dist", Distribution.of(listOf(1.0, 2.0, 3.0)))
        recorder.metric("nested", mapOf("list" to listOf(1, "x", null), "flag" to true))
        recorder.check("playing", true, "rendered=540")
        recorder.check("fps", ProbeStatus.FAIL, "shown 20 fps")
        recorder.needsUser("look at the quad")
        return recorder.build("2026-12-11T10:00:00.000Z", "summary \"quoted\"")
    }

    @Test
    fun `report serializes with schema header, metrics, checks and events`() {
        val json = Json.parseToJsonElement(ProbeReportJson.encode(report())).jsonObject
        assertEquals("nuvioxr.probe", json["schema"]!!.jsonPrimitive.content)
        assertEquals(ProbeReport.SCHEMA_VERSION, json["schemaVersion"]!!.jsonPrimitive.int)
        assertEquals("b", json["probe"]!!.jsonPrimitive.content)
        assertEquals("PARTIAL", json["status"]!!.jsonPrimitive.content)
        assertEquals("summary \"quoted\"", json["summary"]!!.jsonPrimitive.content)
        val metrics = json["metrics"]!!.jsonObject
        assertEquals(30.0, metrics["contentFps"]!!.jsonPrimitive.double)
        assertEquals(JsonNull, metrics["nan"])
        assertEquals(2.0, metrics["dist"]!!.jsonObject["p50"]!!.jsonPrimitive.double)
        assertEquals(3, metrics["nested"]!!.jsonObject["list"]!!.jsonArray.size)
        assertEquals("FAIL", json["checks"]!!.jsonArray[1].jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(250, json["events"]!!.jsonArray[0].jsonObject["tMs"]!!.jsonPrimitive.int)
        assertEquals("look at the quad", json["needsUser"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun `overall status rules`() {
        fun c(vararg s: ProbeStatus) = s.map { ProbeCheck("x", it, "") }
        assertEquals(ProbeStatus.SKIPPED, ProbeRecorder.overallStatus(emptyList()))
        assertEquals(ProbeStatus.PASS, ProbeRecorder.overallStatus(c(ProbeStatus.PASS, ProbeStatus.SKIPPED)))
        assertEquals(ProbeStatus.FAIL, ProbeRecorder.overallStatus(c(ProbeStatus.FAIL, ProbeStatus.ERROR)))
        assertEquals(ProbeStatus.PARTIAL, ProbeRecorder.overallStatus(c(ProbeStatus.PASS, ProbeStatus.ERROR)))
        assertEquals(ProbeStatus.PARTIAL, ProbeRecorder.overallStatus(c(ProbeStatus.SKIPPED, ProbeStatus.FAIL)))
    }

    @Test
    fun `index keeps the latest result per probe and ignores foreign files`() {
        val b = ProbeReportJson.toJson(report())
        val a = ProbeReportJson.toJson(report().copy(probe = "a", status = ProbeStatus.PASS, runId = null))
        val text = ProbeReportJson.encodeIndex(
            ProbeReportJson.index("2026-12-11T10:00:01Z", mapOf("probe-b-latest.json" to b, "probe-a-latest.json" to a)),
        )
        val index = Json.parseToJsonElement(text).jsonObject
        assertEquals("nuvioxr.probes", index["schema"]!!.jsonPrimitive.content)
        val probes = index["probes"]!!.jsonObject
        assertEquals(listOf("a", "b"), probes.keys.toList())
        assertEquals("PASS", probes["a"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, probes["a"]!!.jsonObject["runId"])
        assertEquals("probe-b-latest.json", probes["b"]!!.jsonObject["file"]!!.jsonPrimitive.content)
        assertNull(ProbeReportJson.parseOrNull("""{"schema":"nuvioxr.capabilities"}"""))
        assertNull(ProbeReportJson.parseOrNull("not json"))
        assertNotNull(ProbeReportJson.parseOrNull(ProbeReportJson.encode(report())))
    }
}
