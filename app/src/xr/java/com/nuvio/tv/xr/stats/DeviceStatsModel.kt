package com.nuvio.tv.xr.stats

import com.nuvio.xr.runtime.depth.DepthLiveStats
import com.nuvio.xr.runtime.depth.DepthRuntime
import java.util.Locale
import kotlin.math.roundToInt

/**
 * HF20: what the theater's device stats overlay shows, without Android (ARCHITECTURE.md §8 "Device stats").
 * Pure; JVM-tested. A value that could not be read is NaN (or null / [DeviceStats.UNKNOWN]) and is shown as "n/a",
 * never as a guess.
 */
class DeviceStats {
    // Whole device, from the OpenXR runtime (XR_META_performance_metrics), percent.
    var cpuAvgPct = Float.NaN
    var cpuWorstPct = Float.NaN
    var gpuPct = Float.NaN
    // This app.
    var appCpuPct = Float.NaN        // of all cores together, comparable with cpuAvgPct
    var appGpuMs = Float.NaN         // per frame
    var compositorGpuMs = Float.NaN  // per frame
    var cpuMhz = Float.NaN           // fastest core now
    var gpuMhz = Float.NaN

    var appRssBytes = UNKNOWN
    var ramTotalBytes = UNKNOWN
    var ramAvailBytes = UNKNOWN
    var ramLow = false

    var netBps = Float.NaN           // received by this app in the last second
    var linkBps = Float.NaN          // throughput while a transfer ran
    var neededBps = Float.NaN        // what the media needs
    var neededSource = NeededSource.NONE

    var batteryTempC = Float.NaN
    var cpuTempC = Float.NaN
    var gpuTempC = Float.NaN
    /** `PowerManager.THERMAL_STATUS_*`, -1 = unknown. */
    var thermalStatus = -1
    /** 1.0 = severe throttling is expected ([android.os.PowerManager.getThermalHeadroom]). */
    var thermalHeadroom = Float.NaN
    var batteryPct = -1
    var charging = false
    /** Percent of a full battery per hour; positive = draining. */
    var batteryDrainPctPerHour = Float.NaN

    var fps = Float.NaN
    var refreshHz = Float.NaN
    var missedFrames = -1            // display slots without a new frame from this app, last second
    var compositorDropped = -1       // last second

    var playing = false
    var bufferedMs = UNKNOWN
    var decodedFps = Float.NaN
    var neededFps = Float.NaN
    var droppedTotal = -1
    var droppedRecent = 0            // last DROP_WINDOW_S seconds
    var lostTotal = -1               // HF22: pictures that never reached the display
    var lostRecent = 0               // last DROP_WINDOW_S seconds
    var unevenPct = Float.NaN        // HF22: pictures shown too short or too long, last DROP_WINDOW_S seconds
    var stalls = -1
    var rewriteMs = Float.NaN
    var video = ""                   // e.g. "HEVC 3840x2160 10-bit"

    /** BL52: the depth worker; null while 2D to 3D is off. */
    var depth: DepthLiveStats.Snapshot? = null

    /** [ActiveEffects]: the processing that is on for this picture and sound; empty = none. */
    var effects: List<StatText> = emptyList()

    /** Where [neededBps] comes from: file size over duration, the tracks' declared rates, or [NeededRate]. */
    enum class NeededSource { NONE, FILE, DECLARED, MEASURED }

    companion object {
        const val UNKNOWN = -1L
        const val DROP_WINDOW_S = 10
    }
}

/** How strongly a value is marked: [WARN] = close to a limit, [HOT] = likely the bottleneck. */
enum class StatLevel { LABEL, NORMAL, WARN, HOT }

data class StatText(val text: String, val level: StatLevel = StatLevel.NORMAL)

/** Limits above (or below) which a value is marked. */
object StatLevels {
    fun atLeast(value: Float, warn: Float, hot: Float): StatLevel = when {
        value.isNaN() -> StatLevel.NORMAL
        value >= hot -> StatLevel.HOT
        value >= warn -> StatLevel.WARN
        else -> StatLevel.NORMAL
    }

    fun below(value: Float, warn: Float, hot: Float): StatLevel = when {
        value.isNaN() -> StatLevel.NORMAL
        value < hot -> StatLevel.HOT
        value < warn -> StatLevel.WARN
        else -> StatLevel.NORMAL
    }

