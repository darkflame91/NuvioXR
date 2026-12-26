package com.nuvio.tv.xr

import com.nuvio.tv.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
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

    @Test
    fun `the client sends the name upstream sets, with ours behind it`() {
        var sent: List<String>? = null
        val client = OkHttpClient.Builder()
            .addInterceptor { it.proceed(it.request().newBuilder().header("User-Agent", "NuvioTV/1.2.3").build()) }
            .let(XrUserAgent::install)
            .addInterceptor {
                sent = it.request().headers("User-Agent")
                Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(204).message("").build()
            }
            .build()
        client.newCall(Request.Builder().url("http://localhost/").build()).execute().close()
        assertEquals(listOf(XrUserAgent.addon("NuvioTV/1.2.3")), sent)
    }
}
