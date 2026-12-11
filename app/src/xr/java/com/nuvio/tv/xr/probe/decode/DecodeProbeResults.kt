package com.nuvio.tv.xr.probe.decode

import com.nuvio.xr.runtime.diag.ProbeRecorder
import com.nuvio.xr.runtime.diag.ProbeReport
import com.nuvio.xr.runtime.diag.ProbeStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Output-rate statistics of one decode pass (times in ns from the same monotonic clock). Pure: unit-tested. */
data class ThroughputStats(
    val frames: Int,
    /** From codec start to the first output frame. */
    val firstFrameMs: Double?,
    /** From codec start to the end of the pass. */
    val elapsedMs: Double,
    /** Frames per second from the first to the last output frame. */
    val avgFps: Double?,
    /** Same, without the first 10 % of frames (decoder warm-up). */
    val steadyFps: Double?,
    /** Lowest number of frames in any 1-second window between the first and the last frame (null if < 1 s). */
    val min1sFps: Double?,
    val intervalP50Ms: Double?,
    val intervalP95Ms: Double?,
    val intervalMaxMs: Double?,
) {
    companion object {
        private const val SECOND_NS = 1_000_000_000L

        fun compute(startNs: Long, outputNs: LongArray, endNs: Long): ThroughputStats {
            val n = outputNs.size
            val elapsedMs = (endNs - startNs) / 1e6
            if (n == 0) return ThroughputStats(0, null, elapsedMs, null, null, null, null, null, null)
            val firstMs = (outputNs[0] - startNs) / 1e6
            fun rate(from: Int): Double? {
                val span = outputNs[n - 1] - outputNs[from]
                return if (n - 1 - from <= 0 || span <= 0) null else (n - 1 - from) * 1e9 / span
            }
            val warmup = if (n >= 10) n / 10 else 0
            var min1s: Double? = null
            if (outputNs[n - 1] - outputNs[0] >= SECOND_NS) {
                var j = 0
                var best = Int.MAX_VALUE
                for (i in 0 until n) {
                    val windowEnd = outputNs[i] + SECOND_NS
                    if (windowEnd > outputNs[n - 1]) break
                    if (j < i) j = i
                    while (j < n && outputNs[j] < windowEnd) j++
                    best = minOf(best, j - i)
                }
                if (best != Int.MAX_VALUE) min1s = best.toDouble()
            }
            val intervals = DoubleArray(maxOf(0, n - 1)) { (outputNs[it + 1] - outputNs[it]) / 1e6 }.sorted()
            return ThroughputStats(
                frames = n,
                firstFrameMs = firstMs,
                elapsedMs = elapsedMs,
                avgFps = rate(0),
                steadyFps = rate(warmup),
                min1sFps = min1s,
                intervalP50Ms = percentile(intervals, 0.50),
                intervalP95Ms = percentile(intervals, 0.95),
                intervalMaxMs = intervals.lastOrNull(),
            )
        }

        /** Nearest-rank percentile of an ascending list. */
        fun percentile(sorted: List<Double>, p: Double): Double? {
            if (sorted.isEmpty()) return null
            val rank = ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}

enum class PassMode(val json: String) { UNPACED("unpaced"), PACED("paced") }

data class PassResult(
    val codec: String,
    val hardware: Boolean,
    val mode: PassMode,
    /** Paced passes: release rate (nominal or 2x nominal). */
    val targetFps: Double?,
    val purpose: String,
    val output: String,
    val createMs: Double?,
    val framesIn: Int,
    val framesOut: Int,
    val rendered: Int,
    /** Paced: frames released with render=false because they arrived more than one frame late. */
    val dropped: Int,
    val maxLateMs: Double?,
    val loops: Int,
    val stopReason: String,
    val stats: ThroughputStats?,
    val outputFormat: Map<String, String> = emptyMap(),
    val error: String? = null,
) {
    val dropRatio: Double get() = if (framesOut == 0) 0.0 else dropped.toDouble() / framesOut
}

data class DownloadInfo(val bytes: Long, val ms: Double, val cached: Boolean) {
    val mbps: Double? get() = if (cached || ms <= 0) null else bytes * 8 / 1e6 / (ms / 1e3)
}

data class TrackInfo(val mime: String, val width: Int?, val height: Int?, val frameRate: Double?, val fields: Map<String, String>)

data class ItemResult(
    val item: DecodeItem,
    val url: String,
    val status: String,
    val reason: String? = null,
    val download: DownloadInfo? = null,
    val track: TrackInfo? = null,
    val candidates: List<CodecCandidate> = emptyList(),
    val passes: List<PassResult> = emptyList(),
) {
    val primary: PassResult? get() = passes.firstOrNull { it.purpose == PURPOSE_UNPACED }
    val pacedNominal: PassResult? get() = passes.firstOrNull { it.purpose == PURPOSE_PACED_NOMINAL }
    val paced2x: PassResult? get() = passes.firstOrNull { it.purpose == PURPOSE_PACED_2X }

    companion object {
        const val PURPOSE_UNPACED = "unpaced"
        const val PURPOSE_PACED_NOMINAL = "paced-nominal"
        const val PURPOSE_PACED_2X = "paced-2x"
        const val PURPOSE_COMPARE = "compare-unpaced"
    }
}

/** PASS / MARGINAL / FAIL for keeping up with [targetFps]. Pure. */
object DecodeVerdict {
    /** Headroom the unpaced rate must have over the target for PASS (25 %). */
    const val HEADROOM = 1.25

    fun judge(targetFps: Double, unpaced: PassResult?, paced: PassResult?): Pair<String, String> {
        val fps = unpaced?.stats?.steadyFps
        if (unpaced == null || fps == null) return "FAIL" to "no unpaced result (${unpaced?.error ?: "not run"})"
        val drops = paced?.let { "%.1f%%".format(java.util.Locale.ROOT, it.dropRatio * 100) } ?: "n/a"
        val reason = "unpaced %.1f fps vs target %.2f; paced drops %s".format(java.util.Locale.ROOT, fps, targetFps, drops)
        val dropRatio = paced?.dropRatio ?: 0.0
        val pacedError = paced?.error != null
        return when {
            unpaced.error != null || pacedError -> "FAIL" to "$reason; error"
            fps >= targetFps * HEADROOM && dropRatio <= 0.01 -> "PASS" to reason
            fps >= targetFps && dropRatio <= 0.05 -> "MARGINAL" to reason
            else -> "FAIL" to reason
        }
    }

    fun nominal(result: ItemResult) = judge(result.item.nominalFps, result.primary, result.pacedNominal)

    fun doubleRate(result: ItemResult): Pair<String, String>? =
        if (!result.item.doubleRate) null else judge(result.item.nominalFps * 2, result.primary, result.paced2x)
}

/**
 * Detail file `xr-diag/probe-g-<runId>.detail.json`, schema `nuvioxr.probe.g` v1, plus the `nuvioxr.probe` v1 summary
 * ([probeReport]) written through XrDiag.writeProbeReport as `probe-g-<runId>.json`. Pure: unit-tested.
 */
object DecodeProbeJson {
    const val SCHEMA = "nuvioxr.probe.g"
    const val VERSION = 1

    fun report(
        runId: String,
        status: String,
        startedAt: String,
        finishedAt: String?,
        device: Map<String, String>,
        source: String,
        results: List<ItemResult>,
        errors: List<String>,
        decoders: JsonElement = JsonNull,
    ): JsonObject = buildJsonObject {
        put("schema", SCHEMA)
        put("version", VERSION)
        put("runId", runId)
        // Run state: running (rewritten after every item), done, cancelled or error. Items carry their own "status".
        put("state", status)
        put("startedAt", startedAt)
        put("finishedAt", finishedAt)
        put("device", JsonObject(device.mapValues { JsonPrimitive(it.value) }))
        put("source", source)
        put("summary", buildJsonArray { results.forEach { add(summaryRow(it)) } })
        put("items", buildJsonArray { results.forEach { add(item(it)) } })
        put("decoders", decoders)
        put("errors", JsonArray(errors.map { JsonPrimitive(it) }))
    }

    fun summaryRow(r: ItemResult): JsonObject = buildJsonObject {
        put("id", r.item.id)
        put("status", r.status)
        put("codec", r.primary?.codec)
        put("unpacedFps", r.primary?.stats?.steadyFps?.round1())
        put("unpacedMin1sFps", r.primary?.stats?.min1sFps)
        put("firstFrameMs", r.primary?.stats?.firstFrameMs?.round1())
        put("nominalFps", r.item.nominalFps.round3())
        put("pacedFps", r.pacedNominal?.stats?.avgFps?.round1())
        put("pacedDropped", r.pacedNominal?.dropped)
        val (verdict, reason) = DecodeVerdict.nominal(r)
        put("verdict", if (r.status == "ok") verdict else r.status.uppercase())
        put("verdictReason", if (r.status == "ok") reason else r.reason)
        if (r.item.doubleRate) {
            put("paced2xFps", r.paced2x?.stats?.avgFps?.round1())
            put("paced2xDropped", r.paced2x?.dropped)
            val dr = DecodeVerdict.doubleRate(r)
            put("doubleRateVerdict", if (r.status == "ok") dr?.first else r.status.uppercase())
            put("doubleRateReason", if (r.status == "ok") dr?.second else r.reason)
        }
        val errors = r.passes.mapNotNull { p -> p.error?.let { "${p.purpose} ${p.codec}: $it" } }
        if (errors.isNotEmpty()) put("errors", JsonArray(errors.map { JsonPrimitive(it) }))
    }

    fun item(r: ItemResult): JsonObject = buildJsonObject {
        put("id", r.item.id)
        put("label", r.item.label)
        put("path", r.item.path)
        put("url", r.url)
        put("nominalFps", r.item.nominalFps.round3())
        put("doubleRate", r.item.doubleRate)
        if (r.item.notes.isNotEmpty()) put("notes", r.item.notes)
        put("status", r.status)
        put("reason", r.reason)
        r.download?.let { d ->
            put("download", buildJsonObject {
                put("bytes", d.bytes)
                put("ms", d.ms.round1())
                put("cached", d.cached)
                put("mbps", d.mbps?.round1())
            })
        }
        r.track?.let { t ->
            put("track", buildJsonObject {
                put("mime", t.mime)
                put("width", t.width)
                put("height", t.height)
                put("frameRate", t.frameRate?.round3())
                t.fields.forEach { (k, v) -> put(k, v) }
            })
        }
        put("candidates", buildJsonArray {
            r.candidates.forEach { c ->
                add(buildJsonObject {
                    put("name", c.name)
                    put("hardware", c.hardware)
                    put("alias", c.alias)
                    put("sizeSupported", c.sizeSupported)
                    put("secure", c.secure)
                })
            }
        })
        put("passes", buildJsonArray { r.passes.forEach { add(pass(it)) } })
    }

    fun pass(p: PassResult): JsonObject = buildJsonObject {
        put("purpose", p.purpose)
        put("codec", p.codec)
        put("hardware", p.hardware)
        put("mode", p.mode.json)
        put("targetFps", p.targetFps?.round3())
        put("output", p.output)
        put("createMs", p.createMs?.round1())
        put("framesIn", p.framesIn)
        put("framesOut", p.framesOut)
        put("rendered", p.rendered)
        put("dropped", p.dropped)
        put("maxLateMs", p.maxLateMs?.round1())
        put("loops", p.loops)
        put("stopReason", p.stopReason)
        put("error", p.error)
        p.stats?.let { put("stats", stats(it)) }
        if (p.outputFormat.isNotEmpty()) put("outputFormat", JsonObject(p.outputFormat.mapValues { JsonPrimitive(it.value) }))
    }

    fun stats(s: ThroughputStats): JsonObject = buildJsonObject {
        put("frames", s.frames)
        put("firstFrameMs", s.firstFrameMs?.round1())
        put("elapsedMs", s.elapsedMs.round1())
        put("avgFps", s.avgFps?.round1())
        put("steadyFps", s.steadyFps?.round1())
        put("min1sFps", s.min1sFps)
        put("intervalP50Ms", s.intervalP50Ms?.round2())
        put("intervalP95Ms", s.intervalP95Ms?.round2())
        put("intervalMaxMs", s.intervalMaxMs?.round2())
    }

    /**
     * `nuvioxr.probe` v1 summary of a finished run: one check per item verdict (`<id>`, and `<id> 2x` for double-rate
     * items; PASS → PASS, MARGINAL → PARTIAL, FAIL → FAIL, skipped → SKIPPED, error → ERROR), the summary rows as
     * metric `items`. Status: ERROR if the run itself failed; SKIPPED if nothing was measured (no items or all skipped,
     * e.g. the media server was not up); otherwise [ProbeRecorder.overallStatus], with a cancelled PASS lowered to
     * PARTIAL.
     */
    fun probeReport(
        runId: String,
        title: String,
        state: String,
        generatedAt: String,
        source: String,
        results: List<ItemResult>,
        errors: List<String>,
        detailFile: String,
    ): ProbeReport {
        val recorder = ProbeRecorder("g", title, runId, clockMs = { 0L })
        for (r in results) {
            val (verdict, reason) = DecodeVerdict.nominal(r)
            recorder.check(r.item.id, checkStatus(r, verdict), if (r.status == "ok") reason else r.reason.orEmpty())
            if (r.item.doubleRate) {
                val (dv, dr) = DecodeVerdict.doubleRate(r) ?: continue
                recorder.check("${r.item.id} 2x", checkStatus(r, dv), if (r.status == "ok") dr else r.reason.orEmpty())
            }
        }
        recorder.metric("state", state)
        recorder.metric("source", source)
        recorder.metric("detailFile", detailFile)
        recorder.metric("items", buildJsonObject { results.forEach { put(it.item.id, summaryRow(it)) } })
        errors.forEach(recorder::error)
        val draft = recorder.build(generatedAt, "")
        val counts = draft.checks.groupingBy { it.status }.eachCount()
        val status = when {
            state == "error" -> ProbeStatus.ERROR
            draft.checks.all { it.status == ProbeStatus.SKIPPED } -> ProbeStatus.SKIPPED
            state == "cancelled" && draft.status == ProbeStatus.PASS -> ProbeStatus.PARTIAL
            else -> draft.status
        }
        val summary = "run $state: ${results.size} items; " +
            ProbeStatus.values().filter { (counts[it] ?: 0) > 0 }.joinToString(", ") { "${counts[it]} ${it.name}" }
                .ifEmpty { "no checks" } + "; details in $detailFile"
        return recorder.build(generatedAt, summary, status)
    }

    private fun checkStatus(r: ItemResult, verdict: String): ProbeStatus = when {
        r.status == "skipped" -> ProbeStatus.SKIPPED
        r.status != "ok" -> ProbeStatus.ERROR
        verdict == "PASS" -> ProbeStatus.PASS
        verdict == "MARGINAL" -> ProbeStatus.PARTIAL
        else -> ProbeStatus.FAIL
    }

    /** One line per item for the screen and logcat. */
    fun line(r: ItemResult): String {
        if (r.status != "ok") return "${r.item.id}: ${r.status.uppercase()} ${r.reason.orEmpty()}"
        val p = r.primary
        val sb = StringBuilder("${r.item.id}: ${p?.codec ?: "-"} unpaced ${fmt(p?.stats?.steadyFps)} fps")
        sb.append(", paced ${fmt(r.pacedNominal?.stats?.avgFps)}/${fmt(r.item.nominalFps)} drop ${r.pacedNominal?.dropped ?: "-"}")
        sb.append(" [${DecodeVerdict.nominal(r).first}]")
        if (r.item.doubleRate) {
            sb.append("; 2x ${fmt(r.paced2x?.stats?.avgFps)}/${fmt(r.item.nominalFps * 2)} drop ${r.paced2x?.dropped ?: "-"}")
            sb.append(" [${DecodeVerdict.doubleRate(r)?.first}]")
        }
        r.passes.filter { it.purpose == ItemResult.PURPOSE_COMPARE }.forEach {
            sb.append("; ${it.codec} ${fmt(it.stats?.steadyFps)} fps${if (it.error != null) " ERR" else ""}")
        }
        r.passes.firstOrNull { it.error != null }?.let { sb.append("; error: ${it.error}") }
        return sb.toString()
    }

    private fun fmt(v: Double?) = v?.let { "%.1f".format(java.util.Locale.ROOT, it) } ?: "-"
    private fun Double.round1() = (this * 10).roundToInt() / 10.0
    private fun Double.round2() = (this * 100).roundToInt() / 100.0
    private fun Double.round3() = (this * 1000).roundToInt() / 1000.0
}