    fun gpu(pct: Float) = atLeast(pct, 80f, 90f)
    fun cpuAverage(pct: Float) = atLeast(pct, 75f, 90f)
    /** One full core is enough to stall a single-threaded stage, so it is marked even when the average is low. */
    fun cpuWorst(pct: Float) = atLeast(pct, 90f, 97f)
    fun ram(usedPct: Float, low: Boolean) = if (low) StatLevel.HOT else atLeast(usedPct, 85f, 93f)

    fun buffer(ms: Long): StatLevel = if (ms < 0) StatLevel.NORMAL else below(ms / 1000f, 5f, 2f)

    /** The download only matters while the buffer is short: a full buffer downloads nothing at all. */
    fun network(pctOfNeed: Float, bufferedMs: Long): StatLevel =
        if (bufferedMs !in 0 until 15_000) StatLevel.NORMAL else below(pctOfNeed, 120f, 100f)

    fun link(linkBps: Float, neededBps: Float): StatLevel = below(linkBps / neededBps, 1.5f, 1f)

    fun thermal(status: Int, headroom: Float): StatLevel = when {
        status >= 2 || headroom >= 1f -> StatLevel.HOT
        status == 1 || headroom >= 0.9f -> StatLevel.WARN
        else -> StatLevel.NORMAL
    }

    fun batteryTemp(c: Float) = atLeast(c, 42f, 46f)
    fun chipTemp(c: Float) = atLeast(c, 80f, 90f)
    fun fps(fps: Float, hz: Float): StatLevel = below(fps / hz, 0.98f, 0.9f)
    fun uneven(pct: Float): StatLevel = atLeast(pct, 5f, 15f)
    /** A second holds one picture more or less than the average, so 23 of 24 is normal. */
    fun decode(fps: Float, needed: Float): StatLevel = if (needed <= 0f) StatLevel.NORMAL else below(fps / needed, 0.93f, 0.85f)
}

/** Small conversions and parsers. */
object StatMath {
    fun usedPercent(total: Long, avail: Long): Float =
        if (total <= 0 || avail < 0) Float.NaN else ((total - avail) * 100f / total).coerceIn(0f, 100f)

    /** CPU time over wall time, as percent of all cores together. */
    fun cpuPercent(cpuMs: Long, wallMs: Long, cores: Int): Float =
        if (cpuMs < 0 || wallMs <= 0 || cores <= 0) Float.NaN else (cpuMs * 100f / (wallMs * cores)).coerceAtMost(100f)

    /** Counter difference per second; NaN when a counter is unsupported (-1) or was reset. */
    fun bitsPerSecond(before: Long, after: Long, wallMs: Long): Float =
        if (before < 0 || after < before || wallMs <= 0) Float.NaN else (after - before) * 8000f / wallMs

    fun percentOf(value: Float, of: Float): Float = if (of > 0f) value * 100f / of else Float.NaN

    /** Average bit rate of a file; NaN when either is unknown. */
    fun fileBitrate(sizeBytes: Long?, durationMs: Long): Float =
        if (sizeBytes == null || sizeBytes <= 0 || durationMs <= 0) Float.NaN else (sizeBytes * 8000.0 / durationMs).toFloat()

    /** Resident bytes from `/proc/self/statm` ("size resident shared ..." in pages); [DeviceStats.UNKNOWN] if malformed. */
    fun residentBytes(buf: ByteArray, len: Int, pageSize: Long): Long {
        var i = 0
        while (i < len && buf[i] != SPACE) i++
        val pages = parseLong(buf, i + 1, len)
        return if (pages < 0) DeviceStats.UNKNOWN else pages * pageSize
    }

    /** First non-negative decimal number at [from] (no allocation); -1 when there is none. */
    fun parseLong(buf: ByteArray, from: Int, len: Int): Long {
        var i = from
        var v = -1L
        while (i < len) {
            val d = buf[i] - ZERO
            if (d !in 0..9) break
            v = (if (v < 0) 0 else v) * 10 + d
            i++
        }
        return v
    }

    private const val SPACE = ' '.code.toByte()
    private const val ZERO = '0'.code
}

/** Frame pacing of the last interval from the render loop's raw samples (`FrameStatsAggregator` layout). */
class FrameWindow {
    var fps = Float.NaN
        private set
    var refreshHz = Float.NaN
        private set
    /** Display slots that got no new frame. */
    var missed = -1
        private set
    private var lastDisplayNs = 0L

    fun reset() {
        lastDisplayNs = 0L
        clear()
    }

    private fun clear() {
        fps = Float.NaN
        refreshHz = Float.NaN
        missed = -1
    }

