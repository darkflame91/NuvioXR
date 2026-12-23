package com.nuvio.tv.xr.theater

import androidx.annotation.StringRes
import com.nuvio.tv.R

/**
 * P4.4: what the viewer is told when a recognised MV-HEVC / MVC film plays in 2D because the rewriter cannot handle it.
 * [of] maps the technical reason of [com.nuvio.tv.xr.mvstereo.MvStereoStatus]; null = nothing to tell (3D plays, or the
 * case has its own notice). Pure; JVM-tested.
 */
internal enum class Unsupported3d(@StringRes val text: Int) {
    INTERLACED(R.string.xr_notice_3d_reason_interlaced),
    VIEWS(R.string.xr_notice_3d_reason_views),
    ONE_VIEW(R.string.xr_notice_3d_reason_one_view),
    DAMAGED(R.string.xr_notice_3d_reason_damaged),
    ENCODING(R.string.xr_notice_3d_reason_encoding);

    companion object {
        /** The status text of the overload fallback; it has its own notice ([TheaterVideo]). */
        const val TOO_SLOW = "decoder too slow"

        fun of(reason: String?): Unsupported3d? {
            if (reason == null || reason == TOO_SLOW) return null
            fun has(vararg parts: String) = parts.any { reason.contains(it, ignoreCase = true) }
            return when {
                has("MBAFF", "field pictures", "field coding") -> INTERLACED
                has("only two-view", "only stereo") -> VIEWS
                has("without a second-view", "without the second view") -> ONE_VIEW
                has("Malformed") -> DAMAGED
                else -> ENCODING
            }
        }
    }
}
