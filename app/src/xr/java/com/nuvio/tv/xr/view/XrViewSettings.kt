package com.nuvio.tv.xr.view

import com.nuvio.tv.xr.detect.StereoLayoutMapping
import com.nuvio.tv.xr.env.EnvironmentSpec
import com.nuvio.tv.xr.theater.DepthStrength
import com.nuvio.tv.xr.theater.PictureSharpness
import com.nuvio.tv.xr.theater.TheaterGlow
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import kotlin.math.min

/**
 * The theater's view settings. Pure.
 * - [XrViewSettings]: the per-profile defaults (screen rig, stereo mode, swap eyes, subtitle depth, environment).
 * - [XrTitleOverride]: what was chosen for one title/release (stereo mode, swap eyes); null fields inherit.
 * - [XrViewResolver]: debug override > title override > profile default > detection (AUTO) > MONO.
 */

/**
 * Stereo mode of the view menu: [AUTO] follows detection, every other value forces a layout. [FRAME_SEQUENTIAL]: the
 * file's frames are left and right in turn. The names are stored, so they stay.
 */
enum class XrStereoMode(val packing: StereoPacking?) {
    AUTO(null),
    MONO(StereoPacking.MONO),
    SBS_HALF(StereoPacking.SBS_HALF),
    SBS_FULL(StereoPacking.SBS_FULL),
    TB_HALF(StereoPacking.TB_HALF),
    TB_FULL(StereoPacking.TB_FULL),
    FRAME_SEQUENTIAL(StereoPacking.FRAME_SEQUENTIAL);

    companion object {
        /** Stored name back to the value; unknown or null gives null (the caller keeps its default). */
        fun parse(name: String?): XrStereoMode? = entries.firstOrNull { it.name == name }
    }
}

/**
 * Projection of the view menu: [AUTO] follows detection (unknown = flat), [FLAT] is the theater screen, the rest
 * surround the viewer. Kept per title only: a projection as the default of all titles would wrap every film.
 */
enum class XrProjectionMode(val vr: VrProjection?) {
    AUTO(null),
    FLAT(null),
    VR_180(VrProjection.ERP_180),
    VR_360(VrProjection.ERP_360),
    FISHEYE_180(VrProjection.FISHEYE_180),
    FISHEYE_190(VrProjection.FISHEYE_190),
    FISHEYE_200(VrProjection.FISHEYE_200),
    FISHEYE_220(VrProjection.FISHEYE_220),
    EAC(VrProjection.EAC),
    CUBEMAP_3X2(VrProjection.CUBEMAP_3X2),
    CUBEMAP_6X1(VrProjection.CUBEMAP_6X1);

    companion object {
        fun parse(name: String?): XrProjectionMode? = entries.firstOrNull { it.name == name }
    }
}

/**
 * The depth model of 2D to 3D (all bundled in the xr APK). The names are stored, so they stay; [FP32] and [INT8] are
 * ZipDepth's. The order is the menu's.
 */
enum class XrDepthModel {
    EDGEPAD,
    EDGEPAD_INT8,
    FP32,
    INT8;

    companion object {
        fun parse(name: String?): XrDepthModel? = entries.firstOrNull { it.name == name }
    }
}

/**
 * What surrounds the screen. The scenes have a fixed screen ([com.nuvio.tv.xr.env.EnvironmentSpec]) and are offered
 * only when their files are in the APK ([com.nuvio.tv.xr.env.EnvironmentCatalog]). [allowsGlow]: the back-glow may be
 * used there.
 */
enum class XrEnvironmentMode(val allowsGlow: Boolean = false) {
    BLACK(allowsGlow = true),
    GRAND_THEATER,
    HOME_THEATER(allowsGlow = true),
    CAMP,
    /** Debug builds only (its files are in src/xrDebug), and only by the debug command, never a menu step: plain boxes to test everything around the scenes. */
    TEST_ROOM(allowsGlow = true),
    /** Last in the menu's order, which goes round: one step on from here is black again. */
    PASSTHROUGH(allowsGlow = true);

    companion object {
        fun parse(name: String?): XrEnvironmentMode? = entries.firstOrNull { it.name == name }
    }
}

