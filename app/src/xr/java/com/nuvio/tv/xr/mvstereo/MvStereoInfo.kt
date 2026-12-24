package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.xr.bitstream.h264.OffsetTimeline
import kotlin.math.roundToLong

/** P4.3: the stereo bitstream a rewritten video track came from. */
enum class MvCodec { MV_HEVC, MVC }

/**
 * HF10: why an MV-HEVC / MVC track plays as 2D. Carried in that track's `Format.metadata`, so it cannot outlive the film
 * (RV8).
 */
@UnstableApi
data class MvFallback(val reason: String) : Metadata.Entry {
    companion object {
        fun reason(format: Format?): String? {
            val metadata = format?.metadata ?: return null
            for (i in 0 until metadata.length()) {
                val entry = metadata.get(i)
                if (entry is MvFallback) return entry.reason
            }
            return null
        }

        /** [format] marked with [reason]; unchanged without one. */
        fun mark(format: Format, reason: String?): Format {
            if (reason == null) return format
            val entry = MvFallback(reason)
            return format.buildUpon().setMetadata(format.metadata?.copyWithAppendedEntries(entry) ?: Metadata(entry)).build()
        }
    }
}

/**
 * P4.3 marker (BL13; ARCHITECTURE-render-mvstereo.md MV2): carried in `Format.metadata` of a video track that
 * [MvStereoTrackOutput] rewrote to alternating eye frames. Media3 has no field for MVC or a rewritten MV-HEVC stream, so
 * detection ([com.nuvio.tv.xr.detect.Media3DetectionAdapter]), the theater and the frame tagging key on this entry.
 * Left-eye pictures have even sample times, right-eye pictures odd ones ([MvStereoTiming]).
 */
@UnstableApi
data class MvStereoInfo(
    val codec: MvCodec,
    /** Frame rate of the input (per view); the rewritten format's `frameRate` is twice this. 0 = unknown. */
    val inputFrameRate: Float,
    /** The base view is the left eye (SEI 176 for MV-HEVC when signalled, else the container / Blu-ray default). */
    val baseIsLeft: Boolean,
) : Metadata.Entry {
    override fun toString(): String = "MvStereoInfo(codec=$codec, inputFps=$inputFrameRate, baseIsLeft=$baseIsLeft)"

    companion object {
        /**
         * Which eye the base view is: the stream's own signalling ([sei]: SEI 176 of MV-HEVC, null if absent), else the
         * container's (BL28: [eyeViewsReversed] of the MP4 `stri` box, or a right-primary `stereoMode`), else the left
         * eye (the default of both formats).
         */
        fun resolveBaseIsLeft(sei: Boolean?, stereoMode: Int, eyeViewsReversed: Boolean = false): Boolean =
            sei ?: (!eyeViewsReversed && stereoMode != C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY)

        fun from(format: Format?): MvStereoInfo? {
            val metadata = format?.metadata ?: return null
            for (i in 0 until metadata.length()) {
                val entry = metadata.get(i)
                if (entry is MvStereoInfo) return entry
            }
            return null
        }

        /**
         * The format given downstream for a rewritten track: single-layer HEVC / AVC with the rewriter's output
         * parameter sets as `initializationData` ([csd]: HEVC one Annex B array, AVC SPS array then PPS array), twice
         * the frame rate, no codecs string or stereo mode, a larger input size bound, and [info] appended to the metadata.
         */
        fun rewrittenFormat(input: Format, info: MvStereoInfo, csd: List<ByteArray>): Format {
            val metadata = input.metadata?.copyWithAppendedEntries(info) ?: Metadata(info)
            return input.buildUpon()
                .setSampleMimeType(if (info.codec == MvCodec.MV_HEVC) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
                .setCodecs(null)
                .setInitializationData(csd)
                .setFrameRate(if (info.inputFrameRate > 0f) info.inputFrameRate * 2f else Format.NO_VALUE.toFloat())
                .setStereoMode(Format.NO_VALUE)
                .setMaxNumReorderSamples(Format.NO_VALUE)
                .setMaxInputSize(if (input.maxInputSize > 0) input.maxInputSize + MAX_INPUT_SIZE_EXTRA else Format.NO_VALUE)
                .setMetadata(metadata)
                .build()
        }

        /** Room for rewritten slice headers and in-band parameter sets on top of the input's largest sample. */
        private const val MAX_INPUT_SIZE_EXTRA = 64 * 1024
    }
}

/**
 * P4.5h: the subtitle depth values of an MVC track, on their way to the theater in the track's `Format.metadata`, so they
 * cannot outlive the film. Equal only to itself: another clip has other values.
 */
@UnstableApi
class MvSubtitleOffsets(val timeline: OffsetTimeline) : Metadata.Entry {
    fun addTo(format: Format): Format =
        format.buildUpon().setMetadata(format.metadata?.copyWithAppendedEntries(this) ?: Metadata(this)).build()

    companion object {
        fun from(format: Format?): OffsetTimeline? {
            val metadata = format?.metadata ?: return null
            for (i in 0 until metadata.length()) (metadata.get(i) as? MvSubtitleOffsets)?.let { return it.timeline }
            return null
        }
    }
}

/**
 * P4.3 sample times of a rewritten access unit (ARCHITECTURE-render-mvstereo.md MV3). Eye = parity of the time in µs
 * ([LEFT] even, [RIGHT] odd), so the eye survives every stage up to `VideoFrameMetadataListener` without side tables.
 * Pure; JVM-tested.
 */
object MvStereoTiming {
    const val LEFT = 0
    const val RIGHT = 1

    /** Offset of the second view after the base view: half the frame period (1..25 ms), 8 ms when the rate is unknown. */
    fun secondViewOffsetUs(frameRate: Float): Long {
        if (frameRate <= 0f || !frameRate.isFinite()) return DEFAULT_OFFSET_US
        return (500_000.0 / frameRate).roundToLong().coerceIn(MIN_OFFSET_US, MAX_OFFSET_US)
    }

    /** [timeUs], or the next microsecond, whichever has [eye]'s parity (never earlier than [timeUs]). */
    fun withEye(timeUs: Long, eye: Int): Long = if ((timeUs and 1L).toInt() == eye) timeUs else timeUs + 1

    fun eyeOf(timeUs: Long): Int = (timeUs and 1L).toInt()

    /** (base time, second-view time) for an input access unit at [timeUs]; the copy picture uses the base time. */
    fun times(timeUs: Long, baseIsLeft: Boolean, offsetUs: Long): Pair<Long, Long> {
        val baseEye = if (baseIsLeft) LEFT else RIGHT
        val base = withEye(timeUs, baseEye)
        return base to withEye(base + offsetUs, 1 - baseEye)
    }

    private const val DEFAULT_OFFSET_US = 8_000L
    private const val MIN_OFFSET_US = 1_000L
    private const val MAX_OFFSET_US = 25_000L
}
