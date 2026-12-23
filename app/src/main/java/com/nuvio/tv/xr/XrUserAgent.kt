package com.nuvio.tv.xr

/**
 * NuvioXR User-Agent naming (PM.2): addons see `NuvioTV/<ver>/NuvioXR` from the xr build. Identity in
 * every other flavor. Hook H24 (`NetworkModule.kt`, shared first-party/addon client interceptor).
 */
object XrUserAgent {
    const val XR_SUFFIX = "/NuvioXR"

    fun addon(base: String): String = addon(base, XrFeaturePolicy.isXr)

    fun addon(base: String, isXr: Boolean): String = if (isXr) base + XR_SUFFIX else base
}