    fun add(samples: LongArray?) {
        val n = (samples?.size ?: 0) / STRIDE
        if (samples == null || n == 0) return clear()
        var gaps = 0L
        var slots = 0L
        var period = 0L
        for (i in 0 until n) {
            val display = samples[i * STRIDE]
            period = samples[i * STRIDE + 1]
            val delta = display - lastDisplayNs
            // A pause (headset off, menu) is not a missed frame.
            if (lastDisplayNs > 0 && period > 0 && delta in 1..PAUSE_NS) {
                val periods = ((delta + period / 2) / period).coerceAtLeast(1)
                slots += periods
                gaps += periods - 1
            }
            lastDisplayNs = display
        }
        if (period <= 0 || slots == 0L) return clear()
        refreshHz = 1e9f / period
        fps = refreshHz * (slots - gaps) / slots
        missed = gaps.toInt()
    }

    private companion object {
        const val STRIDE = 6
        const val PAUSE_NS = 1_000_000_000L
    }
}

/**
 * Bit rate the media needs, measured: bytes received per second of media that they added to the buffer. Fallback for
 * media without a size or declared rates (disc images). Old seconds fade out; a seek starts over.
 */
class NeededRate {
    private var bytes = 0.0
    private var mediaMs = 0.0
    private var lastEndMs = -1L

    fun reset() {
        bytes = 0.0
        mediaMs = 0.0
        lastEndMs = -1L
    }

    /** [bufferEndMs]: position + buffered; returns bits per second or NaN while too little arrived. */
    fun add(receivedBytes: Long, bufferEndMs: Long): Float {
        val added = bufferEndMs - lastEndMs
        if (lastEndMs < 0 || bufferEndMs < 0 || added < -500 || added > 60_000) {
            reset()
            lastEndMs = bufferEndMs
            return Float.NaN
        }
        lastEndMs = bufferEndMs
        bytes = bytes * KEEP + receivedBytes.coerceAtLeast(0)
        mediaMs = mediaMs * KEEP + added
        return if (mediaMs < 5_000 || bytes < 100_000) Float.NaN else (bytes * 8000 / mediaMs).toFloat()
    }

    private companion object {
        const val KEEP = 0.97
    }
}

/**
 * Percent of a full battery per hour (positive = draining), from the charge counter over the last minutes; the
 * `BatteryManager` current and charge properties gave no value on Quest 2. NaN for
 * the first [MIN_MS] and after the charger was plugged or unplugged.
 */
class BatteryTrend {
    private var startMs = -1L
    private var startUah = 0L
    private var wasCharging = false
    private var last = Float.NaN

    fun add(nowMs: Long, chargeUah: Long, levelPct: Int, charging: Boolean): Float {
        if (chargeUah <= 0 || levelPct !in 1..100) return Float.NaN
        if (startMs < 0 || charging != wasCharging) {
            begin(nowMs, chargeUah)
            wasCharging = charging
            last = Float.NaN
            return last
        }
        val elapsed = nowMs - startMs
        if (elapsed < MIN_MS) return last
        val fullUah = chargeUah * 100f / levelPct
        last = (startUah - chargeUah) * 100f / fullUah * 3_600_000f / elapsed
        if (elapsed > MAX_MS) begin(nowMs, chargeUah)
        return last
    }

    private fun begin(nowMs: Long, chargeUah: Long) {
        startMs = nowMs
        startUah = chargeUah
    }

    private companion object {
        const val MIN_MS = 60_000L
        const val MAX_MS = 300_000L
    }
}

/** Dropped frames within the last [DeviceStats.DROP_WINDOW_S] samples of a running total. */
class RecentDrops {
    private val totals = IntArray(DeviceStats.DROP_WINDOW_S + 1)
    private var filled = 0

    fun reset() {
        filled = 0
    }

    fun add(total: Int): Int {
        if (total < 0) return 0
        if (filled > 0 && total < totals[0]) filled = 0  // a new player
        val keep = minOf(filled, totals.size - 1)
        System.arraycopy(totals, 0, totals, 1, keep)
        totals[0] = total
        filled = keep + 1
        return total - totals[filled - 1]
    }
}

object StatFormat {
    private const val NA = "n/a"
    /** What a line holds without being squeezed, in characters of the monospace font. */
    const val LINE_CHARS = 62

    /** The overlay's lines. English diagnostics like the log, so not in the string resources. */
    fun lines(s: DeviceStats): List<List<StatText>> =
        deviceLines(s) + listOfNotNull(s.depth?.let(::depth)) + effects(s.effects)

