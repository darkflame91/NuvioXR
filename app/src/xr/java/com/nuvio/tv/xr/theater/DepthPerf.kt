package com.nuvio.tv.xr.theater

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrPerfLevel
import com.nuvio.xr.runtime.depth.DepthPacer

/** Debug builds, to measure the levels: what [DepthPerfPolicy] asks for while the model runs. */
object DepthPerfOverride {
    /** Null = the normal [XrPerfLevel.SUSTAINED_HIGH]. */
    @Volatile var level: XrPerfLevel? = null
    /** Never raise the level (the behaviour without the hint). */
    @Volatile var off = false

    /** `sustained_low|sustained_high|boost|off|auto`; false for anything else. */
    fun set(value: String): Boolean {
        val name = value.trim().lowercase()
        val parsed = XrPerfLevel.parse(name)
        if (parsed == null && name != "off" && name != "auto") return false
        level = parsed
        off = name == "off"
        return true
    }
}

/**
 * The CPU level to ask the runtime for while 2D to 3D runs its depth model: without a hint the headset lowers the clock
 * under the model's load and one map takes twice as long. Pure (JVM-tested).
 */
class DepthPerfPolicy(private val pauseMs: Long = PAUSE_MS) {
    private var asked: XrPerfLevel? = null
    private var pausedSinceMs: Long? = null

    /**
     * The level to ask for now, or null when nothing changes. Raised while [estimating], until playback has not run
     * for [pauseMs] or the device is at moderate [thermalStatus] or worse; then back to [REST]. Never asks for [REST]
     * before anything was raised, so the runtime's own default stays as long as 2D to 3D was not used.
     */
    fun update(estimating: Boolean, playing: Boolean, thermalStatus: Int, nowMs: Long,
        level: XrPerfLevel = XrPerfLevel.SUSTAINED_HIGH, off: Boolean = false): XrPerfLevel? {
        if (!estimating || playing) pausedSinceMs = null else if (pausedSinceMs == null) pausedSinceMs = nowMs
        val pausedLong = pausedSinceMs?.let { nowMs - it >= pauseMs } == true
        val raise = estimating && !off && !pausedLong && thermalStatus < DepthPacer.THERMAL_MODERATE
        val wanted = if (raise) level else REST
        if (wanted == (asked ?: REST)) return null
        asked = wanted
        return wanted
    }

    companion object {
        /**
         * The closest to "no hint", which the extension cannot say again: without one the Quest 2 runs the immersive
         * app at CPU level 2, the bottom of this level's range (2 to 4, by load).
         */
        val REST = XrPerfLevel.SUSTAINED_LOW
        const val PAUSE_MS = 30_000L
    }
}

/** Runs [DepthPerfPolicy] once a second while the model runs and hands its answers to the session. Main thread. */
class DepthPerf(context: Context, private val session: XrImmersiveSession, private val playing: () -> Boolean) {
    private val power = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val main = Handler(Looper.getMainLooper())
    private val policy = DepthPerfPolicy()
    private var estimating = false
    private val tick = object : Runnable {
        override fun run() {
            apply()
            if (estimating) main.postDelayed(this, TICK_MS)
        }
    }

    /** The depth model starts or stops. */
    fun setEstimating(value: Boolean) {
        if (value == estimating) return
        estimating = value
        main.removeCallbacks(tick)
        tick.run()
    }

    private fun apply() {
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power?.currentThermalStatus ?: 0 else 0
        val isPlaying = playing()
        val level = policy.update(estimating, isPlaying, thermal, SystemClock.elapsedRealtime(),
            DepthPerfOverride.level ?: XrPerfLevel.SUSTAINED_HIGH, DepthPerfOverride.off) ?: return
        XrLog.i(COMPONENT, "[depth3d] cpu level", "level" to level, "estimating" to estimating, "playing" to isPlaying,
            "thermal" to thermal, "supported" to (session.features and XrImmersiveSession.FEATURE_PERFORMANCE_SETTINGS != 0))
        session.setCpuPerformanceLevel(level)
    }

    private companion object {
        const val COMPONENT = "theater"
        const val TICK_MS = 1_000L
    }
}
