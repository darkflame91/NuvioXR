package com.nuvio.tv.xr.stats

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrPerfMetrics
import com.nuvio.xr.runtime.XrPerfMetrics.Counter
import java.io.File
import java.io.RandomAccessFile

/**
 * HF20: reads the numbers of the device stats overlay with what an ordinary app may read (ARCHITECTURE.md §8
 * "Device stats"). Everything runs on the overlay's own thread. Values that change slowly or need a system call into
 * another process (memory, battery, thermal) are read every [SLOW_EVERY]th sample.
 */
internal class DeviceStatsSampler(private val context: Context, private val session: XrImmersiveSession) {
    val stats = DeviceStats()

    private val activityManager = context.getSystemService(ActivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val memory = ActivityManager.MemoryInfo()
    private val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    private val cores = Runtime.getRuntime().availableProcessors()
    private val uid = Process.myUid()
    private val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)

    private val perf: XrPerfMetrics? = session.openPerfMetrics()
    private val statm = NumberFile("/proc/self/statm")
    private val cpuClocks = (0 until cores)
        .map { NumberFile("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq") }.filter { it.readable }
    private val gpuClock = firstReadable("/sys/class/kgsl/kgsl-3d0/gpuclk", "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq")
    private val gpuTemp = firstReadable("/sys/class/kgsl/kgsl-3d0/temp")
    private val cpuTemps = thermalZones("cpu")

    private val frames = FrameWindow()
    private val batteryTrend = BatteryTrend()
    private var count = 0L
    private var lastWallMs = 0L
    private var lastCpuMs = 0L
    private var lastRxBytes = -1L
    private var lastDropped = -1f

    init {
        XrLog.i(COMPONENT, "sources", "perfMetrics" to (perf != null), "cpuClocks" to cpuClocks.size,
            "gpuClock" to (gpuClock != null), "gpuTemp" to (gpuTemp != null), "cpuTemps" to cpuTemps.size,
            "statm" to statm.readable, "uidTraffic" to (TrafficStats.getUidRxBytes(uid) >= 0),
            "headroom" to (Build.VERSION.SDK_INT >= 30))
    }

    /** Received bytes of this app since the previous [sample]; -1 when unknown. */
    var receivedBytes = -1L
        private set

    /** Starts the intervals over (first sample, or after a pause), so the next values cover one interval only. */
    fun restart() {
        perf?.setEnabled(true)
        lastWallMs = SystemClock.elapsedRealtime()
        lastCpuMs = Process.getElapsedCpuTime()
        lastRxBytes = TrafficStats.getUidRxBytes(uid)
        lastDropped = -1f
        frames.reset()
        session.drainFrameSamplesRaw()  // drop what piled up before
    }

    fun sample() {
        val s = stats
        val now = SystemClock.elapsedRealtime()
        val wall = now - lastWallMs
        val cpu = Process.getElapsedCpuTime()
        s.appCpuPct = StatMath.cpuPercent(cpu - lastCpuMs, wall, cores)
        val rx = TrafficStats.getUidRxBytes(uid)
        s.netBps = StatMath.bitsPerSecond(lastRxBytes, rx, wall)
        receivedBytes = if (lastRxBytes < 0 || rx < lastRxBytes) -1L else rx - lastRxBytes
        lastWallMs = now
        lastCpuMs = cpu
        lastRxBytes = rx

        perf?.query()
        s.cpuAvgPct = value(Counter.DEVICE_CPU_AVERAGE)  // the runtime reports 0..100
        s.cpuWorstPct = value(Counter.DEVICE_CPU_WORST)
        s.gpuPct = value(Counter.DEVICE_GPU)
        s.appGpuMs = value(Counter.APP_GPU_MS)
        s.compositorGpuMs = value(Counter.COMPOSITOR_GPU_MS)
        val dropped = value(Counter.COMPOSITOR_DROPPED_FRAMES)
        s.compositorDropped = when {
            dropped.isNaN() -> -1
            lastDropped < 0f || dropped < lastDropped -> 0
            else -> (dropped - lastDropped).toInt()
        }
        lastDropped = if (dropped.isNaN()) -1f else dropped

        frames.add(session.drainFrameSamplesRaw())
        s.fps = frames.fps
        s.refreshHz = frames.refreshHz
        s.missedFrames = frames.missed

        var khz = -1L
        for (i in cpuClocks.indices) khz = maxOf(khz, cpuClocks[i].read())
        s.cpuMhz = if (khz > 0) khz / 1000f else Float.NaN
        val gpuHz = gpuClock?.read() ?: -1L
        s.gpuMhz = if (gpuHz > 0) gpuHz / 1e6f else Float.NaN

        if (count++ % SLOW_EVERY == 0L) slow(s)
    }

