package com.nuvio.tv.xr.stats

import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.mvstereo.MvCodec
import com.nuvio.tv.xr.theater.DepthStrength
import com.nuvio.tv.xr.theater.TheaterGlow
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.tv.xr.view.TheaterViewSettings
import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import java.util.Locale

/**
 * HF20: the stats overlay's "FX" entries: the processing that changes the picture or sound now. A setting that does
 * nothing on this picture gives no entry. 2D to 3D has its own line ([DeviceStats.depth]). Pure; JVM-tested.
 */
internal object ActiveEffects {
    /** What the theater does with the picture and sound now, beyond its view settings. A cost <= 0 or NaN = unknown. */
    data class Picture(
        /** The layout on the screen (the debug override included). */
        val stereo: StereoLayout = StereoLayout.MONO,
        /** A film is on the screen. */
        val shown: Boolean = true,
        /** Compositor layers: the glow, the sharpness and the depth strength exist only there. */
        val layers: Boolean = true,
        /** The film is in the small window of the recommendation page. */
        val filmWindow: Boolean = false,
        /** The film's own depth is stretched or flattened. */
        val depthRange: Boolean = false,
        /** GPU time of that per film picture. */
        val depthRangeMs: Float = Float.NaN,
        /** The bitstream behind frame-sequential eyes; null = the file itself alternates them. */
        val mvCodec: MvCodec? = null,
        /** Our Dolby Vision stage draws the picture. */
        val dovi: Boolean = false,
        /** Its time per picture on its own thread. */
        val doviMs: Float = Float.NaN,
        val spatialAudio: Boolean = false,
        /** Its share of one CPU core. */
        val spatialCorePct: Float = Float.NaN,
    )

    fun of(state: TheaterViewSettings.State, p: Picture): List<StatText> = buildList {
        val view = state.effective
        val flat = view.projection == null
        if (p.shown) layout(view.projection, p)?.let { add(StatText(it)) }
        surroundings(state)?.let(::add)
        val onLayer = p.shown && p.layers
        val glow = view.glow
        if (glow != null) {
            if (onLayer && !p.filmWindow) {
                val kind = if (glow.mode == com.nuvio.xr.runtime.XrQuad.Glow.Mode.NEUTRAL) "neutral" else "picture"
                add(StatText("glow $kind ${TheaterGlow.clampBrightness(state.defaults.glowBrightnessPct)}%"))
            }
        } else if (state.glowTooSlow && state.defaults.glow != XrGlowMode.OFF && TheaterGlow.allowed(view.environment, !flat)) {
            add(StatText("glow off: too slow", StatLevel.WARN))
        }
        if (onLayer && flat && view.sharpness > 0) add(StatText("sharp ${view.sharpness}"))
        if (onLayer && flat && p.stereo.stereo && p.depthRange && view.filmDepthStrength != 0) {
            add(StatText("3D depth ${DepthStrength.format(view.filmDepthStrength)}${cost(p.depthRangeMs)}"))
        }
        if (p.shown && p.dovi) add(StatText("DoVi to SDR${cost(p.doviMs)}"))
        if (p.shown && p.stereo.stereo && state.discSubtitleDepth) add(StatText("subs at disc depth"))
        if (p.spatialAudio) {
            val load = if (p.spatialCorePct > 0f) String.format(Locale.ROOT, " %.0f%% core", p.spatialCorePct) else ""
            add(StatText("spatial audio$load"))
        }
    }

    private fun cost(ms: Float) = if (ms > 0f) String.format(Locale.ROOT, " %.1f ms", ms) else ""

    /** E.g. `SBS half`, `MVC`, `180 SBS full`; null for a flat 2D picture. */
    private fun layout(projection: VrProjection?, p: Picture): String? {
        val eyes = when (p.stereo.packing) {
            StereoPacking.MONO -> null
            StereoPacking.SBS_HALF -> "SBS half"
            StereoPacking.SBS_FULL -> "SBS full"
            StereoPacking.TB_HALF -> "TB half"
            StereoPacking.TB_FULL -> "TB full"
            StereoPacking.FRAME_SEQUENTIAL -> when (p.mvCodec) {
                MvCodec.MV_HEVC -> "MV-HEVC"
                MvCodec.MVC -> "MVC"
                null -> "3D frame by frame"
            }
        }
        val around = when (projection) {
            null -> null
            VrProjection.ERP_180 -> "180"
            VrProjection.ERP_360 -> "360"
            VrProjection.FISHEYE_180, VrProjection.FISHEYE_190, VrProjection.FISHEYE_200, VrProjection.FISHEYE_220 ->
                "fisheye ${projection.fisheyeFovDeg.toInt()}"
            VrProjection.EAC -> "EAC"
            VrProjection.CUBEMAP_3X2, VrProjection.CUBEMAP_6X1 -> "cubemap"
        }
        return listOfNotNull(around, eyes).joinToString(" ").ifEmpty { null }
    }

    /** The surroundings shown, or why the chosen ones are not. */
    private fun surroundings(state: TheaterViewSettings.State): StatText? {
        val view = state.effective
        if (view.environment != XrEnvironmentMode.BLACK) return StatText(name(view.environment))
        val chosen = state.defaults.environment
        if (chosen == XrEnvironmentMode.BLACK) return null
        if (view.projection != null) return StatText("${name(chosen)} off: VR video")
        val why = when {
            state.failedEnvironments[chosen] == EnvironmentProblem.TOO_SLOW -> "too slow"
            chosen in state.failedEnvironments -> "failed"
            chosen !in state.environments -> "not available"
            else -> return null
        }
        return StatText("${name(chosen)} off: $why", StatLevel.WARN)
    }

    private fun name(mode: XrEnvironmentMode) = mode.name.lowercase(Locale.ROOT).replace('_', ' ')
}
