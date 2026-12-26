package com.nuvio.tv.xr.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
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

    /** HF17 (hook H42): gives the extractors a data source of the same stream; set once by the xr flavor, null elsewhere. */
    @Volatile
    var sourceBinder: ((ExtractorsFactory, androidx.media3.datasource.DataSource.Factory) -> ExtractorsFactory)? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    /** The extractors factory of a progressive source, allowed to read short ranges of the stream next to the main request. */
    @JvmStatic
    fun withSource(factory: ExtractorsFactory, source: androidx.media3.datasource.DataSource.Factory): ExtractorsFactory {
        if (!BuildConfig.IS_XR_BUILD) return factory
        val binder = sourceBinder ?: return factory
        return runCatching { binder(factory, source) }.getOrDefault(factory)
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

    /** HF10 (hook H28): makes the [XrVideoStage] of a new video renderer; set once by the xr flavor, null elsewhere. */
    @Volatile
    var videoStageFactory: (() -> XrVideoStage)? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    @JvmStatic
    fun newVideoStage(): XrVideoStage? =
        if (!BuildConfig.IS_XR_BUILD) null else videoStageFactory?.let { runCatching(it).getOrNull() }

    private val iptProfile = Regex("(?i)(dvhe|dvh1)\\.(05|20)\\..*")

    /**
     * HF10 (hook H30): Dolby Vision profiles 5 and 20 keep their RPU NAL units although the xr build strips Dolby Vision
     * otherwise: their picture is IPT-PQ-c2, so without the RPU there are no right colours ([XrVideoStage] uses it).
     */
    @JvmStatic
    fun keepsDvRpu(codecs: String?): Boolean =
        BuildConfig.IS_XR_BUILD && codecs != null && iptProfile.matches(codecs.trim())

    /**
     * HF12 (hook H28): the video decoder's configuration in the xr build. The theater shows video through a
     * SurfaceTexture; by default MediaCodec lets a new frame replace one still waiting in its queue, which loses single
     * eyes of frame-sequential stereo. `allow-frame-drop` = 0 makes every released frame arrive (Media3 does the same
     * for its own video sink); it has no effect on a SurfaceView.
     */
    @JvmStatic
    fun configureVideoCodec(mediaFormat: android.media.MediaFormat) {
        if (!BuildConfig.IS_XR_BUILD || android.os.Build.VERSION.SDK_INT < 29) return
        mediaFormat.setInteger("allow-frame-drop", 0)
    }

    /**
     * P5.4: builds the audio sink with the xr flavor's sound field renderer; set once by it, null elsewhere. Dormant: the
     * feature is off (D105), so upstream's `buildAudioSink` has no hook (was H67). To bring it back, put a line of our own
     * there that calls [buildAudioSink].
     */
    @Volatile
    var audioSinkFactory: ((DefaultAudioSink.Builder, Array<AudioProcessor>) -> AudioSink)? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    /** The sink of [builder], which has [processors] already; the xr flavor puts its own in front of them. */
    @JvmStatic
    fun buildAudioSink(builder: DefaultAudioSink.Builder, vararg processors: AudioProcessor): AudioSink {
        if (BuildConfig.IS_XR_BUILD) audioSinkFactory?.let { return it(builder, arrayOf(*processors)) }
        return builder.build()
    }

    /** HF17 (hook H28): the xr flavor's rules for late frames of frame-sequential 3D; a null answer means upstream's rule. */
    interface LateFrames {
        /** The decoded frame the next calls are about (called again while it waits for its time). Playback thread, like all. */
        fun onOutputFrame(format: Format, presentationTimeUs: Long)

        /** Whether to drop it; [earlyUs] is negative when it is late. [elapsedRealtimeUs]: now. */
        fun drops(earlyUs: Long, elapsedRealtimeUs: Long, isLast: Boolean): Boolean?

        /** Whether to show it right now although it is late. */
        fun forces(earlyUs: Long, sinceLastUs: Long): Boolean?

        /** Asked first: [USUAL_RULES], [SKIP] (never shown), or the release time (ns) with which it is shown now. */
        fun releaseTime(frame: Frame): Long = USUAL_RULES

        /** A frame goes to the surface with [releaseTimeNs]. */
        fun onReleased(presentationTimeUs: Long, releaseTimeNs: Long) {}

        /** A seek: frames not released yet are gone. */
        fun onSeek() {}

        /**
         * [playing]: false while playback is paused or has not started, when upstream shows no second frame.
         * [isLast]: the last frame of the stream. [decodeOnly]: before the position of a seek; upstream shows only the last one.
         * [toLastUs]: from this frame to the last one of the stream; `C.TIME_UNSET` while the end was not read yet.
         */
        class Frame(val playing: Boolean, val isLast: Boolean = false, val decodeOnly: Boolean = false, val toLastUs: Long = C.TIME_UNSET)

        companion object {
            const val USUAL_RULES = Long.MIN_VALUE
            const val SKIP = Long.MIN_VALUE + 1
        }
    }

    /**
     * Whether the frame at [timeUs] is the last one of its stream. Media3's [flag] says "at or after the known end" and keeps
     * the end of the clip before ([lastUs]) until the new clip's end was read, so in the second clip of a disc title it is
     * set for every frame.
     */
    fun isLastFrame(flag: Boolean, lastUs: Long, timeUs: Long): Boolean = flag && lastUs == timeUs

    /** Set once by the xr flavor; null elsewhere. */
    @Volatile
    @JvmStatic
    var lateFrames: LateFrames? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }
}
