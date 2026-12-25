package com.nuvio.tv.xr.theater

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.ui.screens.player.PlayerRuntimeController
import com.nuvio.tv.ui.screens.player.PlayerSubtitleUtils
import com.nuvio.tv.ui.screens.player.SUBTITLE_BASE_TEXT_SP
import com.nuvio.tv.ui.screens.player.SubtitleMojibakeSanitizer
import com.nuvio.tv.ui.screens.player.SubtitleSdhFilter
import com.nuvio.tv.ui.screens.player.activeCueSignature
import com.nuvio.tv.ui.screens.player.collectActiveSidecarCues
import com.nuvio.tv.ui.screens.player.presentExoCues
import com.nuvio.tv.ui.screens.player.subtitleBottomPlacement

/**
 * HF15 (ARCHITECTURE-render-subtitles.md SU-4): which native cues the theater shows, from two sources that need no 2D
 * window: the player's own text output ([onEmbedded]) and the addon sidecar's cue list ([sidecar]). Pure state, no
 * views. While a sidecar is active upstream swallows the player's cues, so the player's last list is stale and is
 * dropped; after it the next list from the player counts.
 */
internal class TheaterCueSource {
    private var embedded: List<Cue> = emptyList()
    private var sidecar: List<Cue> = emptyList()
    private var sidecarActive = false

    /** Another player instance (or none): start from what it shows now. */
    fun onPlayer(currentCues: List<Cue>) {
        embedded = if (sidecarActive) emptyList() else currentCues
    }

    /**
     * Never dropped here: upstream lets none through while a sidecar is active, so this one belongs to an embedded track,
     * chosen since the last [onSidecar] (its line would otherwise be missing until the next one).
     */
    fun onEmbedded(cues: List<Cue>) {
        embedded = cues
    }

    fun onSidecar(active: Boolean, cues: List<Cue>) {
        if (active) embedded = emptyList()
        sidecarActive = active
        sidecar = if (active) cues else emptyList()
    }

    /** [styledShowing]: upstream's styled renderer shows the text now (drawn by the Compose layer), keep bitmaps. */
    fun cues(styledShowing: Boolean): List<Cue> {
        val all = if (sidecarActive) sidecar else embedded
        return if (styledShowing && all.any { it.text != null }) all.filter { it.text == null } else all
    }
}

/** Follows one ExoPlayer's text output and the controller's sidecar list; [poll] once per frame. Main thread only. */
@OptIn(UnstableApi::class)
internal class TheaterCueFeed {
    private val source = TheaterCueSource()
    private var player: ExoPlayer? = null
    private var sidecarSignature: Long? = null
    private var sidecarKey: Any? = null
    private var sidecarCues: List<Cue> = emptyList()
    private var nextSidecarMs = 0L

    private val listener = object : Player.Listener {
        override fun onCues(cueGroup: CueGroup) = source.onEmbedded(cueGroup.cues)
    }

    fun poll(controller: PlayerRuntimeController?, current: ExoPlayer?, nowMs: Long): List<Cue> {
        if (current !== player) {
            player?.removeListener(listener)
            player = current
            source.onPlayer(current?.currentCues?.cues.orEmpty())
            current?.addListener(listener)
        }
        val key = controller?.activeSidecarSubtitleKey
        if (controller == null || key == null || current == null) {
            sidecarSignature = null
            source.onSidecar(false, emptyList())
        } else if (nowMs >= nextSidecarMs || sidecarKey !== controller.sidecarTimedCues) {
            nextSidecarMs = nowMs + SIDECAR_POLL_MS
            sidecarKey = controller.sidecarTimedCues
            source.onSidecar(true, sidecarNow(controller, current))
        }
        return source.cues(styledShowing = controller != null && !controller.styledSubtitles.cues.value.isEmpty)
    }

    /** The same steps as upstream's `renderSidecarCuesAtCurrentPosition`, which can only write to the 2D window's view. */
    private fun sidecarNow(controller: PlayerRuntimeController, player: ExoPlayer): List<Cue> {
        val positionUs = (player.currentPosition.coerceAtLeast(0L) * 1_000L + controller.audioDelayUs.get() -
            controller.subtitleDelayUs.get()).coerceAtLeast(0L)
        val active = collectActiveSidecarCues(controller.sidecarTimedCues, positionUs)
        val stripSdh = controller.currentPlayerSettingsForReport.subtitleStyle.stripSdh
        val signature = activeCueSignature(active, stripSdh)
        if (signature != sidecarSignature) {
            sidecarSignature = signature
            val sanitized = active.map { SubtitleMojibakeSanitizer.sanitizeCue(it) }
            val filtered = if (stripSdh) SubtitleSdhFilter.filterCues(sanitized) else sanitized
            sidecarCues = PlayerSubtitleUtils.mergeOverlappingCues(filtered)
            controller.presentExoCues(sidecarCues)  // keeps the styled renderer's flow current without the 2D view
        }
        return sidecarCues
    }

    fun release() {
        player?.removeListener(listener)
        player = null
        sidecarSignature = null
        source.onSidecar(false, emptyList())
        source.onPlayer(emptyList())
    }

    private companion object {
        const val SIDECAR_POLL_MS = 50L
    }
}

/**
 * HF15: the theater's own Media3 `SubtitleView`, laid out and drawn by the subtitle panel. Same caption style as
 * upstream's `applySubtitleStyleIfNeeded`, text sized like a 1080p TV (HF6).
 */
@OptIn(UnstableApi::class)
internal class TheaterCueView(context: Context) : FrameLayout(context) {
    private val view = SubtitleView(context)
    private var shown: List<Cue> = emptyList()
    private var applied: Any? = null

    /** Cue lists set so far (diagnostics). */
    var changes = 0
        private set
    val cueCount: Int get() = shown.size

    init {
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** Returns true when the list changed. */
    fun show(cues: List<Cue>): Boolean {
        if (cues === shown || (cues.isEmpty() && shown.isEmpty())) return false
        shown = cues
        changes++
        view.setCues(cues)
        return true
    }

    /** Places the view on [rect] (panel pixels) and applies the style; acts only on a change. Once per frame. */
    fun configure(rect: TheaterSubtitlePlacement.PxRect, style: SubtitleStyleSettings, isAss: Boolean, liftPx: Float) {
        val w = (rect.right - rect.left).toInt()
        val h = (rect.bottom - rect.top).toInt()
        if (w <= 0 || h <= 0) return
        val key = listOf(rect, style, isAss, liftPx)
        if (key == applied) return
        applied = key
        val lp = view.layoutParams as LayoutParams
        if (lp.width != w || lp.height != h || lp.leftMargin != rect.left.toInt() || lp.topMargin != rect.top.toInt()) {
            view.layoutParams = LayoutParams(w, h).apply {
                leftMargin = rect.left.toInt()
                topMargin = rect.top.toInt()
            }
        }
        view.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX,
            TheaterSubtitlePlacement.tvTextSizePx(SUBTITLE_BASE_TEXT_SP, style.size, h))
        view.setApplyEmbeddedFontSizes(false)
        view.setStyle(CaptionStyleCompat(style.textColor, style.backgroundColor, Color.TRANSPARENT,
            if (style.outlineEnabled) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_NONE,
            style.outlineColor, if (style.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT))
        view.setApplyEmbeddedStyles(!isAss)
        val placement = subtitleBottomPlacement(h, style.verticalOffset, liftPx)
        view.setPadding(0, 0, 0, placement.paddingPx)
        view.setBottomPaddingFraction(placement.fraction)
    }
}
