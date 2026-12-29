package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.Format
import com.nuvio.xr.runtime.XrLog

/**
 * Hook H28: a rewritten MV-HEVC / MVC track alternates base and second view frames. Only the theater pairs them per
 * eye; any other output (the 2D window) would show both views in turn as one 2x-rate mono stream, so the video renderer
 * skips the second view there and the window plays the base view at the input rate. The same for a film that alternates
 * the eyes by itself, once the theater has shown it so ([NativeFrameSequential]).
 */
object MvStereoWindowFilter {
    /** True while an ExoPlayer renders into the theater texture (set by TheaterVideo on the main thread). */
    @Volatile var theaterBound: Boolean = false

    /** Playback thread: true if the frame at [presentationTimeUs] of [format] should be skipped (not rendered). */
    fun skips(format: Format, presentationTimeUs: Long): Boolean {
        if (theaterBound) return false
        val info = MvStereoInfo.from(format)
        val skip = if (info != null) isSecondView(info, presentationTimeUs) else NativeFrameSequential.windowSkips(format, presentationTimeUs)
        if (!skip) return false
        if (++skipped % LOG_EVERY == 1L) XrLog.i("mvstereo", "2D window: second view skipped", "skipped" to skipped)
        return true
    }

    private var skipped = 0L  // playback thread only
    private const val LOG_EVERY = 240L

    internal fun isSecondView(info: MvStereoInfo?, presentationTimeUs: Long): Boolean {
        info ?: return false
        val baseEye = if (info.baseIsLeft) MvStereoTiming.LEFT else MvStereoTiming.RIGHT
        return MvStereoTiming.eyeOf(presentationTimeUs) != baseEye
    }
}