    private fun slow(s: DeviceStats) {
        s.appRssBytes = statm.residentBytes(pageSize)
        activityManager?.getMemoryInfo(memory)
        if (memory.totalMem > 0) {
            s.ramTotalBytes = memory.totalMem
            s.ramAvailBytes = memory.availMem
            s.ramLow = memory.lowMemory
        }
        // The sticky battery broadcast: a read, not a registration.
        val intent = runCatching { context.registerReceiver(null, batteryFilter) }.getOrNull()
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        s.batteryTempC = if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
        s.batteryPct = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        s.charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val charge = intent?.getIntExtra(EXTRA_CHARGE_COUNTER, -1) ?: -1
        s.batteryDrainPctPerHour = batteryTrend.add(SystemClock.elapsedRealtime(), charge.toLong(), s.batteryPct, s.charging)
        if (Build.VERSION.SDK_INT >= 29) s.thermalStatus = power?.currentThermalStatus ?: -1
        if (Build.VERSION.SDK_INT >= 30) {
            val headroom = power?.getThermalHeadroom(0) ?: Float.NaN
            s.thermalHeadroom = if (headroom > 0f) headroom else Float.NaN
        }
        s.gpuTempC = gpuTemp?.read()?.takeIf { it > 0 }?.let(::celsius) ?: Float.NaN
        var hottest = -1L
        for (i in cpuTemps.indices) hottest = maxOf(hottest, cpuTemps[i].read())
        s.cpuTempC = if (hottest > 0) celsius(hottest) else Float.NaN
    }

    private fun value(counter: Counter): Float = perf?.get(counter) ?: Float.NaN

    /** The runtime stops collecting while nobody sees the numbers. */
    fun pause() {
        perf?.setEnabled(false)
    }

    fun close() {
        perf?.close()
        (cpuClocks + cpuTemps + listOfNotNull(statm, gpuClock, gpuTemp)).forEach { it.close() }
    }

    /** Kernel files report whole or milli degrees. */
    private fun celsius(raw: Long): Float = if (raw > 1000) raw / 1000f else raw.toFloat()

    private fun firstReadable(vararg paths: String): NumberFile? =
        paths.map(::NumberFile).firstOrNull { it.readable }

    private fun thermalZones(typePrefix: String): List<NumberFile> =
        runCatching {
            File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }.orEmpty()
                .filter { zone -> runCatching { File(zone, "type").readText().startsWith(typePrefix) }.getOrDefault(false) }
                .map { NumberFile("${it.path}/temp") }.filter { it.readable }
        }.getOrDefault(emptyList())

    /** A small kernel file kept open and re-read in place; [readable] false when this app may not read it. */
    private class NumberFile(path: String) {
        private val file = runCatching { RandomAccessFile(path, "r") }.getOrNull()
        private val buf = ByteArray(96)
        val readable: Boolean = fill() > 0

        private fun fill(): Int {
            val f = file ?: return -1
            return try {
                f.seek(0)
                f.read(buf)
            } catch (_: java.io.IOException) {
                -1
            }
        }

        fun read(): Long = StatMath.parseLong(buf, 0, fill())

        fun residentBytes(pageSize: Long): Long = StatMath.residentBytes(buf, fill(), pageSize)

        fun close() {
            runCatching { file?.close() }
        }
    }

    private companion object {
        const val COMPONENT = "stats"
        const val SLOW_EVERY = 5L
        /** `BatteryManager.EXTRA_CHARGE_COUNTER` (hidden), µAh. */
        const val EXTRA_CHARGE_COUNTER = "charge_counter"
    }
}
