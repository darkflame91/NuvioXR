package com.nuvio.tv.xr.view

import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.detect.StereoLayout as DetectedLayout
import com.nuvio.tv.xr.theater.DepthStrength
import com.nuvio.tv.xr.theater.TheaterGlow
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.xr.runtime.depth.DepthGpu
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * P3.3b: what the HMD view-settings menu ([XrViewMenu]) shows and does, without Compose (ARCHITECTURE.md §9
 * "Menu (P3.3b)"; D75, D76). Pure; JVM-tested. The menu buttons and the xrDebug `--es view` hook both go through
 * [XrViewMenuActions], so an unattended run exercises the same paths as the controller.
 *
 * - Rig rows ([XrViewControl]) change the **profile defaults** (D75: rig values are per profile).
 * - Stereo mode and swap eyes change **this title's** override (D75: per release); "use for all titles" copies them
 *   into the profile defaults and clears the title override; "reset this title" clears it.
 */

/** A numeric row: value in display units (inches, m, %, °, cm), step and menu range (narrower than the rig's). */
enum class XrViewControl(val step: Float, val min: Float) {
    /** Screen diagonal in inches (along the surface). */
    SIZE(10f, 30f),
    /** Distance from the head pivot in meters. */
    DISTANCE(0.25f, 1f),
    /** Curvature in percent (0 flat … 100 cylinder centred on the pivot). */
    CURVE(10f, 0f),
    /** Tilt in degrees (+ = up). */
    TILT(5f, -45f),
    /** Height offset in meters. */
    HEIGHT(0.1f, -1.5f),
    /** Subtitle layer in front of the screen, in cm (max: [XrViewSettings.maxSubtitleDepthM] of the distance). */
    SUBTITLE_DEPTH(10f, 0f);

    /** Upper end of the menu range; [SUBTITLE_DEPTH] depends on the distance. */
    fun max(s: XrViewSettings): Float = when (this) {
        SIZE -> 300f
        DISTANCE -> 10f
        CURVE -> 100f
        TILT -> 45f
        HEIGHT -> 1.5f
        SUBTITLE_DEPTH -> XrViewSettings.maxSubtitleDepthM(s.distanceM) * 100f
    }

    /** Current value in display units. */
    fun read(s: XrViewSettings): Float = when (this) {
        SIZE -> s.diagonalM / M_PER_INCH
        DISTANCE -> s.distanceM
        CURVE -> s.curvature * 100f
        TILT -> s.tiltDeg
        HEIGHT -> s.heightM
        SUBTITLE_DEPTH -> s.subtitleDepthM * 100f
    }

    /** [s] with this row set to [value] (display units, kept in the menu range; the settings clamp again). */
    fun write(s: XrViewSettings, value: Float): XrViewSettings {
        if (!value.isFinite()) return s
        val v = value.coerceIn(min, max(s))
        return when (this) {
            SIZE -> s.withDiagonal(v * M_PER_INCH)
            DISTANCE -> s.copy(distanceM = v)
            CURVE -> s.copy(curvature = v / 100f)
            TILT -> s.copy(tiltDeg = v)
            HEIGHT -> s.copy(heightM = v)
            SUBTITLE_DEPTH -> s.copy(subtitleDepthM = v / 100f)
        }.clamped()
    }

    /**
     * One step up or down, snapped to the step grid (108.4 in + → 110 in). [limit]: the upper end if the menu shows a
     * nearer one than [max] ([XrViewMenuModel.max]); a value above it counts as the limit.
     */
    fun stepped(s: XrViewSettings, up: Boolean, limit: Float = max(s)): XrViewSettings =
        write(s, XrViewMenuModel.snapStep(read(s).coerceAtMost(limit), step, min, limit, up))

    fun canStep(s: XrViewSettings, up: Boolean, limit: Float = max(s)): Boolean {
        val v = read(s).coerceAtMost(limit)
        return if (up) v < limit - EPS_DISPLAY else v > min + EPS_DISPLAY
    }

