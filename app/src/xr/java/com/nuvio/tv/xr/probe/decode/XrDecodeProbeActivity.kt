package com.nuvio.tv.xr.probe.decode

import android.content.Intent
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.tv.xr.probe.XrProbes
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileNotFoundException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * Probe (g): real hardware decode throughput on the headset (P0.6g, input for gate G4 / P4.2).
 *
 * For each [DecodeProbePlan] item: downloads the file from the local test media server into the cache (so the
 * network is not the bottleneck), picks the decoder (hardware first, `c2.qti.*` before `OMX.qcom.*`), and runs
 * [DecodeRunner] passes: unpaced (max throughput), paced at the nominal fps, paced at 2x nominal for double-rate
 * items (MV-HEVC / MVC rewrite simulation), and unpaced with the other decoders for comparison items. Runs
 * unattended, shows progress, and writes the detail file `xr-diag/probe-g-<runId>.detail.json` after every item
 * (`state` running → done/cancelled/error); at the end it writes the `nuvioxr.probe` summary `probe-g-<runId>.json`
 * (+ `probe-g-latest.json`, `probes-latest.json`) through XrDiag.writeProbeReport.
 *
 * adb (debug builds; exported only in xrDebug): `adb shell am start -n com.nuvio.xr.debug/` +
 * `com.nuvio.tv.xr.probe.decode.XrDecodeProbeActivity --es runId ID [--es baseUrl http://127.0.0.1:8765]
 * [--es url URL --es fps 24] [--es only id1,id2] [--ez keepCache true]`, or `xr-scripts/device.sh probe g`.
 * Extra `probe` (as passed to XrDiagnosticsActivity) is accepted and ignored.
 */
class XrDecodeProbeActivity : ComponentActivity() {

