package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi

/**
 * HF17: MV-HEVC with its base view only, for a film whose 3D picture the decoder cannot keep up with. The rewritten stream
 * has three pictures per film picture (base, its copy, second view); the last two are thrown away before the decoder,
 * which leaves a third of the work. Base pictures never refer to the others, so this can start at any picture (checked
 * bit-exactly with FFmpeg); going back to 3D waits for the next key frame.
 */
object MvBaseOnly {
    /** Set by the theater after sustained overload ([DecoderOverload]); cleared for the next film. */
    @Volatile var active = false

    /**
     * The eye a released picture of [eye] is tagged with. While on, the screen is mono and shows left-tagged pictures
     * only, so the base view is tagged left whichever eye it is; second views the decoder still held stay hidden.
     */
    fun tagFor(eye: Int, baseEye: Int): Int =
        if (!active) eye else if (eye == baseEye) MvStereoTiming.LEFT else MvStereoTiming.RIGHT

    /** One per video renderer; playback thread. */
    @UnstableApi
    class InputFilter {
        private var dropping = false
        private var baseUs = Long.MIN_VALUE

        fun discards(format: Format?, timeUs: Long, keyFrame: Boolean): Boolean {
            if (!active && !dropping) return false
            val info = MvStereoInfo.from(format)
            if (info?.codec != MvCodec.MV_HEVC) return false.also { dropping = false }
            if (keyFrame) {  // always a base picture
                dropping = active
                baseUs = timeUs
                return false
            }
            dropping = true
            val baseEye = if (info.baseIsLeft) MvStereoTiming.LEFT else MvStereoTiming.RIGHT
            // The copy picture follows its base picture with the same time.
            if (MvStereoTiming.eyeOf(timeUs) != baseEye || timeUs == baseUs) return true
            baseUs = timeUs
            return false
        }
    }
}

/**
 * HF17: tells a decoder that cannot keep up from a stream that arrives too slowly. Fed once per second; [add] answers true
 * once, when [BAD_SECONDS] of the last [WINDOW] seconds showed clearly fewer pictures than the film has although enough of
 * the film was loaded. Pure.
 */
class DecoderOverload {
    private val bad = ArrayDeque<Boolean>()
    private var told = false

    /**
     * [playing]: the player runs or buffers, neither paused nor seeking. [fetching]: it buffers and still loads, as with
     * a slow network, so the second counts neither way.
     */
    fun add(playing: Boolean, bufferedMs: Long, shownPerS: Float, neededPerS: Float, fetching: Boolean = false): Boolean {
        if (!playing || neededPerS <= 0f) {
            bad.clear()
            return false
        }
        if (fetching) return false
        bad.addLast(bufferedMs >= MIN_BUFFER_MS && shownPerS < neededPerS * MIN_SHARE)
        if (bad.size > WINDOW) bad.removeFirst()
        if (told || bad.count { it } < BAD_SECONDS) return false
        told = true
        return true
    }

    fun reset() {
        bad.clear()
        told = false
    }

    companion object {
        const val WINDOW = 15
        const val BAD_SECONDS = 12
        const val MIN_SHARE = 0.75f
        const val MIN_BUFFER_MS = 2_000L
    }
}