    /** Display text, e.g. `110 in`, `2.50 m`, `40 %`, `-5°`, `+0.3 m`, `2 cm`. Units are not translated (XR fork). */
    fun format(value: Float): String = when (this) {
        SIZE -> "${value.roundToInt()} in"
        DISTANCE -> String.format(Locale.ROOT, "%.2f m", value)
        CURVE -> "${value.roundToInt()} %"
        TILT -> "${signed(value.roundToInt().toFloat(), 0)}°"
        HEIGHT -> "${signed(value, 1)} m"
        SUBTITLE_DEPTH -> "${value.roundToInt()} cm"
    }

    fun format(s: XrViewSettings): String = format(read(s))

    companion object {
        const val M_PER_INCH = 0.0254f
        private const val EPS_DISPLAY = 1e-3f

        private fun signed(v: Float, decimals: Int): String {
            val text = String.format(Locale.ROOT, "%.${decimals}f", v)
            val zero = String.format(Locale.ROOT, "%.${decimals}f", 0f)
            return when {
                text == zero || text == "-$zero" -> zero
                v > 0f -> "+$text"
                else -> text
            }
        }

        /** The debug hook's names (`--es view distance=+`). */
        fun parse(name: String): XrViewControl? = when (name.trim().lowercase(Locale.ROOT)) {
            "size" -> SIZE
            "distance" -> DISTANCE
            "curve", "curvature" -> CURVE
            "tilt" -> TILT
            "height" -> HEIGHT
            "subdepth", "subtitledepth", "subtitle_depth" -> SUBTITLE_DEPTH
            else -> null
        }
    }
}

/** HF13: what the theater renders now; the stereo row names it. */
enum class XrRenderedType {
    DETECTING, MONO, DEPTH_3D, SBS_HALF, SBS_FULL, TB_HALF, TB_FULL,
    MVC_3D, MV_HEVC_3D, FRAME_SEQUENTIAL_3D, MVC_BASE_VIEW, MV_HEVC_BASE_VIEW,
}

object XrViewMenuModel {

    /**
     * HF13: taken from the renderer's effective mode ([XrEffectiveView]: override, title, profile, detection, debug),
     * never from the container alone. The detected format only names the multiview codec.
     */
    fun renderedType(state: TheaterViewSettings.State): XrRenderedType {
        val auto = (state.titleOverride.stereoMode ?: state.defaults.stereoMode) == XrStereoMode.AUTO
        val format = state.detectedFormat
        return when (state.effective.stereo.packing) {
            StereoPacking.SBS_HALF -> XrRenderedType.SBS_HALF
            StereoPacking.SBS_FULL -> XrRenderedType.SBS_FULL
            StereoPacking.TB_HALF -> XrRenderedType.TB_HALF
            StereoPacking.TB_FULL -> XrRenderedType.TB_FULL
            // Not a rewritten MV track: the file itself alternates the eyes (HF9, NativeFrameSequential).
            StereoPacking.FRAME_SEQUENTIAL -> when (format) {
                DetectedLayout.MVC -> XrRenderedType.MVC_3D
                DetectedLayout.MV_HEVC -> XrRenderedType.MV_HEVC_3D
                else -> XrRenderedType.FRAME_SEQUENTIAL_3D
            }
            StereoPacking.MONO -> when {
                state.effective.depth3d -> XrRenderedType.DEPTH_3D
                auto && state.detected == null -> XrRenderedType.DETECTING
                auto && format == DetectedLayout.MVC -> XrRenderedType.MVC_BASE_VIEW
                auto && format == DetectedLayout.MV_HEVC -> XrRenderedType.MV_HEVC_BASE_VIEW
                else -> XrRenderedType.MONO
            }
        }
    }

    /** Numeric rows the menu shows for the flat screen. */
    val MENU_CONTROLS: List<XrViewControl> = XrViewControl.entries

    /**
     * P5.3: whether the screen is a flat one. VR video has no screen, so the menu leaves out the rows that mean nothing
     * there (surroundings, screen rig, 2D to 3D, back-glow).
     */
    fun flatScreen(state: TheaterViewSettings.State): Boolean = state.effective.projection == null

    /** P5.3: the numeric rows of [state]; in VR video only the subtitles can still be moved. */
    fun controls(state: TheaterViewSettings.State): List<XrViewControl> =
        if (flatScreen(state)) MENU_CONTROLS else listOf(XrViewControl.SUBTITLE_DEPTH)

