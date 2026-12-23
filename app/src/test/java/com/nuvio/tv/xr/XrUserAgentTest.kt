package com.nuvio.tv.xr

import com.nuvio.tv.BuildConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class XrUserAgentTest {
    @Test
    fun `xr appends NuvioXR`() {
        assertEquals("NuvioTV/1.2.3/NuvioXR", XrUserAgent.addon("NuvioTV/1.2.3", isXr = true))
    }

    @Test
    fun `non-xr is unchanged`() {
        assertEquals("NuvioTV/1.2.3", XrUserAgent.addon("NuvioTV/1.2.3", isXr = false))
    }

    @Test
    fun `default overload follows the build flavor`() {
        val expected = if (BuildConfig.IS_XR_BUILD) "NuvioTV/1.2.3/NuvioXR" else "NuvioTV/1.2.3"
        assertEquals(expected, XrUserAgent.addon("NuvioTV/1.2.3"))
    }
}