/**
 * Per-profile defaults. Rig fields as [ScreenRigSettings] uses them (meters / degrees, LOCAL space, head at the
 * origin): [screenWidthM] along the surface (16:9 screen), [distanceM] from the pivot, [curvature] 0 flat … 1 cylinder
 * centred on the pivot, [tiltDeg] pitch (+ = up), [heightM] pivot offset. Yaw is not stored: recenter sets it per
 * session. [subtitleDepthM]: how far the subtitles float in front of the screen; 0 = on it.
 */
data class XrViewSettings(
    val screenWidthM: Float = ScreenRigSettings.DEFAULT_WIDTH_M,
    val distanceM: Float = ScreenRigSettings.DEFAULT_DISTANCE_M,
    val curvature: Float = 0f,
    val tiltDeg: Float = 0f,
    val heightM: Float = 0f,
    val stereoMode: XrStereoMode = XrStereoMode.AUTO,
    val swapEyes: Boolean = false,
    val subtitleDepthM: Float = DEFAULT_SUBTITLE_DEPTH_M,
    val environment: XrEnvironmentMode = XrEnvironmentMode.BLACK,
    /** Render 2D content in 3D from estimated depth. Default off. */
    val depth3d: Boolean = false,
    /** Which model estimates the depth; kept while [depth3d] is off. */
    val depth3dModel: XrDepthModel = XrDepthModel.FP32,
    /** "Depth runs on": the graphics chip has one model, so [depth3dModel] is only used on the processor. */
    val depth3dRuntime: DepthRuntime = DepthRuntime.CPU,
    /** "3D depth strength" of 2D to 3D, -10 (flat) to +10 ([DepthStrength]); 0 = the comfortable depth. */
    val depth3dStrength: Int = 0,
    /** The same for films with their own 3D; 0 = as filmed. */
    val filmDepthStrength: Int = 0,
    /** "Picture sharpness", 0 (off) to 5 ([PictureSharpness]). */
    val sharpness: Int = PictureSharpness.MIN,
    /** Live device stats in the top-left corner of the screen. Default off. */
    val deviceStats: Boolean = false,
    /** Light behind the screen ([TheaterGlow]). Default off. */
    val glow: XrGlowMode = XrGlowMode.OFF,
    val glowBrightnessPct: Int = TheaterGlow.DEFAULT_BRIGHTNESS_PCT,
) {
    /** Ranges of [ScreenRigSettings.clamped]; non-finite values fall back to the defaults. Subtitle depth: see [maxSubtitleDepthM]. */
    fun clamped(): XrViewSettings {
        val rig = toRig().clamped()
        val depth = finiteOr(subtitleDepthM, DEFAULT_SUBTITLE_DEPTH_M).coerceIn(0f, maxSubtitleDepthM(rig.distanceM))
        return copy(screenWidthM = rig.widthM, distanceM = rig.distanceM, curvature = rig.curvature, tiltDeg = rig.tiltDeg,
            heightM = rig.heightM, subtitleDepthM = depth,
            depth3dStrength = DepthStrength.clamp(depth3dStrength), filmDepthStrength = DepthStrength.clamp(filmDepthStrength),
            sharpness = PictureSharpness.clamp(sharpness),
            glowBrightnessPct = TheaterGlow.clampBrightness(glowBrightnessPct))
    }

    /** The screen rig for these settings; [yawDeg] comes from recenter (transient). Aspect stays the 16:9 default. */
    fun toRig(yawDeg: Float = 0f): ScreenRigSettings = ScreenRigSettings(
        distanceM = distanceM, widthM = screenWidthM, heightM = heightM, tiltDeg = tiltDeg, yawDeg = yawDeg,
        curvature = curvature,
    ).clamped()

    /** Same settings with the width set from a diagonal along the surface (the menu's "size"). */
    fun withDiagonal(diagonalM: Float): XrViewSettings = copy(screenWidthM = toRig().withDiagonal(diagonalM).widthM).clamped()

    val diagonalM: Float get() = toRig().diagonalM

    companion object {
        const val DEFAULT_SUBTITLE_DEPTH_M = 0f
        /** Far screens need metres: 1 m in front of one 5 m away is only a few pixels, much less than 3D films use. */
        const val MAX_SUBTITLE_DEPTH_M = 5f

        val DEFAULT = XrViewSettings()

        /** Subtitles stay at most [MAX_SUBTITLE_DEPTH_M] and at most half way from the screen to the viewer. */
        fun maxSubtitleDepthM(distanceM: Float): Float = min(MAX_SUBTITLE_DEPTH_M, distanceM / 2f)

        private fun finiteOr(v: Float, fallback: Float) = if (v.isFinite()) v else fallback
    }
}

