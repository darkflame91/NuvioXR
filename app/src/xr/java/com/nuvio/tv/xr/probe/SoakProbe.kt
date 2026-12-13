package com.nuvio.tv.xr.probe

import android.os.SystemClock
import com.nuvio.xr.runtime.FoveationConfig
import com.nuvio.xr.runtime.FoveationLevel
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.diag.FrameStatsTotals
import com.nuvio.xr.runtime.diag.LeakCheck
import com.nuvio.xr.runtime.diag.LifecycleChecks
import com.nuvio.xr.runtime.diag.ProbeStatus
import com.nuvio.xr.runtime.diag.ProcessStats
import com.nuvio.xr.runtime.diag.ResourceTrend
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Probe s (PROBE-ONLY, P2.1): render-core soak. A static scene - a checker quad 2 m ahead (compositor quad layer) and a
 * small solid marker below it (top projection layer, so both layer kinds are submitted every frame) - runs for
 * `durationS` (default 30 min). Every `soakSampleS` (default 30 s, after a `soakWarmupS` warm-up, default 60 s) it
 * drains the frame samples into [FrameStatsTotals] and records process memory, threads, fds ([ProcessStats], after a
 * GC) and the native GL/OpenXR object counts ([XrImmersiveSession.resourceCounts]) into a [LeakCheck]; at the end every
 * metric gets a growth/slope verdict. Session interruptions are expected here, not failures: headset sleep/wake,
 * focus loss through the Meta menu and recenter are recorded and judged by [LifecycleChecks] (SKIPPED when they did
 * not happen), so one run with a person (or adb power/prox broadcasts) also proves "survives sleep/wake".
 *
 * `--ez soakChurn true`: at the start of every interval, release+create an external texture, switch the eye buffers
 * to per-eye and back, the render path to PROJECTION and back, and foveation to HIGH and back; the object counts must
 * still be flat at the sampling points (leaks in the recreate paths).
 */
class SoakProbe(host: ProbeHost) : BaseImmersiveProbe(host, "s", "Render-core soak: static scene, leaks, sleep/wake") {

    override val interruptionsInvalidate: Boolean = false

    override suspend fun run(): String {
        val intent = host.activity.intent
        val durationS = host.request.durationS ?: DEFAULT_DURATION_S
        val sampleS = intent.getIntExtra(EXTRA_SAMPLE_S, DEFAULT_SAMPLE_S).coerceIn(5, 600)
        val warmupS = intent.getIntExtra(EXTRA_WARMUP_S, DEFAULT_WARMUP_S).coerceIn(0, 600)
        val churn = intent.getBooleanExtra(EXTRA_CHURN, false)
        recorder.metric("config", linkedMapOf(
            "durationS" to durationS, "sampleS" to sampleS, "warmupS" to warmupS, "churn" to churn,
        ))

        session.setQuad(XrQuad(CHECKER_ID, Pose(Vec3(0f, 0f, -2f)), 1.6f, 0.9f, XrQuad.Content.CHECKER,
            contentWidthPx = 1920, contentHeightPx = 1080, layerFilter = contentFilter))
        session.setQuad(XrQuad(MARKER_ID, Pose(Vec3(0f, -0.6f, -2f)), 0.06f, 0.06f, XrQuad.Content.SOLID,
            color = XrQuad.Rgba(0.6f, 0.6f, 0.6f), zOrder = 10))

        val leaks = LeakCheck()
        val frames = FrameStatsTotals()
        val intervalMissed = ArrayList<Long>()
        var churnCycles = 0
        val startMs = SystemClock.elapsedRealtime()
        fun elapsedMs() = SystemClock.elapsedRealtime() - startMs

        delay(warmupS * 1_000L)
        drainFrames()  // warm-up frames (first frames, shader compilation) are not judged
        val origin = elapsedMs()
        sample(leaks, 0)
        recorder.event("baseline", "warm-up ${warmupS}s done; sampling every ${sampleS}s for ${durationS}s")
        val endMs = origin + durationS * 1_000L
        while (elapsedMs() < endMs) {
            val intervalStart = elapsedMs()
            if (churn) {
                churnOnce()
                churnCycles++
            }
            val wait = (intervalStart + sampleS * 1_000L).coerceAtMost(endMs) - elapsedMs()
            if (wait > 0) delay(wait)
            frames.add(drainFrames())?.let { intervalMissed += it.missedFrames }
            sample(leaks, elapsedMs() - origin)
        }

        session.removeQuad(MARKER_ID)
        session.removeQuad(CHECKER_ID)
        val verdicts = leaks.verdicts()
        recorder.metric("frames", frames.toMap())
        recorder.metric("missedPerInterval", intervalMissed)
        recorder.metric("leaks", verdicts.associate { it.metric to it.toMap() })
        recorder.metric("series", leaks.seriesMap())
        recorder.metric("churnCycles", churnCycles)

        recorder.check("frame loop", frames.frames > 0,
            "${frames.frames} frames, %.1f fps at %.0f Hz, %d pause(s) / %.0f s not rendering".format(
                Locale.ROOT, frames.measuredFps, frames.refreshHz, frames.pauses,
                frames.pausedMs / 1000.0))
        recorder.check("missed frames < 1%", frames.frames > 0 && frames.missedPercent < 1.0,
            "%d missed (%.2f%%), max gap %d periods, %d over-budget CPU frames, %d discarded".format(
                Locale.ROOT, frames.missedFrames, frames.missedPercent, frames.maxGapPeriods,
                frames.cpuOverBudgetFrames, frames.discardedFrames))
        leakCheck("no GL/OpenXR object leak", verdicts, LeakCheck.OBJECT_COUNTS)
        leakCheck("memory stable", verdicts, MEMORY_METRICS)
        leakCheck("threads and fds stable", verdicts, listOf("threads", "fds"))
        for (check in LifecycleChecks.evaluate(session.lifecycle())) recorder.check(check.name, check.status, check.detail)

        recorder.needsUser("Black surroundings; checker quad about 2 m ahead with a small grey square below it, steady " +
            "for the whole run (no flicker, no judder, no black frames).")
        recorder.needsUser("Sleep/wake (power button, or take the headset off ~1 min and put it back): the scene comes " +
            "back as before and the run continues.")
        recorder.needsUser("Meta button (universal menu) while the scene runs: the menu opens over it, the scene keeps " +
            "rendering; closing the menu returns focus.")
        recorder.needsUser("Recenter (hold the Meta button): the quad moves back in front of you.")

        val failed = verdicts.filterNot { it.ok }.map { it.metric }
        return String.format(
            Locale.ROOT, "%d samples over %ds; %.2f%% missed; leaks: %s; stops/resumes %d/%d, focus losses %d, recenters %d",
            leaks.samples, (elapsedMs() - origin) / 1000, frames.missedPercent,
            if (failed.isEmpty()) "none" else failed.joinToString(),
            session.lifecycle().runtimeStops, session.lifecycle().resumes, session.lifecycle().focusLosses,
            session.lifecycle().referenceSpaceChanges,
        )
    }