    private val lines = mutableStateListOf<String>()
    private var status by mutableStateOf("starting")
    private var running by mutableStateOf(false)
    private val cancelled = AtomicBoolean(false)
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("Probe g: decoder throughput", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                            Button(onClick = { start(intent) }, enabled = !running) { Text("Run again") }
                            Button(onClick = { cancelled.set(true) }, enabled = running) { Text("Cancel") }
                            if (running) CircularProgressIndicator()
                        }
                        Text(status, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(lines) { Text(it, fontSize = 13.sp, fontFamily = FontFamily.Monospace) }
                        }
                    }
                }
            }
        }
        start(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (running) XrLog.w(COMPONENT, "new launch ignored: a run is in progress") else start(intent)
    }

    override fun onDestroy() {
        cancelled.set(true)
        super.onDestroy()
    }

    private fun ui(block: () -> Unit) = main.post(block)

    private fun start(intent: Intent?) {
        if (running) return
        val runId = intent?.getStringExtra(EXTRA_RUN_ID)?.takeIf { it.isNotBlank() }
            ?: "g-${XrDiag.timestamp("yyyyMMdd-HHmmss")}"
        val baseUrl = intent?.getStringExtra(EXTRA_BASE_URL)
        val url = intent?.getStringExtra(EXTRA_URL)
        val fps = intent?.getStringExtra(EXTRA_FPS)?.toDoubleOrNull()
        val only = intent?.getStringExtra(EXTRA_ONLY)
        val keepCache = intent?.getBooleanExtra(EXTRA_KEEP_CACHE, false) ?: false
        cancelled.set(false)
        running = true
        lines.clear()
        status = "runId $runId: starting"
        XrLog.i(COMPONENT, "start", "runId" to runId, "baseUrl" to baseUrl, "url" to url, "only" to only)
        worker = Thread({ runAll(runId, baseUrl, url, fps, only, keepCache) }, "probe-g").apply { start() }
    }

    private fun runAll(runId: String, baseUrl: String?, url: String?, fps: Double?, only: String?, keepCache: Boolean) {
        val startedAt = XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'")
        val plan = DecodeProbePlan.resolve(baseUrl, url, fps, only)
        val results = mutableListOf<ItemResult>()
        val errors = mutableListOf<String>()
        val device = deviceInfo()
        val source = url ?: (baseUrl ?: DecodeProbePlan.DEFAULT_BASE_URL)
        val decoders = runCatching { decoderTable() }.getOrElse { errors += "decoders: $it"; JsonArray(emptyList()) }
        val dir = XrDiag.directory(this)
        val out = File(dir, "probe-g-${XrDiag.safeName(runId)}.detail.json")
        val cacheDir = File(cacheDir, "probe-g").apply { mkdirs() }
        fun write(state: String) {
            val json = DecodeProbeJson.report(
                runId, state, startedAt, if (state == "running") null else XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'"),
                device, source, results, errors, decoders,
            )
            runCatching { XrDiag.writeAtomically(out, PRETTY.encodeToString(JsonElement.serializer(), json)) }
                .onFailure { XrLog.e(COMPONENT, "write failed", "path" to out.absolutePath, throwable = it) }
        }
        write("running")
        var finalState = "done"
        try {
            for ((index, pair) in plan.withIndex()) {
                if (cancelled.get()) { finalState = "cancelled"; break }
                val (item, itemUrl) = pair
                ui { status = "runId $runId: ${index + 1}/${plan.size} ${item.id} (${item.label})" }
                XrLog.i(COMPONENT, "item", "id" to item.id, "url" to itemUrl)
                val result = runCatching { runItem(item, itemUrl, cacheDir, keepCache) }
                    .getOrElse { ItemResult(item, itemUrl, "error", "${it.javaClass.simpleName}: ${it.message}") }
                results += result
                val line = DecodeProbeJson.line(result)
                XrLog.i(COMPONENT, "result $line")
                ui { lines += line }
                write("running")
            }
        } catch (t: Throwable) {
            errors += "${t.javaClass.simpleName}: ${t.message}"
            finalState = "error"
        } finally {
            if (!keepCache) cacheDir.listFiles()?.forEach { it.delete() }
            write(finalState)
            runCatching {
                val report = DecodeProbeJson.probeReport(
                    runId, XrProbes.info("g")?.title ?: "Decoder throughput", finalState,
                    XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'"), source, results, errors, out.name,
                )
                XrDiag.writeProbeReport(this, report)
            }.onFailure { XrLog.e(COMPONENT, "summary write failed", throwable = it) }
            XrLog.i(COMPONENT, "done", "runId" to runId, "state" to finalState, "path" to out.absolutePath)
            XrDiag.flush()
            ui {
                status = "runId $runId: $finalState. Report: ${out.absolutePath}"
                running = false
            }
        }
    }

    private fun runItem(item: DecodeItem, url: String, cacheDir: File, keepCache: Boolean): ItemResult {
        val (file, download) = try {
            fetch(url, cacheDir)
        } catch (e: FileNotFoundException) {
            return ItemResult(item, url, "skipped", "missing on the server (HTTP 404)")
        } catch (e: java.net.ConnectException) {
            return ItemResult(item, url, "skipped", "server not reachable (device.sh serve + connect)")
        }
        val track = trackInfo(file) ?: return ItemResult(item, url, "error", "no video track", download)
        val candidates = candidates(track)
        val primary = CodecRanking.primary(candidates)
            ?: return ItemResult(item, url, "error", "no decoder for ${track.mime} ${track.width}x${track.height}",
                download, track, candidates)
        val runner = DecodeRunner(cancelled)
        val passes = mutableListOf<PassResult>()
        fun progress(what: String) = ui { status = "${item.id}: $what" }

        progress("unpaced with ${primary.name}")
        passes += runner.run(DecodeRunner.Config(file, primary.name, primary.hardware, PassMode.UNPACED, null,
            ItemResult.PURPOSE_UNPACED, DecodeProbePlan.UNPACED_MAX_FRAMES, DecodeProbePlan.UNPACED_MIN_FRAMES,
            DecodeProbePlan.UNPACED_MAX_MS))
        progress("paced at ${"%.2f".format(item.nominalFps)} fps")
        passes += paced(runner, file, primary, item.nominalFps, ItemResult.PURPOSE_PACED_NOMINAL)
        if (item.doubleRate) {
            progress("paced at 2x = ${"%.2f".format(item.nominalFps * 2)} fps")
            passes += paced(runner, file, primary, item.nominalFps * 2, ItemResult.PURPOSE_PACED_2X)
        }
        if (item.compareCodecs) {
            for (alt in CodecRanking.alternates(candidates, item.compareSoftware)) {
                if (cancelled.get()) break
                progress("compare: unpaced with ${alt.name}")
                passes += runner.run(DecodeRunner.Config(file, alt.name, alt.hardware, PassMode.UNPACED, null,
                    ItemResult.PURPOSE_COMPARE, DecodeProbePlan.COMPARE_MAX_FRAMES, DecodeProbePlan.UNPACED_MIN_FRAMES,
                    DecodeProbePlan.COMPARE_MAX_MS))
            }
        }
        if (!keepCache) file.delete()
        return ItemResult(item, url, "ok", null, download, track, candidates, passes)
    }

    private fun paced(runner: DecodeRunner, file: File, codec: CodecCandidate, fps: Double, purpose: String): PassResult {
        val frames = ceil(fps * DecodeProbePlan.PACED_MS / 1000.0).toInt()
        return runner.run(DecodeRunner.Config(file, codec.name, codec.hardware, PassMode.PACED, fps, purpose,
            frames, frames, DecodeProbePlan.PACED_MS + 3_000))
    }

    /** Downloads [url] into [cacheDir] (reused when the size matches). Throws FileNotFoundException on 404. */
    private fun fetch(url: String, cacheDir: File): Pair<File, DownloadInfo> {
        val target = File(cacheDir, DecodeProbePlan.cacheName(url))
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            val local = File(url.removePrefix("file://"))
            if (!local.exists()) throw FileNotFoundException(url)
            return local to DownloadInfo(local.length(), 0.0, cached = true)
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 15_000
        }
        try {
            val code = conn.responseCode
            if (code == 404) throw FileNotFoundException(url)
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val length = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (length > 0 && target.length() == length) return target to DownloadInfo(length, 0.0, cached = true)
            val t0 = SystemClock.elapsedRealtimeNanos()
            val tmp = File(cacheDir, target.name + ".part")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
            val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
            if (!tmp.renameTo(target)) throw IllegalStateException("cannot rename ${tmp.name}")
            return target to DownloadInfo(target.length(), ms, cached = false)
        } finally {
            conn.disconnect()
        }
    }

    private fun trackInfo(file: File): TrackInfo? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val fields = DecodeRunner.describe(format).filterKeys {
                    it != MediaFormat.KEY_MIME && it != MediaFormat.KEY_WIDTH && it != MediaFormat.KEY_HEIGHT
                }.toMutableMap()
                if (format.containsKey(MediaFormat.KEY_DURATION)) fields["durationUs"] = format.getLong(MediaFormat.KEY_DURATION).toString()
                fields["tracks"] = extractor.trackCount.toString()
                val fps = fields[MediaFormat.KEY_FRAME_RATE]?.toDoubleOrNull()
                return TrackInfo(mime, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT), fps, fields)
            }
            return null
        } finally {
            extractor.release()
        }
    }

    private fun candidates(track: TrackInfo): List<CodecCandidate> {
        val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        return infos.filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(track.mime, ignoreCase = true) } }
            .map { info ->
                val codecCaps = runCatching { info.getCapabilitiesForType(track.mime) }.getOrNull()
                val caps = codecCaps?.videoCapabilities
                val sizeOk = if (caps != null && track.width != null && track.height != null) {
                    caps.isSizeSupported(track.width, track.height)
                } else true
                val secure = info.name.endsWith(".secure", ignoreCase = true) ||
                    codecCaps?.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) == true
                CodecCandidate(info.name, isHardware(info), isAlias(info), sizeOk, secure)
            }
            .let(CodecRanking::rank)
    }

    /** Hardware/software, supported and achievable fps of the AVC/HEVC (and any multiview) decoders. */
    private fun decoderTable(): JsonElement {
        val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder }
        val sizes = listOf(1920 to 1080, 3840 to 1080, 1920 to 2160, 3840 to 2160, 2880 to 2880)
        return buildJsonArray {
            for (info in infos) {
                for (type in info.supportedTypes) {
                    val lower = type.lowercase()
                    val interesting = lower == MediaFormat.MIMETYPE_VIDEO_AVC || lower == MediaFormat.MIMETYPE_VIDEO_HEVC ||
                        "mvc" in lower || "mv-hevc" in lower || "multiview" in lower
                    if (!interesting) continue
                    val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull()
                    val video = caps?.videoCapabilities
                    add(buildJsonObject {
                        put("name", info.name)
                        put("mime", type)
                        put("hardware", isHardware(info))
                        put("alias", isAlias(info))
                        if (Build.VERSION.SDK_INT >= 29) put("canonicalName", info.canonicalName)
                        put("maxInstances", caps?.maxSupportedInstances)
                        put("maxLevel", caps?.profileLevels?.maxOfOrNull { it.level }?.let { "0x%x".format(it) })
                        if (video != null) {
                            put("maxSize", "${video.supportedWidths.upper}x${video.supportedHeights.upper}")
                            put("fps", buildJsonObject {
                                for ((w, h) in sizes) {
                                    if (!video.isSizeSupported(w, h)) { put("${w}x$h", "unsupported"); continue }
                                    val supported = runCatching { video.getSupportedFrameRatesFor(w, h).upper }.getOrNull()
                                    val achievable: Range<Double>? = runCatching { video.getAchievableFrameRatesFor(w, h) }.getOrNull()
                                    put("${w}x$h", "supported<=${supported?.let { "%.0f".format(it) }} achievable=${achievable?.let { "${it.lower.toInt()}-${it.upper.toInt()}" } ?: "n/a"}")
                                }
                            })
                            if (Build.VERSION.SDK_INT >= 29) {
                                put("performancePoints", JsonArray(video.supportedPerformancePoints.orEmpty().map { JsonPrimitive(it.toString()) }))
                            }
                        }
                    })
                }
            }
        }
    }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else !(info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android."))

    private fun isAlias(info: MediaCodecInfo): Boolean = Build.VERSION.SDK_INT >= 29 && info.isAlias

    private fun deviceInfo(): Map<String, String> = buildMap {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("device", Build.DEVICE)
        put("hardware", Build.HARDWARE)
        put("sdk", Build.VERSION.SDK_INT.toString())
        put("release", Build.VERSION.RELEASE)
        if (Build.VERSION.SDK_INT >= 31) {
            put("socManufacturer", Build.SOC_MANUFACTURER)
            put("socModel", Build.SOC_MODEL)
        }
        put("app", packageName)
    }

    companion object {
        const val EXTRA_RUN_ID = "runId"
        const val EXTRA_BASE_URL = "baseUrl"
        const val EXTRA_URL = "url"
        const val EXTRA_FPS = "fps"
        const val EXTRA_ONLY = "only"
        const val EXTRA_KEEP_CACHE = "keepCache"
        private const val COMPONENT = "probe-g"
        private val PRETTY = Json { prettyPrint = true }
    }
}
