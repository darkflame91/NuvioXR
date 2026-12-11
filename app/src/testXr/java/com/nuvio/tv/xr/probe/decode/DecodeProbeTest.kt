package com.nuvio.tv.xr.probe.decode

import com.nuvio.xr.runtime.diag.ProbeReportJson
import com.nuvio.xr.runtime.diag.ProbeStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DecodeProbeTest {

    private val ms = 1_000_000L

    @Test
    fun `stats of a steady 60 fps stream`() {
        // Start at 0, first frame after 100 ms, then one frame every 1/60 s for 2 s.
        val frames = LongArray(121) { 100 * ms + it * 1_000_000_000L / 60 }
        val s = ThroughputStats.compute(0, frames, frames.last() + 5 * ms)
        assertEquals(121, s.frames)
        assertEquals(100.0, s.firstFrameMs!!, 0.001)
        assertEquals(60.0, s.avgFps!!, 0.01)
        assertEquals(60.0, s.steadyFps!!, 0.01)
        assertEquals(60.0, s.min1sFps!!, 1.0)
        assertEquals(16.67, s.intervalP50Ms!!, 0.01)
        assertEquals(16.67, s.intervalMaxMs!!, 0.01)
    }

    @Test
    fun `steady fps skips warm-up and min window sees a stall`() {
        // 10 slow frames (100 ms apart), then 190 fast frames (5 ms apart, 200 fps), with a 400 ms stall in the middle.
        val times = ArrayList<Long>()
        var t = 0L
        repeat(10) { t += 100 * ms; times += t }
        repeat(95) { t += 5 * ms; times += t }
        t += 400 * ms
        repeat(95) { t += 5 * ms; times += t }
        val s = ThroughputStats.compute(0, times.toLongArray(), t)
        assertTrue(s.steadyFps!! > s.avgFps!!, "steady ${s.steadyFps} should exceed avg ${s.avgFps}")
        assertNotNull(s.min1sFps)
        assertEquals(405.0, s.intervalMaxMs!!, 0.001)
        assertEquals(5.0, s.intervalP50Ms!!, 0.001)
    }

    @Test
    fun `stats with no or one frame`() {
        val empty = ThroughputStats.compute(0, LongArray(0), 50 * ms)
        assertEquals(0, empty.frames)
        assertNull(empty.avgFps)
        assertNull(empty.firstFrameMs)
        assertEquals(50.0, empty.elapsedMs, 0.001)
        val one = ThroughputStats.compute(0, longArrayOf(20 * ms), 30 * ms)
        assertEquals(20.0, one.firstFrameMs!!, 0.001)
        assertNull(one.avgFps)
        assertNull(one.min1sFps)
    }

    @Test
    fun `percentile is nearest rank`() {
        val list = (1..100).map { it.toDouble() }
        assertEquals(50.0, ThroughputStats.percentile(list, 0.5))
        assertEquals(95.0, ThroughputStats.percentile(list, 0.95))
        assertEquals(1.0, ThroughputStats.percentile(listOf(1.0), 0.95))
        assertNull(ThroughputStats.percentile(emptyList(), 0.5))
    }

    @Test
    fun `codec ranking prefers c2 qti hardware then omx qcom then software`() {
        val ranked = CodecRanking.rank(
            listOf(
                CodecCandidate("c2.android.hevc.decoder", hardware = false),
                CodecCandidate("OMX.qcom.video.decoder.hevc", hardware = true),
                CodecCandidate("c2.qti.hevc.decoder.secure", hardware = true, secure = true),
                CodecCandidate("c2.qti.hevc.decoder", hardware = true),
                CodecCandidate("OMX.google.hevc.decoder", hardware = false, alias = true),
            ),
        ).map { it.name }
        assertEquals(
            listOf("c2.qti.hevc.decoder", "OMX.qcom.video.decoder.hevc", "c2.android.hevc.decoder",
                "OMX.google.hevc.decoder", "c2.qti.hevc.decoder.secure"),
            ranked,
        )
    }

    @Test
    fun `primary and alternates`() {
        val list = listOf(
            CodecCandidate("c2.android.avc.decoder", hardware = false),
            CodecCandidate("c2.qti.avc.decoder", hardware = true),
            CodecCandidate("OMX.qcom.video.decoder.avc", hardware = true),
            CodecCandidate("c2.qti.avc.decoder.low_latency", hardware = true, alias = true),
            CodecCandidate("c2.qti.avc.decoder.secure", hardware = true, secure = true),
            CodecCandidate("OMX.qcom.video.decoder.avc.secure", hardware = true, secure = true),
        )
        assertEquals("c2.qti.avc.decoder", CodecRanking.primary(list)?.name)
        assertEquals(listOf("OMX.qcom.video.decoder.avc"), CodecRanking.alternates(list, includeSoftware = false).map { it.name })
        assertEquals(listOf("OMX.qcom.video.decoder.avc", "c2.android.avc.decoder"),
            CodecRanking.alternates(list, includeSoftware = true).map { it.name })
        assertNull(CodecRanking.primary(listOf(CodecCandidate("x", hardware = true, sizeSupported = false))))
    }

    @Test
    fun `plan resolves base url, filters and a single url`() {
        val all = DecodeProbePlan.resolve(null, null, null, null)
        assertEquals(DecodeProbePlan.ITEMS.size, all.size)
        assertTrue(all.all { it.second.startsWith("http://127.0.0.1:8765/") })
        assertTrue(DecodeProbePlan.ITEMS.map { it.id }.toSet().size == DecodeProbePlan.ITEMS.size, "ids unique")
        assertTrue(DecodeProbePlan.ITEMS.any { it.doubleRate && it.path.contains("hevc") })
        assertTrue(DecodeProbePlan.ITEMS.any { it.doubleRate && it.id.contains("mvc") })

        val filtered = DecodeProbePlan.resolve("http://10.0.0.2:9000/", null, null, "2160p, mvc")
        assertTrue(filtered.isNotEmpty())
        assertTrue(filtered.all { it.first.id.contains("2160p") || it.first.id.contains("mvc") })
        assertTrue(filtered.all { it.second.startsWith("http://10.0.0.2:9000/") && !it.second.contains("9000//") })

        val single = DecodeProbePlan.resolve(null, "http://h/x/movie.mkv?x=1", 24.0, "ignored")
        assertEquals(1, single.size)
        assertEquals("http://h/x/movie.mkv?x=1", single[0].second)
        assertEquals(24.0, single[0].first.nominalFps)
        assertTrue(single[0].first.doubleRate)
        assertEquals(30.0, DecodeProbePlan.resolve(null, "http://h/a.mp4", null, null)[0].first.nominalFps)
    }

    @Test
    fun `cache name is file system safe`() {
        val name = DecodeProbePlan.cacheName("http://127.0.0.1:8765/3d/a b#.mp4?q=1")
        assertTrue(name.matches(Regex("[A-Za-z0-9._-]+")), name)
        assertTrue(name.endsWith("a_b_.mp4"), name)
    }

    private fun pass(purpose: String, mode: PassMode, fps: Double?, steady: Double, out: Int = 300, dropped: Int = 0, error: String? = null) =
        PassResult(
            codec = "c2.qti.hevc.decoder", hardware = true, mode = mode, targetFps = fps, purpose = purpose,
            output = "imagereader", createMs = 12.0, framesIn = out + 4, framesOut = out, rendered = out - dropped,
            dropped = dropped, maxLateMs = if (mode == PassMode.PACED) 3.0 else null, loops = 0, stopReason = "frames",
            stats = ThroughputStats(out, 40.0, 5000.0, steady, steady, steady, 10.0, 12.0, 20.0),
            outputFormat = mapOf("color-transfer" to "6"), error = error,
        )

    private val item = DecodeItem("hevc_1080p30", "a/b.mp4", "label", 30.0, doubleRate = true)

    @Test
    fun `verdicts for nominal and double rate`() {
        val ok = ItemResult(item, "http://x/a/b.mp4", "ok", passes = listOf(
            pass(ItemResult.PURPOSE_UNPACED, PassMode.UNPACED, null, 160.0),
            pass(ItemResult.PURPOSE_PACED_NOMINAL, PassMode.PACED, 30.0, 30.0),
            pass(ItemResult.PURPOSE_PACED_2X, PassMode.PACED, 60.0, 60.0, out = 600, dropped = 2),
        ))
        assertEquals("PASS", DecodeVerdict.nominal(ok).first)
        assertEquals("PASS", DecodeVerdict.doubleRate(ok)!!.first)

        val marginal = ok.copy(passes = listOf(
            pass(ItemResult.PURPOSE_UNPACED, PassMode.UNPACED, null, 65.0),
            pass(ItemResult.PURPOSE_PACED_2X, PassMode.PACED, 60.0, 59.0, out = 600, dropped = 20),
        ))
        assertEquals("MARGINAL", DecodeVerdict.doubleRate(marginal)!!.first)

        val fail = ok.copy(passes = listOf(
            pass(ItemResult.PURPOSE_UNPACED, PassMode.UNPACED, null, 50.0),
            pass(ItemResult.PURPOSE_PACED_2X, PassMode.PACED, 60.0, 50.0, out = 600, dropped = 100),
        ))
        assertEquals("FAIL", DecodeVerdict.doubleRate(fail)!!.first)

        val error = ok.copy(passes = listOf(pass(ItemResult.PURPOSE_UNPACED, PassMode.UNPACED, null, 200.0, error = "boom")))
        assertEquals("FAIL", DecodeVerdict.nominal(error).first)
        assertEquals("FAIL", DecodeVerdict.nominal(ok.copy(passes = emptyList())).first)
        assertNull(DecodeVerdict.doubleRate(ok.copy(item = item.copy(doubleRate = false))))
    }

    @Test
    fun `report json has schema, summary and passes`() {
        val r = ItemResult(item, "http://x/a/b.mp4", "ok", null, DownloadInfo(10_000_000, 1000.0, cached = false),
            TrackInfo("video/hevc", 1920, 1080, 30.0, mapOf("profile" to "1")),
            listOf(CodecCandidate("c2.qti.hevc.decoder", true)),
            listOf(
                pass(ItemResult.PURPOSE_UNPACED, PassMode.UNPACED, null, 160.04),
                pass(ItemResult.PURPOSE_PACED_NOMINAL, PassMode.PACED, 30.0, 30.0),
                pass(ItemResult.PURPOSE_PACED_2X, PassMode.PACED, 60.0, 60.0),
            ))
        val skipped = ItemResult(item.copy(id = "gone", doubleRate = false), "http://x/gone.mp4", "skipped", "missing on the server (HTTP 404)")
        val json = DecodeProbeJson.report("run1", "done", "2026-12-11T10:00:00Z", "2026-12-11T10:05:00Z",
            mapOf("model" to "Quest 2"), "http://127.0.0.1:8765", listOf(r, skipped), listOf("e1"))
        // Round-trips through the serializer.
        val parsed = Json.parseToJsonElement(Json.encodeToString(JsonElement.serializer(), json)).jsonObject
        assertEquals("nuvioxr.probe.g", parsed["schema"]!!.jsonPrimitive.content)
        assertEquals("done", parsed["state"]!!.jsonPrimitive.content)
        val summary = parsed["summary"]!!.jsonArray
        assertEquals(2, summary.size)
        val row = summary[0] as JsonObject
        assertEquals("c2.qti.hevc.decoder", row["codec"]!!.jsonPrimitive.content)
        assertEquals("160.0", row["unpacedFps"]!!.jsonPrimitive.content)
        assertEquals("PASS", row["verdict"]!!.jsonPrimitive.content)
        assertEquals("PASS", row["doubleRateVerdict"]!!.jsonPrimitive.content)
        assertEquals("SKIPPED", (summary[1] as JsonObject)["verdict"]!!.jsonPrimitive.content)
        val item0 = parsed["items"]!!.jsonArray[0].jsonObject
        assertEquals(3, item0["passes"]!!.jsonArray.size)
        assertEquals("80.0", item0["download"]!!.jsonObject["mbps"]!!.jsonPrimitive.content)
        assertEquals("1920", item0["track"]!!.jsonObject["width"]!!.jsonPrimitive.content)
        val p0 = item0["passes"]!!.jsonArray[0].jsonObject
        assertEquals("unpaced", p0["mode"]!!.jsonPrimitive.content)
        assertEquals("6", p0["outputFormat"]!!.jsonObject["color-transfer"]!!.jsonPrimitive.content)
        assertTrue(DecodeProbeJson.line(r).contains("[PASS]"))
        assertTrue(DecodeProbeJson.line(skipped).startsWith("gone: SKIPPED"))
    }

    @Test
    fun `summary report has one check per verdict`() {
        val ok = ItemResult(item, "http://x/a/b.mp4", "ok", passes = listOf(
            pass(ItemResult.PURPOSE_UNPACED, PassMode.UNPACED, null, 65.0),
            pass(ItemResult.PURPOSE_PACED_NOMINAL, PassMode.PACED, 30.0, 30.0),
            pass(ItemResult.PURPOSE_PACED_2X, PassMode.PACED, 60.0, 59.0, out = 600, dropped = 20),
        ))
        val skipped = ItemResult(item.copy(id = "gone", doubleRate = false), "http://x/gone.mp4", "skipped", "HTTP 404")
        val report = DecodeProbeJson.probeReport("run1", "Decoder", "done", "2026-12-11T10:05:00Z", "http://x",
            listOf(ok, skipped), listOf("e1"), "probe-g-run1.detail.json")
        assertEquals(listOf("hevc_1080p30", "hevc_1080p30 2x", "gone"), report.checks.map { it.name })
        assertEquals(listOf(ProbeStatus.PASS, ProbeStatus.PARTIAL, ProbeStatus.SKIPPED), report.checks.map { it.status })
        assertEquals(ProbeStatus.PARTIAL, report.status)
        assertEquals(listOf("e1"), report.errors)
        val parsed = ProbeReportJson.parseOrNull(ProbeReportJson.encode(report))!!
        val row = parsed["metrics"]!!.jsonObject["items"]!!.jsonObject["hevc_1080p30"]!!.jsonObject
        assertEquals("c2.qti.hevc.decoder", row["codec"]!!.jsonPrimitive.content)
        assertEquals("20", row["paced2xDropped"]!!.jsonPrimitive.content)

        val allSkipped = DecodeProbeJson.probeReport("run1", "Decoder", "done", "t", "x", listOf(skipped), emptyList(), "d")
        assertEquals(ProbeStatus.SKIPPED, allSkipped.status)
        assertEquals(ProbeStatus.ERROR, DecodeProbeJson.probeReport("run1", "Decoder", "error", "t", "x", listOf(ok), emptyList(), "d").status)
        val passOnly = ok.copy(item = item.copy(doubleRate = false))
        assertEquals(ProbeStatus.PASS, DecodeProbeJson.probeReport("r", "D", "done", "t", "x", listOf(passOnly), emptyList(), "d").status)
        assertEquals(ProbeStatus.PARTIAL, DecodeProbeJson.probeReport("r", "D", "cancelled", "t", "x", listOf(passOnly), emptyList(), "d").status)
    }
}
