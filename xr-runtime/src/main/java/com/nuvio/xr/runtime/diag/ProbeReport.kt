package com.nuvio.xr.runtime.diag

/**
 * Result of one feasibility probe (P0.6): overall status, metrics, individual checks, a timeline of events, and what
 * still needs a person in the headset. Serialized by [ProbeReportJson] (schema `nuvioxr.probe` v1) to
 * `xr-diag/probe-<id>-<runId>.json` + `probe-<id>-latest.json`; `probes-latest.json` indexes the latest of every
 * probe (see [com.nuvio.xr.runtime.XrDiag.writeProbeReport]).
 */
data class ProbeReport(
    /** Probe id, e.g. "a" … "g". */
    val probe: String,
    val title: String,
    val runId: String?,
    val generatedAt: String,
    val status: ProbeStatus,
    val summary: String,
    /** Values: numbers, strings, booleans, null, lists, maps, [Distribution], [FrameStatsSummary]. */
    val metrics: Map<String, Any?>,
    val checks: List<ProbeCheck>,
    val needsUser: List<String>,
    val events: List<ProbeEvent>,
    val errors: List<String>,
) {
    companion object {
        const val SCHEMA = "nuvioxr.probe"
        /** Bump when a field changes meaning or is removed (adding fields is compatible). */
        const val SCHEMA_VERSION = 1
        const val INDEX_SCHEMA = "nuvioxr.probes"
        const val INDEX_SCHEMA_VERSION = 1
    }
}

enum class ProbeStatus { PASS, PARTIAL, FAIL, SKIPPED, ERROR }

data class ProbeCheck(val name: String, val status: ProbeStatus, val detail: String)

/** [tMs]: milliseconds since the probe started. */
data class ProbeEvent(val tMs: Long, val name: String, val detail: String?)

/**
 * Collects a probe's results while it runs (thread-safe), then [build]s the report. Overall status, unless given:
 * no checks → SKIPPED; all PASS/SKIPPED → PASS; only FAIL/ERROR → FAIL; otherwise PARTIAL.
 */
class ProbeRecorder(
    val probe: String,
    val title: String,
    val runId: String?,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val startMs = clockMs()
    private val metrics = LinkedHashMap<String, Any?>()
    private val checks = ArrayList<ProbeCheck>()
    private val needsUser = ArrayList<String>()
    private val events = ArrayList<ProbeEvent>()
    private val errors = ArrayList<String>()

    fun elapsedMs(): Long = clockMs() - startMs

    @Synchronized fun event(name: String, detail: String? = null) {
        events += ProbeEvent(elapsedMs(), name, detail)
    }

    @Synchronized fun metric(key: String, value: Any?) {
        metrics[key] = value
    }

    @Synchronized fun check(name: String, status: ProbeStatus, detail: String) {
        checks += ProbeCheck(name, status, detail)
    }

    fun check(name: String, passed: Boolean, detail: String) =
        check(name, if (passed) ProbeStatus.PASS else ProbeStatus.FAIL, detail)

    @Synchronized fun needsUser(step: String) {
        needsUser += step
    }

    @Synchronized fun error(message: String) {
        errors += message
    }

    @Synchronized fun build(generatedAt: String, summary: String, status: ProbeStatus? = null): ProbeReport =
        ProbeReport(
            probe = probe,
            title = title,
            runId = runId,
            generatedAt = generatedAt,
            status = status ?: overallStatus(checks),
            summary = summary,
            metrics = LinkedHashMap(metrics),
            checks = checks.toList(),
            needsUser = needsUser.toList(),
            events = events.toList(),
            errors = errors.toList(),
        )

    companion object {
        fun overallStatus(checks: List<ProbeCheck>): ProbeStatus {
            if (checks.isEmpty()) return ProbeStatus.SKIPPED
            val statuses = checks.map { it.status }
            val ok = statuses.count { it == ProbeStatus.PASS || it == ProbeStatus.SKIPPED }
            val bad = statuses.count { it == ProbeStatus.FAIL || it == ProbeStatus.ERROR }
            return when {
                ok == statuses.size -> ProbeStatus.PASS
                bad == statuses.size -> ProbeStatus.FAIL
                else -> ProbeStatus.PARTIAL
            }
        }
    }
}
