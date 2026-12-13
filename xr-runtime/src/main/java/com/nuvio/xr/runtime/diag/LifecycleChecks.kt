package com.nuvio.xr.runtime.diag

import com.nuvio.xr.runtime.XrSessionLifecycle
import com.nuvio.xr.runtime.XrSessionLifecycle.Phase

/**
 * Report checks from a session's lifecycle record (P2.1 soak probe `s`): did the session survive what happened to it
 * during the run (headset sleep/wake or app background, focus loss through the Meta menu, recenter, session loss)?
 * Things that did not happen are SKIPPED, so a run without a person still passes. Pure, JVM-tested.
 */
object LifecycleChecks {

    fun evaluate(s: XrSessionLifecycle.Snapshot): List<ProbeCheck> = listOf(
        sleepWake(s), focus(s), recenter(s), sessionLoss(s), stateGraph(s),
    )

    private fun sleepWake(s: XrSessionLifecycle.Snapshot): ProbeCheck {
        val name = "survives sleep/wake"
        if (s.runtimeStops == 0) {
            return ProbeCheck(name, ProbeStatus.SKIPPED, "the runtime never stopped the session (no sleep/background)")
        }
        val ok = s.resumes >= s.runtimeStops && s.phase.showsFrames
        return ProbeCheck(
            name, if (ok) ProbeStatus.PASS else ProbeStatus.FAIL,
            "${s.runtimeStops} runtime stop(s), ${s.resumes} resume(s), ${s.ends} xrEndSession, final phase ${s.phase}",
        )
    }

    private fun focus(s: XrSessionLifecycle.Snapshot): ProbeCheck {
        val name = "focus regained"
        if (s.focusLosses == 0) return ProbeCheck(name, ProbeStatus.SKIPPED, "focus never lost (no Meta menu / dialog)")
        val ok = s.phase == Phase.FOCUSED
        return ProbeCheck(
            name, if (ok) ProbeStatus.PASS else ProbeStatus.FAIL,
            "${s.focusLosses} focus loss(es), ${s.focusGains} gain(s), final phase ${s.phase}",
        )
    }

    private fun recenter(s: XrSessionLifecycle.Snapshot): ProbeCheck =
        if (s.referenceSpaceChanges == 0) {
            ProbeCheck("recenter event", ProbeStatus.SKIPPED, "no reference-space change (no recenter)")
        } else {
            ProbeCheck("recenter event", ProbeStatus.PASS, "${s.referenceSpaceChanges} reference-space change(s)")
        }

    private fun sessionLoss(s: XrSessionLifecycle.Snapshot): ProbeCheck {
        val name = "no unrecovered session loss"
        if (s.lossPending == 0) return ProbeCheck(name, ProbeStatus.PASS, "no LOSS_PENDING")
        val ok = s.failedRecoveries == 0 && s.recoveries >= s.lossPending
        return ProbeCheck(
            name, if (ok) ProbeStatus.PASS else ProbeStatus.FAIL,
            "${s.lossPending} LOSS_PENDING, ${s.recoveries} recreated, ${s.failedRecoveries} failed",
        )
    }

    private fun stateGraph(s: XrSessionLifecycle.Snapshot): ProbeCheck = ProbeCheck(
        "state changes follow the OpenXR graph",
        if (s.unexpectedTransitions == 0) ProbeStatus.PASS else ProbeStatus.FAIL,
        if (s.unexpectedTransitions == 0) {
            "${s.history.size} transition(s) recorded"
        } else {
            "${s.unexpectedTransitions} unexpected: " + s.history.filterNot { it.expected }
                .joinToString { "${it.from}->${it.to}" }
        },
    )
}
