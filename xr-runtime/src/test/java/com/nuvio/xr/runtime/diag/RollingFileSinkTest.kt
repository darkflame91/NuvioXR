package com.nuvio.xr.runtime.diag

import com.nuvio.xr.runtime.XrDiag
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RollingFileSinkTest {
    private val dir: File = Files.createTempDirectory("xrdiag").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `appends lines and rotates into numbered backups, dropping the oldest`() {
        val log = File(dir, "nuvioxr.log")
        val sink = RollingFileSink(log, maxBytes = 20, maxBackups = 2)
        sink.append("line-1-aaaaaa")  // 14 bytes
        sink.append("line-2-bbbbbb")  // would be 28 > 20: rotate first
        sink.append("line-3-cccccc")
        sink.append("line-4-dddddd")
        sink.close()
        assertEquals("line-4-dddddd\n", log.readText())
        assertEquals("line-3-cccccc\n", File(dir, "nuvioxr.log.1").readText())
        assertEquals("line-2-bbbbbb\n", File(dir, "nuvioxr.log.2").readText())
        assertFalse(File(dir, "nuvioxr.log.3").exists())
        assertEquals(3, sink.files().size)
    }

    @Test
    fun `continues an existing file after reopen`() {
        val log = File(dir, "a.log")
        RollingFileSink(log, maxBytes = 1000).apply { append("one"); close() }
        RollingFileSink(log, maxBytes = 1000).apply { append("two"); close() }
        assertEquals("one\ntwo\n", log.readText())
    }

    @Test
    fun `atomic write replaces the target and leaves no temp file`() {
        val target = File(dir, "capabilities-latest.json")
        target.writeText("old")
        XrDiag.writeAtomically(target, "{\"new\":true}")
        assertEquals("{\"new\":true}", target.readText())
        assertFalse(File(dir, "capabilities-latest.json.tmp").exists())
        assertTrue(XrDiag.timestamp("yyyyMMdd-HHmmss", 0L) == "19700101-000000")
    }
}