    /** "FX" and as many lines under it as the entries need; an entry is never cut in two. None without entries. */
    private fun effects(entries: List<StatText>): List<List<StatText>> {
        val lines = ArrayList<ArrayList<StatText>>()
        var used = 0
        for (e in entries) {
            if (lines.isEmpty() || used + 2 + e.text.length > LINE_CHARS) {
                val head = label(if (lines.isEmpty()) "FX   " else "     ")
                lines += arrayListOf(head, e)
                used = head.text.length + e.text.length
            } else {
                lines.last() += e.copy(text = "  ${e.text}")
                used += 2 + e.text.length
            }
        }
        return lines
    }

    private fun deviceLines(s: DeviceStats): List<List<StatText>> = listOf(
        listOf(
            label("CPU  "), pct("device ", s.cpuAvgPct, StatLevels.cpuAverage(s.cpuAvgPct)),
            pct("  busiest core ", s.cpuWorstPct, StatLevels.cpuWorst(s.cpuWorstPct)), pct("  app ", s.appCpuPct),
        ) + clock(s.cpuMhz),
        listOf(
            label("GPU  "), pct("device ", s.gpuPct, StatLevels.gpu(s.gpuPct)),
            StatText("  app ${ms(s.appGpuMs)}  compositor ${ms(s.compositorGpuMs)}"),
        ) + clock(s.gpuMhz),
        StatMath.usedPercent(s.ramTotalBytes, s.ramAvailBytes).let { used ->
            listOf(
                label("RAM  "),
                StatText("device ${gb(if (s.ramAvailBytes < 0) -1 else s.ramTotalBytes - s.ramAvailBytes)} of ${gb(s.ramTotalBytes)} GB (${percent(used)})",
                    StatLevels.ram(used, s.ramLow)),
                StatText("  app ${gb(s.appRssBytes)} GB"),
            ) + battery(s)
        },
        network(s),
        temperature(s),
        listOf(
            label("VIEW "),
            StatText("${num(s.fps)} of ${num(s.refreshHz)} fps", StatLevels.fps(s.fps, s.refreshHz)),
            StatText("  missed ${count(s.missedFrames)}", if (s.missedFrames > 0) StatLevel.WARN else StatLevel.NORMAL),
            StatText("  compositor dropped ${count(s.compositorDropped)}",
                if (s.compositorDropped > 0) StatLevel.WARN else StatLevel.NORMAL),
        ),
        listOf(
            label("PLAY "),
            StatText("buffer ${if (s.bufferedMs < 0) NA else "${fixed(s.bufferedMs / 1000f)} s"}", StatLevels.buffer(s.bufferedMs)),
            StatText("  decode ${num(s.decodedFps)}${if (s.neededFps > 0f) "/${num(s.neededFps)}" else ""} fps",
                if (s.playing) StatLevels.decode(s.decodedFps, s.neededFps) else StatLevel.NORMAL),
            StatText("  dropped ${count(s.droppedTotal)}", if (s.droppedRecent > 0) StatLevel.HOT else StatLevel.NORMAL),
            StatText("  stalls ${count(s.stalls)}", if (s.stalls > 0) StatLevel.WARN else StatLevel.NORMAL),
        ),
        listOf(
            label("VID  "), StatText(s.video.ifEmpty { NA }),
            StatText("  lost ${count(s.lostTotal)}", if (s.lostRecent > 0) StatLevel.HOT else StatLevel.NORMAL),
            StatText("  uneven ${percent(s.unevenPct)}", StatLevels.uneven(s.unevenPct)),
            StatText(if (s.rewriteMs.isNaN() || s.rewriteMs < 0.05f) "" else "  3D rewrite ${ms(s.rewriteMs)}"),
        ),
    )

    /** BL52: 2D to 3D. "model" = the inference, "total" = from the picture's arrival to its depth map. */
    private fun depth(d: DepthLiveStats.Snapshot): List<StatText> {
        fun whole(v: Float) = if (v.isNaN()) NA else "${v.roundToInt()} ms"
        val (note, level) = when (d.state) {
            DepthLiveStats.State.RUNNING -> "" to StatLevel.NORMAL
            DepthLiveStats.State.LOADING -> "  loading" to StatLevel.NORMAL
            DepthLiveStats.State.WAITING -> "  paused" to StatLevel.NORMAL
            DepthLiveStats.State.SLOWED -> "  slowed down" to StatLevel.WARN
            DepthLiveStats.State.RESTING -> "  resting, fixed depth" to StatLevel.HOT
            DepthLiveStats.State.FAILED -> "  failed, fixed depth" to StatLevel.HOT
        }
        return listOf(
            label("2D3D "), StatText("${d.model} on ${d.runtime}"),
            StatText(if (d.gpuFailed) "  GPU failed" else "", StatLevel.WARN),
            StatText("  ${if (d.mapsPerSecond.isNaN()) NA else fixed(d.mapsPerSecond)} maps/s"),
            StatText("  model ${whole(d.inferMs)}  total ${whole(d.totalMs)}"), StatText(note, level),
        )
    }