    /** P5.3: the fisheye lens angles, in the order of the row. */
    private val LENS_MODES: List<XrProjectionMode> =
        XrProjectionMode.entries.filter { (it.vr?.fisheyeFovDeg ?: 0f) > 0f }.sortedBy { it.vr!!.fisheyeFovDeg }

    /** P5.3: the lens angle row, only while a fisheye picture is shown; the arrows stop at both ends. */
    data class LensRow(val angleDeg: Int, val canDec: Boolean, val canInc: Boolean)

    fun lensRow(state: TheaterViewSettings.State): LensRow? {
        val i = lensIndex(state) ?: return null
        val enabled = state.titleKey != null
        return LensRow(LENS_MODES[i].vr!!.fisheyeFovDeg.toInt(), enabled && i > 0, enabled && i < LENS_MODES.lastIndex)
    }

    /** The projection with the next wider / narrower lens, null when no fisheye picture is shown. */
    fun nextLens(state: TheaterViewSettings.State, up: Boolean): XrProjectionMode? =
        lensIndex(state)?.let { LENS_MODES[(it + if (up) 1 else -1).coerceIn(LENS_MODES.indices)] }

    private fun lensIndex(state: TheaterViewSettings.State): Int? =
        LENS_MODES.indexOfFirst { it.vr == state.effective.projection }.takeIf { it >= 0 }

    /**
     * P3.6 (D108): the "3D depth strength" row. One row for both kinds of 3D, each with its own value for all titles: the
     * film's own two views, else 2D to 3D. [value]: null = nothing on the screen is in 3D.
     */
    data class DepthStrengthRow(val value: String?, val canDec: Boolean, val canInc: Boolean)

    fun depthStrengthRow(state: TheaterViewSettings.State): DepthStrengthRow {
        val level = depthStrength(state) ?: return DepthStrengthRow(null, canDec = false, canInc = false)
        return DepthStrengthRow(DepthStrength.format(level), canDec = level > DepthStrength.MIN, canInc = level < DepthStrength.MAX)
    }

    /** The strength that is at work now; null = no 3D on the screen. */
    fun depthStrength(state: TheaterViewSettings.State): Int? = when {
        state.effective.real3d -> state.defaults.filmDepthStrength
        state.effective.depth3d -> state.defaults.depth3dStrength
        else -> null
    }

    /** BL52 b: 2D to 3D runs on the graphics chip: chosen, and it has not [gpuFailed]. */
    fun depthOnGpu(s: XrViewSettings, gpuFailed: Boolean): Boolean = s.depth3dRuntime == DepthRuntime.GPU && !gpuFailed

    /**
     * BL52: the "2D to 3D" row: Off, then the models, round and round. One row for two stored values: off keeps the model
     * (the debug hook's `depth3d=on` goes back to it). BL52 b: the graphics chip has one model, so there it is Off or on,
     * and the processor's model is kept.
     */
    fun nextDepth3d(s: XrViewSettings, up: Boolean, gpuFailed: Boolean = false): XrViewSettings {
        if (depthOnGpu(s, gpuFailed)) return s.copy(depth3d = !s.depth3d)
        val models = XrDepthModel.entries
        val at = if (s.depth3d) 1 + s.depth3dModel.ordinal else 0
        val next = (at + if (up) 1 else models.size) % (models.size + 1)
        return if (next == 0) s.copy(depth3d = false) else s.copy(depth3d = true, depth3dModel = models[next - 1])
    }

    /** P4.5h: the disc's own subtitle depth is used, so the row shows that instead of the user's value. */
    fun setByDisc(control: XrViewControl, state: TheaterViewSettings.State): Boolean =
        control == XrViewControl.SUBTITLE_DEPTH && state.discSubtitleDepth

    /** P7.1: the scene around the viewer has a fixed screen; the user's own values wait for black or passthrough. */
    fun setByScene(control: XrViewControl, state: TheaterViewSettings.State): Boolean =
        control != XrViewControl.SUBTITLE_DEPTH && state.effective.scene != null

    /** Whether a row's arrow does something. VR video has no screen: only the subtitles in front of it can be moved. */
    fun canStep(control: XrViewControl, state: TheaterViewSettings.State, up: Boolean): Boolean =
        !setByDisc(control, state) && !setByScene(control, state) &&
            (state.effective.projection == null || control == XrViewControl.SUBTITLE_DEPTH) &&
            control.canStep(inScene(state), up, max(control, state))