/** The choice for one title/release ([XrTitleKey]); null = inherit the profile default. */
data class XrTitleOverride(
    val stereoMode: XrStereoMode? = null,
    val swapEyes: Boolean? = null,
    /** null = [XrProjectionMode.AUTO]. */
    val projection: XrProjectionMode? = null,
) {
    val isEmpty: Boolean get() = stereoMode == null && swapEyes == null && projection == null

    companion object {
        val NONE = XrTitleOverride()
    }
}

/** Where the effective stereo layout came from (for the menu and the log). */
enum class XrStereoSource { DEBUG, TITLE, PROFILE, DETECTION, NONE }

/** What the theater applies. [environment] is what is really shown ([XrViewResolver.environmentFor]). */
data class XrEffectiveView(
    val rig: ScreenRigSettings,
    val stereo: StereoLayout,
    val stereoSource: XrStereoSource,
    val subtitleDepthM: Float,
    val environment: XrEnvironmentMode,
    /** The profile's 2D-to-3D toggle; the theater applies it only while [stereo] is MONO. */
    val depth3d: Boolean = false,
    /** The depth model and the parallax scale (1 = comfort-limited) the theater applies while [depth3d]. */
    val depth3dModel: XrDepthModel = XrDepthModel.FP32,
    val depth3dStrength: Float = 1f,
    /** The profile's device stats toggle. */
    val deviceStats: Boolean = false,
    /** VR video around the viewer (null = the flat screen); [rig] then only carries the controls and subtitles. */
    val projection: VrProjection? = null,
    /** VR video that this headset cannot put around the viewer: a film on the flat screen, in this projection's shape. */
    val flatVr: VrProjection? = null,
    /** The light behind the screen as it is shown here (null = none, or not allowed here). */
    val glow: XrQuad.Glow? = null,
    /** The profile's depth strength for films with their own 3D; the theater applies it only to [real3d]. */
    val filmDepthStrength: Int = 0,
    val depth3dRuntime: DepthRuntime = DepthRuntime.CPU,
    /** The profile's picture sharpness; not for VR video. */
    val sharpness: Int = PictureSharpness.MIN,
) {
    /** A flat or curved screen with the film's own two views (not 2D to 3D, not VR video). */
    val real3d: Boolean get() = stereo.stereo && projection == null

    /** The fixed screen while a scene surrounds the viewer; null = the viewer's own screen. */
    val scene: EnvironmentSpec? get() = EnvironmentSpec.of(environment)
}

/**
 * Where the subtitles and device stats float in front of VR video (controls and menus: `VrPanelPlace`). The profile's
 * screen may be far away and huge, so of its settings only the recenter yaw is used here. Near enough not to sit behind
 * most of the picture's own objects, about 60 degrees wide (the 2D controls stay readable), a little low.
 */
object XrVrPanel {
    fun rig(yawDeg: Float): ScreenRigSettings =
        ScreenRigSettings(distanceM = 2f, widthM = 2.2f, heightM = 0f, tiltDeg = -5f, yawDeg = yawDeg, curvature = 0.5f).clamped()
}

object XrViewResolver {

