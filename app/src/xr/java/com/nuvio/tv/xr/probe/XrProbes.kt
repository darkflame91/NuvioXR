package com.nuvio.tv.xr.probe

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.xr.XrPlayerActivity
import com.nuvio.xr.runtime.FoveationConfig
import com.nuvio.xr.runtime.LatchPacer
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrEnvironment
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.color.XrColorSpace
import com.nuvio.xr.runtime.color.XrToneMapping
import com.nuvio.xr.runtime.math.ScreenRigSettings

/**
 * Registry of the P0.6 feasibility probes (PROBE-ONLY scaffolding; the reusable parts live in :xr-runtime).
 *
 * Probes a–e and s (P2.1 soak) run inside [XrPlayerActivity] (immersive), started with extra `probe=<id>`; f and g are separate
 * activities owned by P0.6f-g, looked up by class name and skipped when absent. [com.nuvio.tv.xr.XrDiagnosticsActivity]
 * lists all of them and forwards `--es probe <id>` from adb. Results: `xr-diag/probe-<id>-<runId>.json`,
 * `probe-<id>-latest.json` and the index `probes-latest.json` (XrDiag.writeProbeReport), pulled by
 * `xr-scripts/device.sh pull-logs`.
 *
 * Probes only run in debug builds ([enabled]): XrPlayerActivity is exported, and a probe plays arbitrary URLs.
 */
object XrProbes {
    const val EXTRA_PROBE = "probe"
    const val EXTRA_URL = "url"
    const val EXTRA_RUN_ID = "runId"
    /** Optional override of a probe's main measuring window (seconds). */
    const val EXTRA_DURATION_S = "durationS"
    /**
     * A/B switch (P2.0): `layers` (default: compositor quad layers) or `projection` (P0.6 path, quads drawn into the
     * projection layer). E.g. `device.sh probe b -- --es render projection`.
     */
    const val EXTRA_RENDER = "render"
    /** Compositor-layer filter for the probe's content quads: `none` / `ss` (default) / `sharpen` / `both`. */
    const val EXTRA_LAYER_FILTER = "layerFilter"
    /**
     * P2.1 render-core switches for any immersive launch (debug builds): eye-buffer foveation
     * `off|low|medium|high[,dynamic][,video]` (default off), `--ez multiview false` (default true: GL_OVR_multiview2
     * where supported), environment `black|passthrough` (default black).
     */
    const val EXTRA_FOVEATION = "foveation"
    const val EXTRA_MULTIVIEW = "multiview"
    const val EXTRA_ENVIRONMENT = "environment"
    /**
     * P2.0a A/B switch for the compositor-layer path: `--ez edgeAa false` removes the transparent border around each
     * layer's content (jagged quad edges as before P2.0a); default true (smooth edges).
     */
    const val EXTRA_EDGE_AA = "edgeAa"

    /**
     * P2.2 HDR -> SDR A/B switches (debug builds, any immersive launch): `--es toneMap off|clip|bt2390|hable` (default
     * bt2390), `--ef toneMapPeakNits N` (HDR nits that land on display white, default 203), `--es gamutMap
     * clamp|soft|hard` (default soft), `--es yuv auto|implicit|ext` (default auto: GL_EXT_YUV_target for HDR),
     * `--es colorSpace default|rec709|rec2020|unmanaged|quest|p3` (XR_FB_color_space; default: no call), and for the
     * video probes `--es latch video|immediate` (latch pacing, default video).
     */
    const val EXTRA_TONE_MAP = "toneMap"
    const val EXTRA_TONE_MAP_PEAK = "toneMapPeakNits"
    const val EXTRA_GAMUT_MAP = "gamutMap"
    const val EXTRA_YUV = "yuv"
    const val EXTRA_COLOR_SPACE = "colorSpace"
    const val EXTRA_LATCH = "latch"