    /**
     * Upper end of a row as the menu shows it. In VR video the subtitles float in front of the near rig of
     * [XrEffectiveView.rig], not of the profile's screen, so their depth ends half way to that one. The same goes for
     * the screen of a scene (P7.1).
     */
    fun max(control: XrViewControl, state: TheaterViewSettings.State): Float {
        val stored = control.max(state.defaults)
        if (control != XrViewControl.SUBTITLE_DEPTH) return stored
        val here = XrViewSettings.maxSubtitleDepthM(state.effective.rig.distanceM) * 100f
        return when {
            state.effective.scene != null -> minOf(stored * subtitleScale(state), here)
            state.effective.projection != null -> minOf(stored, here)
            else -> stored
        }
    }

    /** What a row shows: what is applied. The stored value may be more (in VR video), until the user steps it. */
    fun value(control: XrViewControl, state: TheaterViewSettings.State): Float =
        control.read(inScene(state)).coerceAtMost(max(control, state))

    /** P7.1: from the stored subtitle depth to the one in this scene ([XrViewResolver.subtitleDepthScale]). */
    fun subtitleScale(state: TheaterViewSettings.State): Float =
        state.effective.scene?.let { XrViewResolver.subtitleDepthScale(state.defaults, it) } ?: 1f

    /** The defaults as the rows show them: the subtitle depth of the scene. */
    private fun inScene(state: TheaterViewSettings.State): XrViewSettings =
        state.defaults.copy(subtitleDepthM = state.defaults.subtitleDepthM * subtitleScale(state))

    /** Order of the stereo row (the arrows cycle and wrap). */
    val STEREO_MODES: List<XrStereoMode> = listOf(
        XrStereoMode.AUTO, XrStereoMode.MONO, XrStereoMode.SBS_HALF, XrStereoMode.SBS_FULL,
        XrStereoMode.TB_HALF, XrStereoMode.TB_FULL,
    )

    /** P5.1: order of the projection row (the arrows cycle and wrap): the common ones first. */
    val PROJECTION_MODES: List<XrProjectionMode> = XrProjectionMode.entries

    fun nextProjection(mode: XrProjectionMode, up: Boolean): XrProjectionMode {
        val n = PROJECTION_MODES.size
        return PROJECTION_MODES[(PROJECTION_MODES.indexOf(mode) + (if (up) 1 else -1) + n) % n]
    }

    /** P7.2: whether the back-glow rows do anything here. */
    fun glowAllowed(state: TheaterViewSettings.State): Boolean =
        TheaterGlow.allowed(state.effective.environment, vrVideo = state.effective.projection != null)

    /** P7.1: the environment row: the user's choice, and what stands against it now. */
    data class EnvironmentRow(val chosen: XrEnvironmentMode, val problem: EnvironmentProblem?, val canDec: Boolean, val canInc: Boolean)

    fun environmentRow(state: TheaterViewSettings.State): EnvironmentRow {
        // One this APK no longer has (a scene of a later or a debug build) is shown as what it is: black.
        val chosen = state.defaults.environment.takeIf { it in state.environments } ?: XrEnvironmentMode.BLACK
        val problem = when {
            state.effective.projection != null -> EnvironmentProblem.VR_VIDEO
            else -> state.failedEnvironments[chosen]
        }
        // The row goes round, so both arrows work whenever there is another one to go to.
        val canStep = state.effective.projection == null && state.environments.any { it != chosen && it.inMenu }
        return EnvironmentRow(chosen, problem, canDec = canStep, canInc = canStep)
    }

    /** The test room is for the debug command only; a stored one is left by the next step and not come back to. */
    private val XrEnvironmentMode.inMenu get() = this != XrEnvironmentMode.TEST_ROOM

    /** The next one in the menu's order, from the last on to the first and back; what this APK lacks is not in the list. */
    fun nextEnvironment(state: TheaterViewSettings.State, up: Boolean): XrEnvironmentMode {
        val offered = state.environments
        val from = offered.indexOf(environmentRow(state).chosen).coerceAtLeast(0)
        val step = if (up) 1 else -1
        return (1..offered.size).map { offered[(from + it * step).mod(offered.size)] }.firstOrNull { it.inMenu }
            ?: XrEnvironmentMode.BLACK
    }

