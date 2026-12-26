package com.nuvio.xr.runtime.depth

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** BL52 b: a crash of the graphics driver happens once, not at every start. */
class DepthGpuAttemptTest {
    @get:Rule val folder = TemporaryFolder()
    private val marker get() = File(folder.root, "new/attempt")
    private fun start() = DepthGpuAttempt(marker)

    @Test
    fun aCrashIsRememberedUntilTheUserChoosesAgain() {
        start().begin()
        assertTrue(start().crashed)
        val later = start()
        assertTrue(later.crashed, "the choice is still stored, so the next start does not try either")
        assertTrue(later.retry())
        assertFalse(later.crashed)
        assertFalse(later.retry())
        later.begin()
        assertTrue(start().crashed, "crashed again")
    }

    @Test
    fun anOrderlyEndIsNoCrash() {
        val app = start()
        assertFalse(app.crashed)
        app.begin()
        app.end(worked = false)  // did not load, or the theater was closed
        assertFalse(start().crashed)
        app.begin()
        assertTrue(marker.exists(), "it has still never worked")
        app.end(worked = true)
        app.begin()
        assertFalse(start().crashed, "it works, so nothing is written any more")
    }
}