    /**
     * Resolution order: [debug] (xrDebug `TheaterStereoOverride`) > [title] > [defaults] > [detected] (when the mode is
     * AUTO) > MONO. Swap eyes: [title] > [defaults], applied as a flip of the resolved layout (a detected RL layout
     * with swap on shows LR); it is ignored for MONO and for [debug], which carries its own order. Without [vrAround]
     * (no equirect layers) VR video is a film on the ordinary screen: its eyes are still found, nothing else is VR.
     * [multiview]: MV-HEVC or MVC, whose frames alternate the eyes only if the track could be rewritten, and detection
     * knows that; so [XrStereoMode.FRAME_SEQUENTIAL] means the same as AUTO there.
     */
    fun resolve(
        defaults: XrViewSettings,
        title: XrTitleOverride = XrTitleOverride.NONE,
        detected: StereoLayout? = null,
        debug: StereoLayout? = null,
        yawDeg: Float = 0f,
        detectedProjection: VrProjection? = null,
        frameAspect: Float = 0f,
        unavailable: Set<XrEnvironmentMode> = emptySet(),
        vrAround: Boolean = true,
        multiview: Boolean = false,
    ): XrEffectiveView {
        val d = defaults.clamped()
        val wanted = projectionFor(title, detectedProjection)
        val vr = wanted.takeIf { vrAround }
        val environment = environmentFor(d.environment, vr, unavailable)
        val scene = EnvironmentSpec.of(environment)
        // Detection that took the frame for a flat 2D video says nothing about its eyes once the user names a projection.
        val auto = if (wanted != null && detectedProjection == null && detected?.stereo == false) {
            StereoLayout(StereoLayoutMapping.guessVrPacking(wanted, frameAspect))
        } else {
            detected
        }
        val (stereo, source) = stereoFor(d, title, auto, debug, multiview)
        val rig = if (vr != null) XrVrPanel.rig(yawDeg) else scene?.rig(yawDeg) ?: d.toRig(yawDeg)
        val subtitleDepthM = if (scene != null) d.subtitleDepthM * subtitleDepthScale(d, scene) else d.subtitleDepthM
        return XrEffectiveView(rig, stereo, source, subtitleDepthM, environment, d.depth3d && vr == null, d.depth3dModel,
            DepthStrength.gain(d.depth3dStrength), d.deviceStats, vr, wanted.takeIf { vr == null },
            TheaterGlow.forFilm(d.glow, d.glowBrightnessPct, environment, vr != null), d.filmDepthStrength, d.depth3dRuntime,
            if (vr == null) d.sharpness else PictureSharpness.MIN)
    }

    /** VR video replaces the surroundings; what this device or APK cannot show is black. */
    fun environmentFor(chosen: XrEnvironmentMode, vr: VrProjection?, unavailable: Set<XrEnvironmentMode>): XrEnvironmentMode =
        if (vr != null || chosen in unavailable) XrEnvironmentMode.BLACK else chosen

    /**
     * The stored subtitle depth belongs to the viewer's own screen distance; in a scene the same share of the way to
     * the (often much farther) screen is used, so it looks alike.
     */
    fun subtitleDepthScale(settings: XrViewSettings, scene: EnvironmentSpec): Float = scene.distanceM / settings.distanceM

    /** This title's choice, else the detected projection; null = flat. */
    fun projectionFor(title: XrTitleOverride, detected: VrProjection?): VrProjection? =
        when (val mode = title.projection ?: XrProjectionMode.AUTO) {
            XrProjectionMode.AUTO -> detected
            else -> mode.vr
        }

    fun stereoFor(
        defaults: XrViewSettings,
        title: XrTitleOverride,
        detected: StereoLayout?,
        debug: StereoLayout?,
        multiview: Boolean = false,
    ): Pair<StereoLayout, XrStereoSource> {
        if (debug != null) return debug to XrStereoSource.DEBUG
        val mode = title.stereoMode ?: defaults.stereoMode
        val packing = mode.packing.takeUnless { multiview && mode == XrStereoMode.FRAME_SEQUENTIAL }
        val (base, source) = when {
            packing != null -> StereoLayout(packing) to (if (title.stereoMode != null) XrStereoSource.TITLE else XrStereoSource.PROFILE)
            detected != null -> detected to XrStereoSource.DETECTION
            else -> StereoLayout.MONO to XrStereoSource.NONE
        }
        if (!base.stereo) return StereoLayout.MONO to source
        val swap = title.swapEyes ?: defaults.swapEyes
        return base.copy(swapEyes = base.swapEyes != swap) to source
    }
}
