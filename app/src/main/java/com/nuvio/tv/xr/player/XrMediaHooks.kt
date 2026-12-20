package com.nuvio.tv.xr.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ExtractorsFactory
import com.nuvio.tv.BuildConfig

/**
 * NuvioXR hook H25 (notes:UPSTREAM_HOOKS): media pipeline seam for MV-HEVC / MVC stereo (P4.3,
 * notes:ARCHITECTURE-render-mvstereo MV2).
 *
 * The player wraps its final extractors factory with [wrapExtractors]. Outside the xr build, or before the xr code
 * registered [extractorsWrapper] (done at process start by the xr-only `MvStereoHooksInstaller` provider), it returns
 * the factory unchanged, so `full` and `playstore` keep upstream behaviour.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object XrMediaHooks {
    /** Set once by the xr flavor; null everywhere else. */
    @Volatile
    var extractorsWrapper: ((ExtractorsFactory) -> ExtractorsFactory)? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    @JvmStatic
    fun wrapExtractors(factory: ExtractorsFactory): ExtractorsFactory {
        if (!BuildConfig.IS_XR_BUILD) return factory
        val wrapper = extractorsWrapper ?: return factory
        return runCatching { wrapper(factory) }.getOrDefault(factory)
    }
}
