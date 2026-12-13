package com.nuvio.xr.runtime.diag

import com.nuvio.xr.runtime.XrSessionLifecycle
import com.nuvio.xr.runtime.XrSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LeakCheckTest {

    private val minute = 60_000L

    private fun counts(swapchains: Int, textures: Int = 1) = mapOf(
        "glTextures" to textures, "glFramebuffers" to 2, "glPrograms" to 9, "glBuffers" to 2, "glVertexArrays" to 2,
        "xrSwapchains" to swapchains, "xrSpaces" to 3, "xrSessions" to 1, "xrInstances" to 1,
    )

    @Test
    fun `a static 30 minute run with memory noise passes`() {
        val check = LeakCheck()
        for (i in 0..60) {
            val noise = if (i % 2 == 0) 1.5 else -1.5
            check.add(i * 30_000L, counts(2) + mapOf(
                "threads" to 80 + i % 2, "fds" to 120, "javaHeapMb" to 20.0 + noise, "nativeHeapMb" to 40.0 + noise,
                "graphicsMb" to 150.0, "totalPssMb" to 300.0 + noise * 2, "vmRssMb" to 500.0,
            ))
        }
        val verdicts = check.verdicts()
        assertEquals(61, check.samples)
        assertTrue(verdicts.all { it.ok }, verdicts.filterNot { it.ok }.joinToString { it.describe() })
        assertTrue(LeakCheck.allOk(verdicts, LeakCheck.OBJECT_COUNTS))
        // vmRssMb has no limit: kept in the series, not judged.
        assertFalse(verdicts.any { it.metric == "vmRssMb" })
        val series = check.seriesMap()
        assertEquals(61, (series["tS"] as List<*>).size)
        assertEquals(500.0, (series["vmRssMb"] as List<*>).first())
    }

    @Test
    fun `one extra swapchain or a steady memory climb is a leak`() {
        val check = LeakCheck()
        for (i in 0..60) {
            check.add(i * 30_000L, counts(if (i < 30) 2 else 3) + mapOf("totalPssMb" to 300.0 + i * 1.0))
        }
        val verdicts = check.verdicts()
        assertFalse(LeakCheck.allOk(verdicts, LeakCheck.OBJECT_COUNTS))
        assertEquals(listOf("xrSwapchains"), LeakCheck.select(verdicts, LeakCheck.OBJECT_COUNTS).filterNot { it.ok }.map { it.metric })
        val pss = verdicts.single { it.metric == "totalPssMb" }
        assertFalse(pss.ok, pss.describe()) // 120 MB/h, 58 MB growth
    }

    @Test
    fun `missing and non-numeric values are skipped and nothing judged is not ok`() {
        val check = LeakCheck()
        check.add(0, mapOf("graphicsMb" to null, "threads" to "n/a", "fds" to Double.NaN))
        assertEquals(0, check.samples)
        assertTrue(check.verdicts().isEmpty())
        assertFalse(LeakCheck.allOk(check.verdicts(), listOf("graphicsMb")))
    }
}

class LifecycleChecksTest {

    private fun lifecycle(vararg states: XrSessionState): XrSessionLifecycle {
        val l = XrSessionLifecycle()
        var t = 0L
        for (s in states) l.onState(s, ++t, exitRequested = false, canRecreate = true)
        return l
    }

    private val start = arrayOf(XrSessionState.IDLE, XrSessionState.READY, XrSessionState.SYNCHRONIZED,
        XrSessionState.VISIBLE, XrSessionState.FOCUSED)

    private fun statusOf(checks: List<ProbeCheck>, name: String) = checks.single { it.name == name }.status

    @Test
    fun `nothing happening is skipped, not failed`() {
        val checks = LifecycleChecks.evaluate(lifecycle(*start).snapshot())
        assertEquals(ProbeStatus.SKIPPED, statusOf(checks, "survives sleep/wake"))
        assertEquals(ProbeStatus.SKIPPED, statusOf(checks, "focus regained"))
        assertEquals(ProbeStatus.SKIPPED, statusOf(checks, "recenter event"))
        assertEquals(ProbeStatus.PASS, statusOf(checks, "no unrecovered session loss"))
        assertEquals(ProbeStatus.PASS, statusOf(checks, "state changes follow the OpenXR graph"))
        assertEquals(ProbeStatus.PASS, ProbeRecorder.overallStatus(checks))
    }

    @Test
    fun `sleep, wake, menu and recenter pass when the session comes back focused`() {
        val l = lifecycle(
            *start,
            XrSessionState.VISIBLE, XrSessionState.FOCUSED, // Meta menu
            XrSessionState.VISIBLE, XrSessionState.SYNCHRONIZED, XrSessionState.STOPPING, XrSessionState.IDLE, // sleep
            XrSessionState.READY, XrSessionState.SYNCHRONIZED, XrSessionState.VISIBLE, XrSessionState.FOCUSED, // wake
        )
        l.onReferenceSpaceChange()
        val checks = LifecycleChecks.evaluate(l.snapshot())
        assertTrue(checks.all { it.status == ProbeStatus.PASS }, checks.joinToString { "${it.name}=${it.status} ${it.detail}" })
    }

    @Test
    fun `asleep at the end or never refocused fails`() {
        val asleep = lifecycle(*start, XrSessionState.VISIBLE, XrSessionState.SYNCHRONIZED, XrSessionState.STOPPING,
            XrSessionState.IDLE)
        val checks = LifecycleChecks.evaluate(asleep.snapshot())
        assertEquals(ProbeStatus.FAIL, statusOf(checks, "survives sleep/wake"))
        assertEquals(ProbeStatus.FAIL, statusOf(checks, "focus regained"))
        val skipped = lifecycle(*start, XrSessionState.STOPPING) // off the state graph
        assertEquals(ProbeStatus.FAIL, statusOf(LifecycleChecks.evaluate(skipped.snapshot()), "state changes follow the OpenXR graph"))
    }
}
