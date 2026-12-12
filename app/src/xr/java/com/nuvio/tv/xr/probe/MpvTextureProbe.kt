package com.nuvio.tv.xr.probe

import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.diag.ProbeStatus
import com.nuvio.xr.runtime.diag.VideoLatchStats
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import `is`.xyz.mpv.MPV
import kotlinx.coroutines.delay

/**
 * Probe c (PROBE-ONLY, "dragons"): the app's libmpv binding (`is.xyz.mpv.MPV`, same options as NuvioMpvSurfaceView:
 * vo=gpu, gpu-context=android, opengl-es) attached to an external texture's Surface instead of a SurfaceView. Records
 * the outcome only: whether frames reach the texture, mpv's own counters, errors. mpv stays unsupported in VR.
 */
class MpvTextureProbe(host: ProbeHost) : BaseImmersiveProbe(host, "c", "mpv → SurfaceTexture → quad (dragons)") {

    private var mpv: MPV? = null

    override suspend fun run(): String {
        val url = host.request.url ?: XrProbes.DEFAULT_1080P_H264
        val seconds = host.request.durationS ?: 12
        val texture = createTexture(1920, 1080) ?: run {
            recorder.check("external texture", ProbeStatus.FAIL, "texture not created")
            return "no external texture"
        }
        session.setQuad(XrQuad(
            QUAD_ID, Pose(Vec3(0f, 0f, -2.5f)), 2.4f, 1.35f, XrQuad.Content.EXTERNAL_TEXTURE, texture.id,
            contentWidthPx = 1920, contentHeightPx = 1080, layerFilter = contentFilter,
        ))
        val startNs = System.nanoTime()
        val stats = VideoLatchStats(startNs)
        session.frameListener = XrImmersiveSession.FrameListener { frame ->
            frame.latches.forEach { l ->
                if (l.textureId == texture.id) stats.onLatch(l.timestampNs, l.arrivalNs, l.latchNs, l.displayNs, l.framesConsumed)
            }
        }
        val instance = try {
            MPV(host.activity.applicationContext).also { mpv = it }
        } catch (error: Throwable) {
            recorder.check("mpv init", ProbeStatus.FAIL, "${error.javaClass.simpleName}: ${error.message}")
            return "mpv init failed: ${error.javaClass.simpleName}"
        }
        recorder.check("mpv init", ProbeStatus.PASS, "libmpv created")
        val options = linkedMapOf(
            "vo" to "gpu", "gpu-context" to "android", "opengl-es" to "yes", "hwdec" to "mediacodec-copy",
            "ao" to "audiotrack,opensles", "keep-open" to "yes",
        )
        val optionResults = options.mapValues { (k, v) -> instance.setOptionString(k, v) }
        recorder.metric("optionResults", optionResults)
        instance.attachSurface(texture.surface)
        instance.setOptionString("force-window", "yes")
        instance.setPropertyString("android-surface-size", "1920x1080")
        val load = instance.command("loadfile", url)
        instance.setPropertyBoolean("pause", false)
        recorder.event("loadfile", "$url -> $load")

        val samples = ArrayList<Map<String, Any?>>()
        repeat(seconds) {
            delay(1_000)
            samples += linkedMapOf(
                "tMs" to recorder.elapsedMs(),
                "timePos" to runCatching { instance.getPropertyDouble("time-pos") }.getOrNull(),
                "framesLatched" to texture.framesLatched,
                "frameDrops" to runCatching { instance.getPropertyInt("frame-drop-count") }.getOrNull(),
                "decoderDrops" to runCatching { instance.getPropertyInt("decoder-frame-drop-count") }.getOrNull(),
            )
        }
        val props = linkedMapOf<String, Any?>()
        for (key in listOf("hwdec-current", "video-codec", "width", "height", "container-fps", "estimated-vf-fps",
                "current-vo", "vo-configured", "frame-drop-count", "decoder-frame-drop-count", "time-pos")) {
            props[key] = runCatching { instance.getPropertyString(key) }.getOrNull()
        }
        session.frameListener = null
        recorder.metric("layers", layerMetrics())
        cleanup()
        val s = stats.summary()
        recorder.metric("mpv", props)
        recorder.metric("samples", samples)
        recorder.metric("texture", stats.summaryMap())
        val frames = s.framesShown
        recorder.check("frames reach the texture", frames > 0,
            "frames shown $frames, shown fps ${s.shownFps?.let { "%.1f".format(it) }}, vo=${props["current-vo"]}, hwdec=${props["hwdec-current"]}")
        recorder.needsUser("Probe c (if frames > 0): the test video appears on the quad (mpv path, dragons).")
        session.removeQuad(QUAD_ID)
        return "mpv: $frames frames shown (${s.shownFps?.let { "%.1f".format(it) } ?: "-"} fps), vo=${props["current-vo"]}, hwdec=${props["hwdec-current"]}"
    }

    override fun cleanup() {
        val instance = mpv ?: return
        mpv = null
        runCatching {
            instance.setPropertyString("vo", "null")
            instance.setPropertyString("force-window", "no")
            instance.detachSurface()
            instance.close()
        }.onFailure { recorder.error("mpv cleanup: ${it.message}") }
    }

    private companion object {
        const val QUAD_ID = 10
    }
}
