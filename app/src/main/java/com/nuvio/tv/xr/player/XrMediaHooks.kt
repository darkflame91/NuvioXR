package com.nuvio.tv.xr.player

import androidx.media3.common.Format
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

    /**
     * HF8 (hook H28, BL17): set once by the xr flavor; true for a decoded frame the video renderer skips instead of
     * rendering (the second view of a rewritten MV-HEVC / MVC track while the 2D window shows it). Null elsewhere.
     */
    @Volatile
    var outputFrameFilter: ((Format, Long) -> Boolean)? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    @JvmStatic
    fun skipsOutputFrame(format: Format?, presentationTimeUs: Long): Boolean {
        if (!BuildConfig.IS_XR_BUILD || format == null) return false
        val filter = outputFrameFilter ?: return false
        return runCatching { filter(format, presentationTimeUs) }.getOrDefault(false)
    }
}
