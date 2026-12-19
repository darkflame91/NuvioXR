package com.nuvio.tv.xr

import com.nuvio.tv.BuildConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class XrUserAgentTest {
    @Test
    fun `xr appends NuvioXR`() {
        assertEquals("Nuvio/1.2.3/NuvioXR", XrUserAgent.addon("Nuvio/1.2.3", isXr = true))
    }

    @Test
    fun `non-xr is unchanged`() {
        assertEquals("Nuvio/1.2.3", XrUserAgent.addon("Nuvio/1.2.3", isXr = false))
    }

    @Test
    fun `default overload follows the build flavor`() {
        val expected = if (BuildConfig.IS_XR_BUILD) "Nuvio/1.2.3/NuvioXR" else "Nuvio/1.2.3"
        assertEquals(expected, XrUserAgent.addon("Nuvio/1.2.3"))
    }
}
