package com.nuvio.tv.xr

import okhttp3.OkHttpClient

/**
 * NuvioXR User-Agent naming (PM.2): addons see `NuvioTV/<ver>/NuvioXR` from the xr build. Identity in
 * every other flavor. Hook H24 (`NetworkModule.kt`, shared first-party/addon client).
 */
object XrUserAgent {
    const val XR_SUFFIX = "/NuvioXR"

    fun addon(base: String): String = addon(base, XrFeaturePolicy.isXr)

    fun addon(base: String, isXr: Boolean): String = if (isXr) base + XR_SUFFIX else base

    /** Hook H24: [builder] with the name put behind the User-Agent that upstream's interceptor before it has set; xr only. */
    fun install(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        if (!XrFeaturePolicy.isXr) return builder
        return builder.addInterceptor { chain ->
            val request = chain.request()
            val base = request.header("User-Agent") ?: return@addInterceptor chain.proceed(request)
            chain.proceed(request.newBuilder().header("User-Agent", addon(base)).build())
        }
    }
}