    /**
     * Next grid value (multiples of [step]) above / below [value], within [min] … [max]. A value already on the grid
     * moves a whole step; one between grid points snaps to the next one in that direction.
     */
    fun snapStep(value: Float, step: Float, min: Float, max: Float, up: Boolean): Float {
        val k = value / step
        val next = if (up) floor(k + GRID_EPS) + 1f else ceil(k - GRID_EPS) - 1f
        return (next * step).coerceIn(min, maxOf(min, max))
    }

    fun nextStereo(mode: XrStereoMode, up: Boolean): XrStereoMode {
        val i = STEREO_MODES.indexOf(mode).coerceAtLeast(0)
        val n = STEREO_MODES.size
        return STEREO_MODES[(i + (if (up) 1 else -1) + n) % n]
    }

    /** What the stereo / swap rows show for [state]: this title's choice, else the profile default. */
    data class TitleRows(
        val stereoMode: XrStereoMode,
        val stereoFromTitle: Boolean,
        val swapEyes: Boolean,
        val swapFromTitle: Boolean,
        /** HF13: what is on screen now ([renderedType]). */
        val rendered: XrRenderedType,
        /** False while the stream is not identified: the title rows and actions do nothing ([TheaterViewSettings]). */
        val enabled: Boolean,
        /** True when this title has its own choice ("reset this title" does something). */
        val hasOverride: Boolean,
        /** True when "use for all titles" does something: the projection is not a choice for all titles. */
        val canUseForAll: Boolean = hasOverride,
        /** P5.1: this title's projection row, and what is on screen now (null = flat). */
        val projectionMode: XrProjectionMode = XrProjectionMode.AUTO,
        val projectionFromTitle: Boolean = false,
        val projection: VrProjection? = null,
    )

    fun titleRows(state: TheaterViewSettings.State): TitleRows {
        val o = state.titleOverride
        return TitleRows(
            stereoMode = o.stereoMode ?: state.defaults.stereoMode,
            stereoFromTitle = o.stereoMode != null,
            swapEyes = o.swapEyes ?: state.defaults.swapEyes,
            swapFromTitle = o.swapEyes != null,
            rendered = renderedType(state),
            enabled = state.titleKey != null,
            hasOverride = !o.isEmpty,
            canUseForAll = o.stereoMode != null || o.swapEyes != null,
            projectionMode = o.projection ?: XrProjectionMode.AUTO,
            projectionFromTitle = o.projection != null,
            projection = state.effective.projection,
        )
    }

    private const val GRID_EPS = 1e-3f
}

/**
 * The menu's actions on the live [TheaterViewSettings] (main thread). Used by the menu buttons and by the xrDebug
 * receiver ([runCommands]), so both take the same path.
 */
object XrViewMenuActions {

    fun step(settings: TheaterViewSettings, control: XrViewControl, up: Boolean) {
        val state = settings.state.value
        if (XrViewMenuModel.setByScene(control, state)) return  // P7.1; the menu's arrows are off, the debug hook's are not
        val limit = XrViewMenuModel.max(control, state)
        val scale = if (control == XrViewControl.SUBTITLE_DEPTH) XrViewMenuModel.subtitleScale(state) else 1f
        if (scale == 1f) return settings.updateDefaults { control.stepped(it, up, limit) }
        settings.updateDefaults {
            val shown = (control.read(it) * scale).coerceAtMost(limit)
            control.write(it, XrViewMenuModel.snapStep(shown, control.step, control.min, limit, up) / scale)
        }
    }

    /** P7.2: the back-glow rows. */
    fun stepGlow(settings: TheaterViewSettings, up: Boolean) =
        settings.updateDefaults { it.copy(glow = TheaterGlow.steppedMode(it.glow, up)) }

    fun stepGlowBrightness(settings: TheaterViewSettings, up: Boolean) =
        settings.updateDefaults { it.copy(glowBrightnessPct = TheaterGlow.steppedBrightness(it.glowBrightnessPct, up)) }

