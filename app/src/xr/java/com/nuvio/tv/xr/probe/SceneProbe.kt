package com.nuvio.tv.xr.probe

import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.diag.FrameStatsAggregator
import com.nuvio.xr.runtime.diag.ProbeStatus
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * Probe a (PROBE-ONLY): OpenXR loop with a black environment and a checker test quad 2 m ahead; frame timing at the
 * default rate; XR_FB_display_refresh_rate switching 72 → 90 → 120 → 72 (what sticks); XR_FB_passthrough on/off.
 */
class SceneProbe(host: ProbeHost) : BaseImmersiveProbe(host, "a", "OpenXR loop, test quad, timing, refresh rate, passthrough") {

    override suspend fun run(): String {
        val baselineS = host.request.durationS ?: 20
        session.setQuad(XrQuad(QUAD_ID, Pose(Vec3(0f, 0f, -2f)), 1.6f, 0.9f, XrQuad.Content.CHECKER))
        val features = session.features
        recorder.metric("features", mapOf(
            "displayRefreshRate" to (features and 1 != 0),
            "passthrough" to (features and 2 != 0),
            "convertTimespec" to (features and 4 != 0),
            "controllerInput" to (features and 8 != 0),
        ))
        val rates = session.displayRefreshRates()
        recorder.metric("refreshRates", rates?.let { mapOf("current" to it.currentHz, "supported" to it.supportedHz) })

        // Baseline frame timing (warm-up second discarded).
        delay(1_000)
        drainFrames()
        recorder.event("baseline", "${baselineS}s")
        delay(baselineS * 1_000L)
        val baseline = FrameStatsAggregator.summarize(drainFrames())
        recorder.metric("baseline", baseline)
        if (baseline == null) {
            recorder.check("frame loop", ProbeStatus.FAIL, "no frame samples")
        } else {
            recorder.check("frame loop", baseline.frames > baselineS * 50,
                "${baseline.frames} frames in ${"%.1f".format(baseline.durationMs / 1000)} s, " +
                    "%.1f fps at %.1f Hz".format(baseline.measuredFps, baseline.refreshHz))
            recorder.check("missed frames < 1%", baseline.missedPercent < 1.0,
                "%d missed (%.2f%%), max gap %d periods, CPU p95 %.2f ms".format(
                    baseline.missedFrames, baseline.missedPercent, baseline.maxGapPeriods, baseline.cpuMs.p95))
        }

        // Refresh-rate switching.
        val results = ArrayList<Map<String, Any?>>()
        if (rates == null) {
            recorder.check("refresh rate switch", ProbeStatus.FAIL, "XR_FB_display_refresh_rate not available")
        } else {
            for (hz in listOf(72f, 90f, 120f, 72f)) {
                if (rates.supportedHz.none { abs(it - hz) < 0.5f }) {
                    results += mapOf("requestedHz" to hz, "supported" to false)
                    continue
                }
                rateRequests.clear()
                rateChanges.clear()
                val before = session.displayRefreshRates()?.currentHz
                recorder.event("requestRefreshRate", "$hz")
                session.requestDisplayRefreshRate(hz)
                val request = rateRequests.receiveWithin(2_000)
                val change = rateChanges.receiveWithin(3_000)
                delay(500)
                drainFrames()
                delay(5_000)
                val stats = FrameStatsAggregator.summarize(drainFrames())
                val current = session.displayRefreshRates()?.currentHz
                val sticks = stats != null && abs(stats.refreshHz - hz) < 1.5
                results += linkedMapOf(
                    "requestedHz" to hz,
                    "beforeHz" to before,
                    "requestResult" to request?.second,
                    "changeEvent" to change?.let { "${it.first} -> ${it.second}" },
                    "reportedHz" to current,
                    "measuredPeriodHz" to stats?.refreshHz,
                    "measuredFps" to stats?.measuredFps,
                    "missedPercent" to stats?.missedPercent,
                    "cpuP95Ms" to stats?.cpuMs?.p95,
                    "sticks" to sticks,
                )
                recorder.check("refresh ${hz.toInt()} Hz", sticks,
                    "request=${request?.second} event=${change?.let { "${it.first}->${it.second}" } ?: "none"} " +
                        "reported=$current measured=${stats?.let { "%.1f Hz / %.1f fps".format(it.refreshHz, it.measuredFps) }}")
            }
        }
        recorder.metric("refreshSwitch", results)

        // Passthrough on (4 s) / off.
        if (features and 2 == 0) {
            recorder.check("passthrough", ProbeStatus.FAIL, "XR_FB_passthrough not offered/loaded")
        } else {
            passthroughResults.clear()
            recorder.event("passthrough", "on")
            val startNs = System.nanoTime()
            session.setPassthrough(true)
            val on = passthroughResults.receiveWithin(3_000)
            val onMs = (System.nanoTime() - startNs) / 1e6
            delay(500)
            drainFrames()
            delay(4_000)
            val onStats = FrameStatsAggregator.summarize(drainFrames())
            recorder.event("passthrough", "off")
            session.setPassthrough(false)
            val off = passthroughResults.receiveWithin(3_000)
            delay(2_000)
            recorder.metric("passthrough", linkedMapOf(
                "enableResult" to on?.third,
                "enabled" to on?.second,
                "enableMs" to onMs,
                "statsWhileOn" to onStats,
                "disableResult" to off?.third,
                "disabledAfter" to off?.let { !it.second },
            ))
            recorder.check("passthrough on/off", on?.second == true && on.third == 0 && off?.third == 0,
                "on=${on?.third} (enabled=${on?.second}) off=${off?.third}; layers while on: ${onStats?.let { "%.1f fps".format(it.measuredFps) }}")
            recorder.needsUser("Passthrough step (about 35-40 s after the probe starts): the room shows in grayscale " +
                "for ~4 s with the checker quad still in front, then turns black again.")
        }
        recorder.needsUser("Black surroundings; checker quad 1.6 x 0.9 m about 2 m straight ahead; corners red " +
            "(top-left), green (top-right), blue (bottom-left), yellow (bottom-right); steady, no judder or swimming.")
        recorder.needsUser("During the refresh switch the quad stays steady at each rate (72/90/120 Hz).")
        session.removeQuad(QUAD_ID)
        val sticking = results.count { it["sticks"] == true }
        return "baseline ${baseline?.let { "%.1f fps, %.2f%% missed".format(it.measuredFps, it.missedPercent) } ?: "n/a"}; " +
            "refresh ${sticking}/${results.count { it["supported"] != false }} rates stuck; " +
            "passthrough ${if (features and 2 != 0) "tested" else "unavailable"}"
    }

    private companion object {
        const val QUAD_ID = 1
    }
}