    /**
     * P2.3 screen rig (debug builds; probes b, d, r): `--ef screenDistance M`, `--ef screenWidth M` or
     * `--ef screenDiagonal M` (along the surface), `--ef screenHeight M` (pivot above eye level), `--ef screenTilt DEG`
     * (orbit up), `--ef screenYaw DEG` (orbit left), `--ef screenCurve 0..1` (distance / radius; 1 = centred cylinder).
     * Probe r: `--ez screenAnim false` stops the stepping of curvature and tilt during its controller phase.
     */
    const val EXTRA_SCREEN_DISTANCE = "screenDistance"
    const val EXTRA_SCREEN_WIDTH = "screenWidth"
    const val EXTRA_SCREEN_DIAGONAL = "screenDiagonal"
    const val EXTRA_SCREEN_HEIGHT = "screenHeight"
    const val EXTRA_SCREEN_TILT = "screenTilt"
    const val EXTRA_SCREEN_YAW = "screenYaw"
    const val EXTRA_SCREEN_CURVE = "screenCurve"
    const val EXTRA_SCREEN_ANIM = "screenAnim"

    /** Local test media server, reached through `adb reverse tcp:8765` (TESTING.md §2–3). */
    const val MEDIA_BASE = "http://127.0.0.1:8765"
    const val DEFAULT_1080P_H264 = "$MEDIA_BASE/2d/ref_1080p_h264_sdr_30fps.mp4"
    const val DEFAULT_2160P_HEVC = "$MEDIA_BASE/2d/ref_2160p_hevc_sdr_30fps.mp4"

    enum class Kind { IMMERSIVE, ACTIVITY }

    data class Info(val id: String, val title: String, val kind: Kind, val className: String)

    private val immersiveClass: String = XrPlayerActivity::class.java.name

    val ALL: List<Info> = listOf(
        Info("a", "OpenXR loop: test quad, frame timing, refresh rates, passthrough", Kind.IMMERSIVE, immersiveClass),
        Info("b", "ExoPlayer → SurfaceTexture → quad (1080p H.264, 4K HEVC)", Kind.IMMERSIVE, immersiveClass),
        Info("c", "mpv → SurfaceTexture → quad (dragons, outcome only)", Kind.IMMERSIVE, immersiveClass),
        Info("d", "Compose panel via VirtualDisplay + Presentation, ray → MotionEvent", Kind.IMMERSIVE, immersiveClass),
        Info("e", "Hybrid switch MainActivity ↔ XrPlayerActivity with a live player", Kind.IMMERSIVE, immersiveClass),
        Info("f", "2D-window controller input events", Kind.ACTIVITY, "com.nuvio.tv.xr.probe.input.XrInputProbeActivity"),
        Info("g", "Decoder capabilities for 3D", Kind.ACTIVITY, "com.nuvio.tv.xr.probe.decode.XrDecodeProbeActivity"),
        Info("r", "Screen rig: video, subtitle and panel layers on a flat/curved screen, stepped tilt/curve (P2.3)", Kind.IMMERSIVE, immersiveClass),
        Info("s", "Render-core soak: static scene, leaks, sleep/wake, focus, recenter (P2.1)", Kind.IMMERSIVE, immersiveClass),
    )

    /** Upstream's debug build type is not debuggable here, so check the build type rather than FLAG_DEBUGGABLE. */
    val enabled: Boolean get() = BuildConfig.BUILD_TYPE == "debug"

    fun info(id: String?): Info? = ALL.firstOrNull { it.id == id?.trim()?.lowercase() }

    /** True when the probe's activity is part of this build (f/g may not exist yet). */
    fun isAvailable(context: Context, info: Info): Boolean = runCatching {
        val cls = Class.forName(info.className)
        Activity::class.java.isAssignableFrom(cls) &&
            context.packageManager.getActivityInfo(ComponentName(context, info.className), 0) != null
    }.getOrDefault(false)