    private fun network(s: DeviceStats): List<StatText> {
        val pct = StatMath.percentOf(s.netBps, s.neededBps)
        val need = if (s.neededBps.isNaN()) "  video needs $NA"
        else "  ${percent(pct)} of video's ${num(s.neededBps / 1e6f)}"
        return listOf(
            label("NET  "), StatText("${mbit(s.netBps)} Mbit/s"),
            StatText(need, StatLevels.network(pct, s.bufferedMs)),
            StatText("  link ${mbit(s.linkBps)}", StatLevels.link(s.linkBps, s.neededBps)),
        )
    }

    private fun temperature(s: DeviceStats): List<StatText> = buildList {
        add(label("TEMP "))
        add(StatText("battery ${celsius(s.batteryTempC)}", StatLevels.batteryTemp(s.batteryTempC)))
        if (!s.cpuTempC.isNaN()) add(StatText("  cpu ${celsius(s.cpuTempC)}", StatLevels.chipTemp(s.cpuTempC)))
        if (!s.gpuTempC.isNaN()) add(StatText("  gpu ${celsius(s.gpuTempC)}", StatLevels.chipTemp(s.gpuTempC)))
        val headroom = if (s.thermalHeadroom.isNaN()) "" else ", heat ${percent(s.thermalHeadroom * 100f)}"
        add(StatText("  throttle ${thermalName(s.thermalStatus)}$headroom",
            StatLevels.thermal(s.thermalStatus, s.thermalHeadroom)))
    }

    private fun battery(s: DeviceStats): List<StatText> {
        val drain = when {
            s.batteryDrainPctPerHour.isNaN() -> if (s.charging) " charging" else ""
            else -> String.format(Locale.ROOT, " %+.0f%%/h", -s.batteryDrainPctPerHour)
        }
        return listOf(label("  BATT "), StatText("${if (s.batteryPct < 0) NA else "${s.batteryPct}%"}$drain"))
    }

    fun thermalName(status: Int): String = when (status) {
        0 -> "none"
        1 -> "light"
        2 -> "moderate"
        3 -> "severe"
        4 -> "critical"
        5, 6 -> "emergency"
        else -> NA
    }

    /** E.g. `video/hevc` → `HEVC`. */
    fun codecName(mimeType: String?): String = when (mimeType) {
        null -> ""
        "video/avc" -> "AVC"
        "video/hevc" -> "HEVC"
        "video/dolby-vision" -> "Dolby Vision"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9" -> "VP9"
        else -> mimeType.substringAfter('/').uppercase(Locale.ROOT)
    }

    private fun label(text: String) = StatText(text, StatLevel.LABEL)
    private fun pct(prefix: String, value: Float, level: StatLevel = StatLevel.NORMAL) = StatText(prefix + percent(value), level)
    private fun clock(mhz: Float) = if (mhz.isNaN()) emptyList() else listOf(StatText("  ${mhz.roundToInt()} MHz"))
    private fun percent(v: Float) = if (v.isNaN()) NA else "${v.roundToInt()}%"
    private fun num(v: Float) = if (v.isNaN() || v < 0f) NA else v.roundToInt().toString()
    private fun fixed(v: Float) = String.format(Locale.ROOT, "%.1f", v)
    private fun mbit(bps: Float) = if (bps.isNaN()) NA else fixed(bps / 1e6f)
    private fun ms(v: Float) = if (v.isNaN()) NA else "${fixed(v)} ms"
    private fun gb(bytes: Long) = if (bytes < 0) NA else fixed(bytes / 1e9f)
    private fun celsius(c: Float) = if (c.isNaN()) NA else "${c.roundToInt()}°C"
    private fun count(n: Int) = if (n < 0) NA else n.toString()
}

/** The compact log line: averages and extremes since the last one, so short peaks are not lost between lines. */
class StatsLog {
    private val cpu = Agg()
    private val worst = Agg()
    private val gpu = Agg()
    private val app = Agg()
    private val net = Agg()
    private val fps = Agg()
    private val decoded = Agg()
    private var minBufferMs = Long.MAX_VALUE
    private var missed = 0
    private var compositorDropped = 0
    var samples = 0
        private set