    private suspend fun sample(leaks: LeakCheck, tMs: Long) {
        val values = withContext(Dispatchers.IO) {
            // A GC first so the Java heap value reflects live objects, not garbage waiting for collection.
            Runtime.getRuntime().gc()
            ProcessStats.sample().toMap() + XrImmersiveSession.resourceCounts()
        }
        leaks.add(tMs, values)
        recorder.event("sample", "t=${tMs / 1000}s phase=${session.phase} " +
            "pss=${values["totalPssMb"]} gfx=${values["graphicsMb"]} threads=${values["threads"]} " +
            "swapchains=${values["xrSwapchains"]} textures=${values["glTextures"]}")
    }

    private fun leakCheck(name: String, verdicts: List<ResourceTrend.Verdict>, metrics: Collection<String>) {
        val selected = LeakCheck.select(verdicts, metrics)
        if (selected.isEmpty()) {
            recorder.check(name, ProbeStatus.SKIPPED, "no samples for ${metrics.joinToString()}")
            return
        }
        val bad = selected.filterNot { it.ok }
        recorder.check(name, bad.isEmpty(),
            if (bad.isEmpty()) selected.joinToString("; ") { "${it.metric} ${fmt(it.first)}->${fmt(it.last)}" }
            else bad.joinToString("; ") { it.describe() })
    }

    /** One churn cycle (~7 s): every create/destroy path of the render core once, then back to the original setup. */
    private suspend fun churnOnce() {
        createTexture(64, 64)?.let { session.releaseExternalTexture(it) }
        val multiview = session.multiview
        session.setMultiview(!multiview)
        delay(CHURN_STEP_MS)
        session.setMultiview(multiview)
        delay(CHURN_STEP_MS)
        val path = session.renderPath
        session.renderPath = if (path == XrImmersiveSession.RenderPath.PROJECTION) {
            XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS
        } else {
            XrImmersiveSession.RenderPath.PROJECTION
        }
        delay(CHURN_STEP_MS)
        session.renderPath = path
        delay(CHURN_STEP_MS)
        val foveation = session.foveation
        session.setFoveation(FoveationConfig(if (foveation.level == FoveationLevel.HIGH) FoveationLevel.LOW else FoveationLevel.HIGH))
        delay(CHURN_STEP_MS)
        session.setFoveation(foveation)
    }

    private fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.ROOT, "%.1f", v)

    private companion object {
        const val CHECKER_ID = 1
        const val MARKER_ID = 2
        const val DEFAULT_DURATION_S = 1800
        const val DEFAULT_SAMPLE_S = 30
        const val DEFAULT_WARMUP_S = 60
        const val CHURN_STEP_MS = 1_200L
        const val EXTRA_SAMPLE_S = "soakSampleS"
        const val EXTRA_WARMUP_S = "soakWarmupS"
        const val EXTRA_CHURN = "soakChurn"
        val MEMORY_METRICS = listOf("javaHeapMb", "nativeHeapMb", "graphicsMb", "totalPssMb")
    }
}
