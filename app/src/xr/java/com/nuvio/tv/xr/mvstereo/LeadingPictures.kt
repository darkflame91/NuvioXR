package com.nuvio.tv.xr.mvstereo

/**
 * BL18: which HEVC pictures a stream that starts in its middle (after a seek) can't show. The leading pictures of the
 * first key picture (NAL types 8, 9: RASL) refer to pictures from before it. A trailing picture ends them (H.265 7.4.2.2),
 * and so does the next key picture: its own leading pictures refer to what was decoded since the first one.
 */
internal class LeadingPictures {
    private var dropping = false
    private var keySeen = false
    private var awaitKey = false

    /** The stream starts again. [awaitKey]: in the middle of a group, so nothing is of use before the next key picture. */
    fun restart(awaitKey: Boolean = false) {
        dropping = true
        keySeen = false
        this.awaitKey = awaitKey
    }

    /** [type]: the NAL unit type of the picture's base layer. True: leave the picture out. */
    fun drops(type: Int): Boolean {
        if (!dropping) return false
        val key = type in 16..23
        if (awaitKey && !key) return true
        awaitKey = false
        when {
            key -> if (keySeen) dropping = false else keySeen = true
            type == 8 || type == 9 -> return true
            type != 6 && type != 7 -> dropping = false  // RADL pictures (6, 7) can be decoded, but end nothing
        }
        return false
    }
}