    /** P7.1: the environment row's arrows. */
    fun stepEnvironment(settings: TheaterViewSettings, up: Boolean) =
        settings.setEnvironment(XrViewMenuModel.nextEnvironment(settings.state.value, up))

    fun set(settings: TheaterViewSettings, control: XrViewControl, value: Float) =
        settings.updateDefaults { control.write(it, value) }

    /** Stereo row arrows: cycles this title's mode, starting from what the row shows. */
    fun stepStereo(settings: TheaterViewSettings, up: Boolean) {
        val rows = XrViewMenuModel.titleRows(settings.state.value)
        settings.setTitleStereoMode(XrViewMenuModel.nextStereo(rows.stereoMode, up))
    }

    /** P5.1 projection row arrows: cycles this title's projection. */
    fun stepProjection(settings: TheaterViewSettings, up: Boolean) {
        val rows = XrViewMenuModel.titleRows(settings.state.value)
        settings.setTitleProjection(XrViewMenuModel.nextProjection(rows.projectionMode, up))
    }

    /** P5.3 lens angle row arrows: this title's fisheye projection with the next angle (stored as its projection). */
    fun stepLens(settings: TheaterViewSettings, up: Boolean) {
        XrViewMenuModel.nextLens(settings.state.value, up)?.let(settings::setTitleProjection)
    }

    /** P3.5: the profile-wide 2D-to-3D toggle (default off). */
    fun toggleDepth3d(settings: TheaterViewSettings) {
        settings.updateDefaults { it.copy(depth3d = !it.depth3d) }
    }

    /** HF20: the device stats overlay of all titles (default off). */
    fun toggleDeviceStats(settings: TheaterViewSettings) {
        settings.updateDefaults { it.copy(deviceStats = !it.deviceStats) }
    }

    /** BL52: the "2D to 3D" row's arrows ([XrViewMenuModel.nextDepth3d]). */
    fun stepDepth3d(settings: TheaterViewSettings, up: Boolean) {
        settings.updateDefaults { XrViewMenuModel.nextDepth3d(it, up, DepthGpu.failed) }
    }

    /** BL52 b: the "Depth runs on" row's arrows: processor or graphics chip. */
    fun toggleDepthRuntime(settings: TheaterViewSettings) =
        setDepthRuntime(settings, if (settings.state.value.defaults.depth3dRuntime == DepthRuntime.GPU) DepthRuntime.CPU else DepthRuntime.GPU)

    private fun setDepthRuntime(settings: TheaterViewSettings, runtime: DepthRuntime) {
        if (runtime == DepthRuntime.GPU) DepthGpu.retry()
        settings.updateDefaults { it.copy(depth3dRuntime = runtime) }
    }

    /** P3.6: the depth strength of the kind of 3D on the screen, one step. */
    fun stepDepthStrength(settings: TheaterViewSettings, up: Boolean) {
        XrViewMenuModel.depthStrength(settings.state.value)?.let { setDepthStrength(settings, it + if (up) 1 else -1) }
    }

    /** Sets it to [level] (clamped), for the film's own 3D or for 2D to 3D, whichever is shown; nothing without 3D. */
    fun setDepthStrength(settings: TheaterViewSettings, level: Int) {
        val view = settings.state.value.effective
        if (view.real3d) settings.updateDefaults { it.copy(filmDepthStrength = level) }
        else if (view.depth3d) settings.updateDefaults { it.copy(depth3dStrength = level) }
    }

    /** PQ3: the "Picture sharpness" row, for all titles. */
    fun stepSharpness(settings: TheaterViewSettings, up: Boolean) =
        settings.updateDefaults { it.copy(sharpness = it.sharpness + if (up) 1 else -1) }

    fun toggleSwap(settings: TheaterViewSettings) {
        val rows = XrViewMenuModel.titleRows(settings.state.value)
        settings.setTitleSwapEyes(!rows.swapEyes)
    }

