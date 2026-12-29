package com.nuvio.tv.xr.theater

import androidx.media3.common.Format
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.xr.XrLogHash
import com.nuvio.tv.xr.detect.DetectedFormat
import com.nuvio.tv.xr.detect.DetectionInput
import com.nuvio.tv.xr.detect.FormatDetector
import com.nuvio.tv.xr.detect.Media3DetectionAdapter
import com.nuvio.tv.xr.detect.StereoLayoutMapping
import com.nuvio.tv.xr.view.XrTitleKey
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection

/**
 * The stereo layout of a stream from all that decides it: the [FormatDetector]'s input, and what only the video track's
 * format tells. A film opened in the theater is asked about first with its names and size only, and its format (the frame
 * rate, whether the track was rewritten) comes later, so each of them counts as news. Pure.
 */
internal class StereoDecision {
    data class Stream(
        val input: DetectionInput,
        /** Of the container; not above 0 = not known (yet). */
        val frameRate: Float,
        /** The track carries both views as alternating frames ([com.nuvio.tv.xr.mvstereo.MvStereoInfo]). */
        val rewritten: Boolean = false,
        /** 2D after sustained overload ([com.nuvio.tv.xr.mvstereo.MvBaseOnly]). */
        val baseViewOnly: Boolean = false,
    )

    /** [alternates]: the file itself alternates the eyes ([com.nuvio.tv.xr.mvstereo.NativeFrameSequential]). */
    data class Answer(val format: DetectedFormat, val layout: StereoLayout, val alternates: Boolean)

    private var last: Stream? = null

    /** Null: nothing new since the last call. */
    fun update(stream: Stream): Answer? {
        if (stream == last) return null
        last = stream
        val format = FormatDetector.detect(stream.input)
        val alternates = !stream.rewritten &&
            com.nuvio.tv.xr.mvstereo.NativeFrameSequential.qualifies(format.layout, format.hints, stream.frameRate)
        val layout = if (alternates) StereoLayout(StereoPacking.FRAME_SEQUENTIAL)
            else StereoLayoutMapping.toRuntime(format, frameSequential = stream.rewritten && !stream.baseViewOnly)
        return Answer(format, layout, alternates)
    }

    fun reset() {
        last = null
    }
}

/**
 * Runs [FormatDetector] on the stream the theater shows and hands the mapped layout to [onLayout] (the debug
 * [TheaterStereoOverride] still wins there).
 *
 * Inputs, read on the main thread whenever [refresh] runs: the video `Format` (ExoPlayer's `onVideoInputFormatChanged`,
 * else `exoPlayer.videoFormat`) and the names of the attached [PlayerViewModel]. [refresh] is cheap and idempotent: it
 * re-detects only when what [StereoDecision] looks at differs from the last run, so [TheaterVideo] calls it on every
 * player `uiState` emission and video format change. Nothing runs before the first video format is known. Each distinct result
 * is logged once, tag `[detect]`.
 *
 * Every [refresh] also reports the stream's [XrTitleKey] to [onTitle], so the view settings load that title's override;
 * [detach] reports null.
 */
class TheaterStereoDetection(
    private val onTitle: (String?) -> Unit = {},
    private val onLayout: (Detected) -> Unit,
) {
    /**
     * [layout]: mapped runtime layout; [format]: detected stream layout (the menu names MV-HEVC / MVC); [projection]:
     * null = flat; [frameAspect]: width / height of the frame, 0 = unknown.
     */
    data class Detected(
        val layout: StereoLayout,
        val format: com.nuvio.tv.xr.detect.StereoLayout,
        val projection: VrProjection?,
        val frameAspect: Float,
    )

    private var viewModel: PlayerViewModel? = null
    private val decision = StereoDecision()
    private var lastAnswer: StereoDecision.Answer? = null
    private var lastTitleParts: List<String?>? = null
    private var titleKey: String? = null

    fun attach(viewModel: PlayerViewModel) {
        this.viewModel = viewModel
        decision.reset()
        lastTitleParts = null
    }

    fun detach() {
        com.nuvio.tv.xr.mvstereo.NativeFrameSequential.detected = false
        viewModel = null
        decision.reset()
        lastTitleParts = null
        titleKey = null
        onTitle(null)
    }

    /** Main thread. [format]: the new video format when the caller has it (a listener), else the player's current one. */
    fun refresh(format: Format? = null) {
        val vm = viewModel ?: return
        val exo = vm.exoPlayer
        val state = vm.uiState.value
        val controller = vm.controller
        runCatching {
            val parts = listOf(controller.contentId, controller.currentVideoId, controller.currentFilename, controller.currentStreamUrl)
            if (parts != lastTitleParts) {
                lastTitleParts = parts
                titleKey = XrTitleKey.of(parts[0], parts[1], parts[2], parts[3])
                onTitle(titleKey)
            }
        }
        val input = runCatching {
            Media3DetectionAdapter.inputFrom(
                format = if (exo != null) format ?: exo.videoFormat else null,
                fallbackWidth = controller.currentVideoWidth,
                fallbackHeight = controller.currentVideoHeight,
                filename = controller.currentFilename,
                streamName = state.currentStreamName,
                streamDescription = controller.currentStreamDescription ?: state.currentStreamDescription,
                title = state.title,
            )
        }.getOrNull() ?: return
        // MV-HEVC / MVC play in stereo only when the track was rewritten (else the base view in 2D).
        val currentFormat = if (exo != null) format ?: exo.videoFormat else null
        val stream = StereoDecision.Stream(input, currentFormat?.frameRate ?: -1f,
            rewritten = com.nuvio.tv.xr.mvstereo.MvStereoInfo.from(currentFormat) != null,
            baseViewOnly = com.nuvio.tv.xr.mvstereo.MvBaseOnly.active)
        val answer = runCatching { decision.update(stream) }
            .onFailure { XrLog.w(COMPONENT, "detection failed; staying 2D", throwable = it) }
            .getOrNull() ?: return
        val result = answer.format
        val mapped = answer.layout
        com.nuvio.tv.xr.mvstereo.NativeFrameSequential.detected = answer.alternates
        if (answer != lastAnswer) {
            lastAnswer = answer
            XrLog.i(COMPONENT, "stereo format", "layout" to result.layout, "projection" to result.projection,
                "confidence" to result.confidence, "source" to result.source, "layoutSource" to result.layoutSource,
                "projectionSource" to result.projectionSource, "eyes" to result.eyeOrder,
                "mapped" to "${mapped.packing}${if (mapped.swapEyes) "+swap" else ""}",
                "video" to "${input.metadata?.width}x${input.metadata?.height}",
                "stereoMode" to input.metadata?.stereoMode, "fps" to stream.frameRate.takeIf { it > 0f }, "title" to titleKey?.let { XrLogHash.of(it, 6) },
                // The file's name is private; debug builds only.
                "file" to if (XrDiag.verbose) input.names.firstOrNull()?.text else "hidden",
                "hints" to result.hints.takeIf { it.isNotEmpty() }, "conflicts" to result.conflicts.takeIf { it.isNotEmpty() })
        }
        val w = input.metadata?.width ?: 0
        val h = input.metadata?.height ?: 0
        onLayout(Detected(mapped, result.layout, StereoLayoutMapping.toVrProjection(result.projection), if (w > 0 && h > 0) w.toFloat() / h else 0f))
    }

    private companion object {
        const val COMPONENT = "detect"
    }
}
