package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.io.IOException

/** P6.7b: release logs keep what failed and where, never the exception messages. */
class XrLogRedactionTest {

    @Test
    fun messagesOfTheWholeCauseChainAreDropped() {
        val inner = IllegalStateException("Unable to resolve host private.example")
        val outer = IOException("GET https://private.example/Some%20Film.mkv?token=abc failed", inner)

        val text = XrLog.withoutMessages(outer).stackTraceToString()

        assertFalse("private.example" in text || "Film" in text || "token" in text, text)
        assertTrue(text.startsWith("java.io.IOException"), text)
        assertTrue("Caused by: java.lang.IllegalStateException" in text, text)
        assertTrue("messagesOfTheWholeCauseChainAreDropped" in text, "stack frames are kept: $text")
    }

    @Test
    fun aCauseCycleEnds() {
        val a = IOException("secret a")
        val b = IOException("secret b", a)
        a.initCause(b)

        val copy = XrLog.withoutMessages(a)

        assertTrue(generateSequence(copy) { it.cause }.count() < 20)
        assertEquals("java.io.IOException", copy.toString())
    }
}