    /**
     * Debug hook (`--es view "<key>=<value>[,…]"`): `size|distance|curve|tilt|height|subdepth` = `+`, `-` or a number
     * (display units); `stereo` = `+`, `-`, `auto` or a layout name / token (`mono`, `hsbs`, `SBS_FULL`, …);
     * `swap` = `on`, `off`, `toggle`; `depth3d` = `on`, `off`, `toggle`; `depthmodel` = `edgepad`, `edgepad_int8`, `fp32`, `int8` (ZipDepth) or, as the menu row, `+`, `-`;
     * `depthon` = `cpu`, `gpu` or, as the menu row, `+`, `-`; `depthstrength` = `+`, `-` or -10 … 10 (what is on the screen: the film's own 3D or 2D to 3D); `sharpness` = `+`, `-` or 0 … 5; `stats` = `on`, `off`, `toggle`; `glow` = `+`, `-`, `off`, `neutral` or `picture`; `glowbrightness` = `+`, `-` or a percent; `projection` = `+`, `-`, `auto`, `flat` or a projection (`180`, `360`, `fisheye200`, `eac`, `cubemap`, …); `environment` = `+`, `-` or a name (`black`, `passthrough`, `test_room`, …); `recenter`, `reset`, `default` (no value); `factory` (debug only: profile defaults
     * back to [XrViewSettings.DEFAULT]). Separate commands with `,` (the parser also accepts `;`, but `adb shell` splits on it, so use `,`). Returns one
     * result line per command.
     */
    fun runCommands(settings: TheaterViewSettings, commands: String): List<String> =
        commands.split(';', ',').map { it.trim() }.filter { it.isNotEmpty() }.map { run(settings, it) }