    /** Intent that starts probe [id], or null if unknown/unavailable/disabled. */
    fun launchIntent(context: Context, id: String, runId: String?, url: String?, durationS: Int?): Intent? {
        if (!enabled) return null
        val info = info(id) ?: return null
        if (!isAvailable(context, info)) {
            XrLog.w(COMPONENT, "probe activity not in this build; skipped", "probe" to id, "class" to info.className)
            return null
        }
        return Intent().setClassName(context, info.className).apply {
            putExtra(EXTRA_PROBE, info.id)
            runId?.let { putExtra(EXTRA_RUN_ID, it) }
            url?.let { putExtra(EXTRA_URL, it) }
            durationS?.let { putExtra(EXTRA_DURATION_S, it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Probe requested from an XrPlayerActivity intent (a–e, s), or null. */
    fun immersiveRequest(intent: Intent?): Request? {
        if (intent == null || !enabled) return null
        val info = info(intent.getStringExtra(EXTRA_PROBE)) ?: return null
        if (info.kind != Kind.IMMERSIVE) return null
        return Request(
            id = info.id,
            runId = intent.getStringExtra(EXTRA_RUN_ID)?.takeIf { it.isNotBlank() } ?: newRunId(),
            url = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() },
            durationS = intent.getIntExtra(EXTRA_DURATION_S, 0).takeIf { it > 0 },
            renderPath = renderPath(intent),
            layerFilter = XrQuad.LayerFilter.parse(intent.getStringExtra(EXTRA_LAYER_FILTER)),
            latch = LatchPacer.Pacing.parse(intent.getStringExtra(EXTRA_LATCH)),
            screenRig = screenRig(intent),
            screenAnim = intent.getBooleanExtra(EXTRA_SCREEN_ANIM, true),
        )
    }

    /** Rig settings from the P2.3 screen extras over [base] (clamped), or null when none is present. */
    fun screenRig(intent: Intent, base: ScreenRigSettings = ScreenRigSettings.DEFAULT): ScreenRigSettings? {
        fun float(key: String): Float? = if (!intent.hasExtra(key)) null else
            intent.getFloatExtra(key, Float.NaN).takeIf { it.isFinite() }
                ?: intent.getIntExtra(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.toFloat()
                ?: intent.getStringExtra(key)?.toFloatOrNull()
        val keys = listOf(EXTRA_SCREEN_DISTANCE, EXTRA_SCREEN_WIDTH, EXTRA_SCREEN_DIAGONAL, EXTRA_SCREEN_HEIGHT,
            EXTRA_SCREEN_TILT, EXTRA_SCREEN_YAW, EXTRA_SCREEN_CURVE)
        if (keys.none(intent::hasExtra)) return null
        var s = base
        float(EXTRA_SCREEN_DISTANCE)?.let { s = s.copy(distanceM = it) }
        float(EXTRA_SCREEN_WIDTH)?.let { s = s.copy(widthM = it) }
        float(EXTRA_SCREEN_DIAGONAL)?.let { s = s.withDiagonal(it) }
        float(EXTRA_SCREEN_HEIGHT)?.let { s = s.copy(heightM = it) }
        float(EXTRA_SCREEN_TILT)?.let { s = s.copy(tiltDeg = it) }
        float(EXTRA_SCREEN_YAW)?.let { s = s.copy(yawDeg = it) }
        float(EXTRA_SCREEN_CURVE)?.let { s = s.copy(curvature = it) }
        return s.clamped()
    }

    /** Render path requested by [EXTRA_RENDER] (debug builds only), or null (keep the session default). */
    fun renderPath(intent: Intent?): XrImmersiveSession.RenderPath? =
        if (intent == null || !enabled) null else XrImmersiveSession.RenderPath.parse(intent.getStringExtra(EXTRA_RENDER))

    /**
     * Applies [EXTRA_RENDER], [EXTRA_EDGE_AA], [EXTRA_FOVEATION], [EXTRA_MULTIVIEW], [EXTRA_ENVIRONMENT] and the P2.2
     * colour extras ([EXTRA_TONE_MAP], [EXTRA_TONE_MAP_PEAK], [EXTRA_GAMUT_MAP], [EXTRA_YUV], [EXTRA_COLOR_SPACE]) from [intent] to [session]
     * (debug builds only; before or after start). Returns what was applied, for the log.
     */
    fun applySessionOptions(intent: Intent?, session: XrImmersiveSession): Map<String, Any?> {
        if (intent == null || !enabled) return emptyMap()
        val applied = LinkedHashMap<String, Any?>()
        renderPath(intent)?.let { session.renderPath = it; applied["render"] = it }
        if (intent.hasExtra(EXTRA_EDGE_AA)) {
            val on = intent.getBooleanExtra(EXTRA_EDGE_AA, true)
            session.edgeAa = on
            applied["edgeAa"] = on
        }
        intent.getStringExtra(EXTRA_FOVEATION)?.let { spec ->
            val config = FoveationConfig.parse(spec)
            if (config == null) {
                XrLog.w(COMPONENT, "unknown foveation spec ignored", "foveation" to spec)
            } else {
                session.setFoveation(config)
                applied["foveation"] = config
            }
        }
        if (intent.hasExtra(EXTRA_MULTIVIEW)) {
            val on = intent.getBooleanExtra(EXTRA_MULTIVIEW, true)
            session.setMultiview(on)
            applied["multiview"] = on
        }
        // P7.1: `--es sceneQuality 2:0.8:3` = MSAA samples : scale of the recommended size : foveation level.
        intent.getStringExtra("sceneQuality")?.split(':')?.let { q ->
            val samples = q.getOrNull(0)?.toIntOrNull() ?: 4
            val scale = q.getOrNull(1)?.toFloatOrNull()?.coerceIn(0.3f, 1.5f) ?: 0.9f
            session.setSceneQuality(samples, scale, q.getOrNull(2)?.toIntOrNull() ?: 2)
            applied["sceneQuality"] = "$samples:$scale"
        }
        XrEnvironment.parse(intent.getStringExtra(EXTRA_ENVIRONMENT))?.let { session.setEnvironment(it); applied["environment"] = it }
        toneMapping(intent, session.toneMapping)?.let { session.toneMapping = it; applied["toneMapping"] = it.describe() }
        XrColorSpace.parse(intent.getStringExtra(EXTRA_COLOR_SPACE))?.let { session.colorSpace = it; applied["colorSpace"] = it }
        return applied
    }

    data class Request(
        val id: String,
        val runId: String,
        val url: String?,
        val durationS: Int?,
        val renderPath: XrImmersiveSession.RenderPath? = null,
        /** Null: each probe's default ([XrQuad.LayerFilter.SUPER_SAMPLING]). */
        val layerFilter: XrQuad.LayerFilter? = null,
        /** P2.2 latch pacing of the video probes' texture; null: [LatchPacer.Pacing.VIDEO]. */
        val latch: LatchPacer.Pacing? = null,
        /** P2.3 screen-rig extras; null: each probe's own placement. */
        val screenRig: ScreenRigSettings? = null,
        /** Probe r: step curvature and tilt during the controller phase. */
        val screenAnim: Boolean = true,
    ) {
        val contentFilter: XrQuad.LayerFilter get() = layerFilter ?: XrQuad.LayerFilter.SUPER_SAMPLING
    }

    /** [base] with the P2.2 tone-mapping extras of [intent] applied, or null if none is present. */
    fun toneMapping(intent: Intent, base: XrToneMapping): XrToneMapping? {
        var result = base
        XrToneMapping.parseOperator(intent.getStringExtra(EXTRA_TONE_MAP))?.let { result = result.copy(operator = it) }
        if (intent.hasExtra(EXTRA_TONE_MAP_PEAK)) {
            val peak = intent.getFloatExtra(EXTRA_TONE_MAP_PEAK, 0f).takeIf { it > 0f }
                ?: intent.getIntExtra(EXTRA_TONE_MAP_PEAK, 0).toFloat().takeIf { it > 0f }
            peak?.let { result = result.copy(targetPeakNits = it) }
        }
        XrToneMapping.parseGamut(intent.getStringExtra(EXTRA_GAMUT_MAP))?.let { result = result.copy(gamut = it) }
        XrToneMapping.parseYuv(intent.getStringExtra(EXTRA_YUV))?.let { result = result.copy(yuv = it) }
        return result.takeIf { it != base }
    }

    /**
     * Run id for a probe started without one (UI Run button, plain adb launch): UTC time to the millisecond. The probe
     * id is not repeated, since report names already carry it (`probe-<id>-<runId>.json`).
     */
    fun newRunId(): String = XrDiag.timestamp("yyyyMMdd-HHmmss-SSS")

    private const val COMPONENT = "probe"
}
