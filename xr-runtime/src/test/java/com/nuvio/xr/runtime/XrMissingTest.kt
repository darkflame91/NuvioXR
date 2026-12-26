package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrMissingTest {
    private val quest = XrMissing.EXTENSIONS.values + "XR_KHR_opengl_es_enable"

    @Test
    fun `names are read with spaces and capitals, none clears, a wrong one refuses all`() {
        assertEquals(setOf("cylinder", "passthrough"), XrMissing.parse(" Cylinder, passthrough,"))
        assertEquals(setOf("touch", "hands"), XrMissing.parse("touch,hands"))
        assertEquals(emptySet(), XrMissing.parse("none"))
        assertNull(XrMissing.parse("cylinder,curve"))
        assertNull(XrMissing.parse("none,cylinder"))
        assertNull(XrMissing.parse(""))
    }

    @Test
    fun `a missing function is not among the offered extensions, the rest is untouched`() {
        assertEquals(quest, XrMissing.offered(quest, emptySet()))
        for ((name, extension) in XrMissing.EXTENSIONS) {
            assertEquals(quest - extension, XrMissing.offered(quest, setOf(name)), name)
        }
        assertEquals(listOf("XR_KHR_opengl_es_enable"), XrMissing.offered(quest, XrMissing.EXTENSIONS.keys))
        assertEquals(quest, XrMissing.offered(quest, setOf(XrMissing.TOUCH)), "no extension of its own")
    }

    @Test
    fun `an unknown head direction is a mark for the native session, not among the GL extensions`() {
        val missing = XrMissing.parse("headpose")!!
        assertEquals(quest + XrMissing.NO_HEAD_POSE, XrMissing.offered(quest, missing))
        assertEquals(listOf("GL_EXT_YUV_target"), XrMissing.offered(listOf("GL_EXT_YUV_target"), missing))
    }

    @Test
    fun `nothing is missing unless it was asked for`() = assertTrue(XrMissing.current.isEmpty())
}