    private fun run(settings: TheaterViewSettings, command: String): String {
        val key = command.substringBefore('=').trim().lowercase(Locale.ROOT)
        val value = command.substringAfter('=', "").trim().lowercase(Locale.ROOT)
        XrViewControl.parse(key)?.let { control ->
            when (value) {
                "+" -> step(settings, control, up = true)
                "-" -> step(settings, control, up = false)
                else -> value.toFloatOrNull()?.let { set(settings, control, it) } ?: return "$command: bad value"
            }
            return "$command: ${control.format(settings.state.value.defaults)}"
        }
        when (key) {
            "stereo" -> when (value) {
                "+" -> stepStereo(settings, up = true)
                "-" -> stepStereo(settings, up = false)
                else -> settings.setTitleStereoMode(parseStereo(value) ?: return "$command: bad value")
            }
            "projection" -> {  // P5.1: +, -, auto, flat, 180, 360, fisheye190, eac, cubemap, … (VrProjection.parse)
                when (value) {
                    "+" -> stepProjection(settings, up = true)
                    "-" -> stepProjection(settings, up = false)
                    else -> settings.setTitleProjection(parseProjection(value) ?: return "$command: bad value")
                }
                val rows = XrViewMenuModel.titleRows(settings.state.value)
                return "$command: projection=${rows.projectionMode} shown=${rows.projection ?: "FLAT"} title=${rows.enabled}"
            }
            "swap" -> when (value) {
                "on", "true", "1" -> settings.setTitleSwapEyes(true)
                "off", "false", "0" -> settings.setTitleSwapEyes(false)
                "toggle", "" -> toggleSwap(settings)
                else -> return "$command: bad value"
            }
            "depth3d" -> when (value) {
                "on", "true", "1" -> settings.updateDefaults { it.copy(depth3d = true) }
                "off", "false", "0" -> settings.updateDefaults { it.copy(depth3d = false) }
                "toggle", "" -> toggleDepth3d(settings)
                else -> return "$command: bad value"
            }
            "depthmodel" -> when (value) {
                "+" -> stepDepth3d(settings, up = true)
                "-" -> stepDepth3d(settings, up = false)
                else -> {
                    val model = XrDepthModel.parse(value.uppercase(Locale.ROOT)) ?: return "$command: bad value"
                    settings.updateDefaults { it.copy(depth3dModel = model) }
                }
            }
            "depthon" -> when (value) {
                "+", "-" -> toggleDepthRuntime(settings)
                else -> {
                    val runtime = DepthRuntime.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == value } ?: return "$command: bad value"
                    setDepthRuntime(settings, runtime)
                }
            }
            "depthstrength" -> when (value) {
                "+" -> stepDepthStrength(settings, up = true)
                "-" -> stepDepthStrength(settings, up = false)
                else -> setDepthStrength(settings, value.toIntOrNull() ?: return "$command: bad value")
            }
            "sharpness" -> {
                when (value) {
                    "+" -> stepSharpness(settings, up = true)
                    "-" -> stepSharpness(settings, up = false)
                    else -> {
                        val level = value.toIntOrNull() ?: return "$command: bad value"
                        settings.updateDefaults { it.copy(sharpness = level) }
                    }
                }
                return "$command: ${settings.state.value.defaults.sharpness}"
            }
            "stats" -> {
                when (value) {
                    "on", "true", "1" -> settings.updateDefaults { it.copy(deviceStats = true) }
                    "off", "false", "0" -> settings.updateDefaults { it.copy(deviceStats = false) }
                    "toggle", "" -> toggleDeviceStats(settings)
                    else -> return "$command: bad value"
                }
                return "$command: ${settings.state.value.defaults.deviceStats}"
            }
            "environment", "env" -> {  // P7.1: +, - or a name (black, passthrough, test_room, …)
                when (value) {
                    "+" -> stepEnvironment(settings, up = true)
                    "-" -> stepEnvironment(settings, up = false)
                    else -> settings.setEnvironment(XrEnvironmentMode.parse(value.uppercase(Locale.ROOT)) ?: return "$command: bad value")
                }
                val state = settings.state.value
                return "$command: chosen=${state.defaults.environment} shown=${state.effective.environment} offered=${state.environments}"
            }
            "glow", "glowbrightness" -> {  // P7.2: glow = +, -, off, neutral, picture; glowbrightness = +, - or a percent
                when {
                    value != "+" && value != "-" && key == "glow" -> {
                        val mode = XrGlowMode.parse(value.uppercase(Locale.ROOT)) ?: return "$command: bad value"
                        settings.updateDefaults { it.copy(glow = mode) }
                    }
                    value != "+" && value != "-" -> {
                        val pct = value.toIntOrNull() ?: return "$command: bad value"
                        settings.updateDefaults { it.copy(glowBrightnessPct = pct) }
                    }
                    key == "glow" -> stepGlow(settings, up = value == "+")
                    else -> stepGlowBrightness(settings, up = value == "+")
                }
                val state = settings.state.value
                return "$command: chosen=${state.defaults.glow} ${state.defaults.glowBrightnessPct} % shown=${state.effective.glow}"
            }
            "recenter" -> return "$command: ${settings.recenter()}"
            "yaw" -> {  // debug only: look at the sides and the back of VR video
                settings.debugYaw(value.toFloatOrNull()?.takeIf { it.isFinite() } ?: return "$command: bad value")
                return command
            }
            "reset" -> settings.resetTitleOverride()
            "default" -> settings.saveTitleAsDefaults()
            "factory" -> settings.updateDefaults { XrViewSettings.DEFAULT }  // debug only: test hygiene, no menu row
            else -> return "$command: unknown key"
        }
        if (key.startsWith("depth")) {
            val d = settings.state.value.defaults
            return "$command: depth3d=${d.depth3d} model=${d.depth3dModel} on=${d.depth3dRuntime} strength=${d.depth3dStrength} " +
                "film=${d.filmDepthStrength} real3d=${settings.state.value.effective.real3d}"
        }
        val rows = XrViewMenuModel.titleRows(settings.state.value)
        return "$command: stereo=${rows.stereoMode}${if (rows.stereoFromTitle) "(title)" else ""} swap=${rows.swapEyes} " +
            "title=${rows.enabled}"
    }

    fun parseProjection(value: String): XrProjectionMode? = when (value.trim().lowercase(Locale.ROOT)) {
        "auto" -> XrProjectionMode.AUTO
        "flat" -> XrProjectionMode.FLAT
        else -> VrProjection.parse(value)?.let { p -> XrProjectionMode.entries.firstOrNull { it.vr == p } }
    }

    /** `auto`, or anything [StereoPacking.parse] knows (catalog names and tokens, as the `--es stereo` hook). */
    fun parseStereo(value: String): XrStereoMode? {
        if (value.trim().equals("auto", ignoreCase = true)) return XrStereoMode.AUTO
        val packing = StereoPacking.parse(value) ?: return null
        return XrStereoMode.entries.firstOrNull { it.packing == packing }
    }
}