    fun add(s: DeviceStats) {
        samples++
        cpu.add(s.cpuAvgPct)
        worst.add(s.cpuWorstPct)
        gpu.add(s.gpuPct)
        app.add(s.appCpuPct)
        net.add(if (s.netBps.isNaN()) Float.NaN else s.netBps / 1e6f)
        fps.add(s.fps)
        decoded.add(s.decodedFps.takeIf { it >= 0f } ?: Float.NaN)
        if (s.bufferedMs >= 0) minBufferMs = minOf(minBufferMs, s.bufferedMs)
        missed += s.missedFrames.coerceAtLeast(0)
        compositorDropped += s.compositorDropped.coerceAtLeast(0)
    }

    /** Fields of the line (`avg/max` pairs), then starts over. [s] gives the slowly changing values. */
    fun take(s: DeviceStats): Array<Pair<String, Any?>> {
        val fields = arrayOf<Pair<String, Any?>>(
            "cpu" to cpu.avgMax(), "core" to worst.avgMax(), "gpu" to gpu.avgMax(), "appCpu" to app.avgMax(),
            "appGpuMs" to s.appGpuMs, "compGpuMs" to s.compositorGpuMs, "cpuMhz" to s.cpuMhz, "gpuMhz" to s.gpuMhz,
            "ramUsedPct" to StatMath.usedPercent(s.ramTotalBytes, s.ramAvailBytes).let { if (it.isNaN()) null else it.roundToInt() },
            "appMb" to s.appRssBytes / 1_000_000, "netMbit" to net.avgMax(),
            "needMbit" to if (s.neededBps.isNaN()) null else (s.neededBps / 1e6f).roundToInt(),
            "needFrom" to s.neededSource, "linkMbit" to if (s.linkBps.isNaN()) null else (s.linkBps / 1e6f).roundToInt(),
            "battC" to s.batteryTempC, "cpuC" to s.cpuTempC, "gpuC" to s.gpuTempC, "thermal" to s.thermalStatus,
            "headroom" to s.thermalHeadroom, "batt" to s.batteryPct, "drainPctH" to s.batteryDrainPctPerHour,
            "fps" to fps.avgMin(), "hz" to s.refreshHz, "missed" to missed, "compDropped" to compositorDropped,
            "bufMinMs" to if (minBufferMs == Long.MAX_VALUE) null else minBufferMs, "decFps" to decoded.avgMin(),
            "needFps" to s.neededFps, "dropped" to s.droppedTotal, "lost" to s.lostTotal,
            "unevenPct" to s.unevenPct, "stalls" to s.stalls, "rewriteMs" to s.rewriteMs,
            "playing" to s.playing, "video" to s.video,
            "depth" to s.depth?.let { "${it.model.replace(' ', '-')}/${it.state}" }, "depthOn" to s.depth?.runtime, "depthHz" to s.depth?.mapsPerSecond,
            "depthMs" to s.depth?.inferMs, "depthTotalMs" to s.depth?.totalMs,
            "fx" to s.effects.joinToString(", ") { it.text }.ifEmpty { "none" },
        )
        reset()
        return Array(fields.size) { i ->
            val (k, v) = fields[i]
            k to when (v) {
                null -> "n/a"
                is Float -> if (v.isNaN()) "n/a" else String.format(Locale.ROOT, "%.1f", v)
                else -> v
            }
        }
    }

    fun reset() {
        listOf(cpu, worst, gpu, app, net, fps, decoded).forEach { it.reset() }
        minBufferMs = Long.MAX_VALUE
        missed = 0
        compositorDropped = 0
        samples = 0
    }

    private class Agg {
        private var sum = 0f
        private var n = 0
        private var max = -Float.MAX_VALUE
        private var min = Float.MAX_VALUE

        fun add(v: Float) {
            if (v.isNaN()) return
            sum += v
            n++
            max = maxOf(max, v)
            min = minOf(min, v)
        }

        fun reset() {
            sum = 0f
            n = 0
            max = -Float.MAX_VALUE
            min = Float.MAX_VALUE
        }

        fun avgMax() = if (n == 0) null else "${(sum / n).roundToInt()}/${max.roundToInt()}"
        fun avgMin() = if (n == 0) null else "${(sum / n).roundToInt()}/${min.roundToInt()}"
    }
}
