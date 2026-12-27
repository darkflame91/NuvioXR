package com.nuvio.tv.xr.stats

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.xr.player.XrHmdMenu
import com.nuvio.tv.xr.theater.TheaterQuad
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.depth.DepthLiveStats
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.UvRect

/**
 * HF20: live device stats in the top-left corner of the theater screen (HMD menu "Device stats";
 * ARCHITECTURE.md §8 "Device stats"). Mono layer on the screen rig in front of the controls; it has no window, so
 * it can take neither focus nor pointer input.
 *
 * Off: no thread, texture, layer or runtime metrics. On: one sample a second on a background-priority thread, drawn
 * with a software canvas straight into the layer's texture, and only when the text changed (the layer is copied once
 * per drawn picture, never per frame). A session without frames is not sampled. While a menu of the player is open the
 * layer is hidden ([setCovered]); it stays above the view-settings menu, which leaves room for it.
 *
 * Main thread only, except where noted.
 */
internal class TheaterStatsOverlay(
    private val context: Context,
    private val session: XrImmersiveSession,
    /** BL52: the 2D to 3D worker's numbers, null while it is off; read on the overlay's own thread. */
    private val depth: () -> DepthLiveStats.Snapshot?,
    /** [ActiveEffects] for the picture now; read on the main thread. */
    private val effects: () -> List<StatText>,
    private val viewModel: () -> PlayerViewModel?,
) {
    private val main = Handler(Looper.getMainLooper())
    private var run: Run? = null
    private var rig: ScreenRig? = null
    private var active = false
    private var shiftM = 0f  // P3.6
    private var covered = false
    private var closed = false

    /** Follows the view setting; off releases everything. */
    fun setEnabled(on: Boolean) {
        if (closed || on == (run != null)) return
        XrLog.i(COMPONENT, "overlay", "on" to on)
        if (on) {
            run = Run().also { it.start() }
        } else {
            run?.stop()
            run = null
        }
    }

    fun setRig(rig: ScreenRig) {
        this.rig = rig
        run?.pushLayer()
    }

    /** P3.6 (D123): the box comes nearer with the frame of a deeper 3D film ([XrQuad.eyeShiftM]). */
    fun setShift(eyeShiftM: Float) {
        if (shiftM == eyeShiftM) return
        shiftM = eyeShiftM
        run?.pushLayer()
    }

    /** The session shows frames. */
    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        run?.resumeOrPause()
    }

    /** One of the player's menus is open: the box would lie over it, so only the layer goes; the sampling goes on. */
    fun setCovered(value: Boolean) {
        if (covered == value) return
        covered = value
        run?.pushLayer()
    }

    fun close() {
        setEnabled(false)
        closed = true
    }

    /** One "on" period: its thread and texture end with it. */
    private inner class Run {
        private val thread = HandlerThread("NuvioXR-stats", Process.THREAD_PRIORITY_BACKGROUND)
        private lateinit var worker: Handler
        @Volatile private var stopped = false
        @Volatile private var texture: XrExternalTexture? = null
        private var drawn = false  // main

        // Worker thread.
        private lateinit var sampler: DeviceStatsSampler
        private val needed = NeededRate()
        private val drops = RecentDrops()
        private val losses = RecentDrops()
        private val log = StatsLog()
        private val painter = StatsPainter()
        private var shown: List<List<StatText>>? = null
        private var shownWithMenu = false
        private var ticking = false

        fun start() {
            thread.start()
            worker = Handler(thread.looper)
            worker.post { sampler = DeviceStatsSampler(context, session) }
            session.createExternalTexture(StatsPainter.WIDTH, StatsPainter.HEIGHT) { tex ->
                if (stopped) {
                    session.releaseExternalTexture(tex)
                } else {
                    texture = tex
                    resumeOrPause()
                }
            }
        }

        fun resumeOrPause() {
            val on = active && texture != null
            worker.post {
                if (stopped || on == ticking) return@post
                ticking = on
                worker.removeCallbacks(tick)
                if (on) {
                    sampler.restart()
                    needed.reset()
                    worker.postDelayed(tick, PERIOD_MS)
                } else {
                    sampler.pause()
                }
            }
        }

        fun stop() {
            stopped = true
            session.removeQuad(QUAD.id)
            worker.removeCallbacksAndMessages(null)
            // Last on the worker, so nothing draws into the texture while it is released.
            worker.post {
                if (::sampler.isInitialized) sampler.close()
                texture?.let { session.releaseExternalTexture(it) }
                thread.quitSafely()
            }
        }

        /** The player may only be read on the main thread; the rest of the sample runs on the worker. */
        private val tick = object : Runnable {
            override fun run() {
                if (stopped || !ticking) return
                worker.postAtTime(this, SystemClock.uptimeMillis() + PERIOD_MS)
                main.post {
                    if (stopped) return@post
                    val player = readPlayer(viewModel())
                    val active = effects()
                    val menuOpen = XrHmdMenu.isOpen
                    worker.post { if (!stopped && ticking) sample(player, active, menuOpen) }
                }
            }
        }

        private fun sample(p: PlayerNow, active: List<StatText>, menuOpen: Boolean) {
            sampler.sample()
            val s = sampler.stats
            applyPlayer(s, p)
            s.depth = depth()
            s.effects = active
            log.add(s)
            if (log.samples >= LOG_EVERY) XrLog.i(COMPONENT, "sample", *log.take(s))
            val lines = StatFormat.lines(s)
            if (lines == shown && menuOpen == shownWithMenu) return
            val surface = texture?.surface ?: return
            try {
                val canvas = surface.lockCanvas(null)
                try {
                    painter.draw(canvas, lines, menuOpen)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                shown = lines
                shownWithMenu = menuOpen
            } catch (e: RuntimeException) {  // the session ended and released the surface
                if (!stopped) XrLog.w(COMPONENT, "draw failed", throwable = e)
                return
            }
            if (!layerRequested) {
                layerRequested = true
                main.post {
                    drawn = true
                    pushLayer()
                }
            }
        }

        private var layerRequested = false  // worker

        private fun applyPlayer(s: DeviceStats, p: PlayerNow) {
            val stats = XrPlaybackStats
            s.playing = p.playing
            s.video = p.video
            s.bufferedMs = if (stats.active && stats.bufferedMs >= 0) stats.bufferedMs else p.bufferedMs
            s.linkBps = if (stats.active && stats.bandwidthBps > 0) stats.bandwidthBps.toFloat() else Float.NaN
            s.decodedFps = if (stats.active && stats.decodedFps >= 0f) stats.decodedFps else Float.NaN
            s.neededFps = if (stats.active && stats.neededFps > 0f) stats.neededFps else Float.NaN
            s.droppedTotal = if (stats.active) stats.droppedFrames else -1
            s.droppedRecent = drops.add(s.droppedTotal)
            s.lostTotal = if (stats.active) stats.lostPictures else -1
            s.lostRecent = losses.add(s.lostTotal)
            s.unevenPct = if (stats.active && stats.unevenPct >= 0f) stats.unevenPct else Float.NaN
            s.stalls = if (stats.active) stats.rebufferCount else -1
            s.rewriteMs = if (stats.active && stats.loaderMsPerAu >= 0f) stats.loaderMsPerAu else Float.NaN
            val measured = needed.add(sampler.receivedBytes, p.bufferEndMs)
            s.neededSource = when {
                !p.fileBps.isNaN() -> DeviceStats.NeededSource.FILE
                !p.declaredBps.isNaN() -> DeviceStats.NeededSource.DECLARED
                !measured.isNaN() -> DeviceStats.NeededSource.MEASURED
                else -> DeviceStats.NeededSource.NONE
            }
            s.neededBps = when (s.neededSource) {
                DeviceStats.NeededSource.FILE -> p.fileBps
                DeviceStats.NeededSource.DECLARED -> p.declaredBps
                else -> measured
            }
        }

        fun pushLayer() {
            val tex = texture ?: return
            val r = rig ?: return
            if (stopped || !drawn) return
            session.setQuad(
                XrQuad(QUAD.id, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, tex.id, zOrder = QUAD.z, visible = !covered,
                    contentWidthPx = StatsPainter.WIDTH, contentHeightPx = StatsPainter.HEIGHT, eyeShiftM = shiftM,
                    layerFilter = XrQuad.LayerFilter.NONE, textureAlpha = true)  // super sampling costs GPU every frame
                    .onSurface(r.surface(StatsPlacement.rect(r.settings.aspect), RAISE_M)),
            )
        }
    }

    private class PlayerNow(
        val playing: Boolean = false,
        val video: String = "",
        val bufferedMs: Long = DeviceStats.UNKNOWN,
        val bufferEndMs: Long = -1L,
        val fileBps: Float = Float.NaN,
        val declaredBps: Float = Float.NaN,
    )

    @OptIn(UnstableApi::class)
    private fun readPlayer(vm: PlayerViewModel?): PlayerNow {
        val player = vm?.exoPlayer ?: return NOTHING
        val format = player.videoFormat
        val audio = player.audioFormat
        val video = if (format == null) "" else buildString {
            append(StatFormat.codecName(format.sampleMimeType)).append(' ').append(format.width).append('x').append(format.height)
            format.colorInfo?.lumaBitdepth?.takeIf { it > 0 }?.let { append(' ').append(it).append("-bit") }
        }
        val duration = player.duration
        // A disc image holds more than the title that plays, so its size says nothing about the title's rate.
        val disc = vm.controller.currentFilename?.endsWith(".iso", ignoreCase = true) == true
        val videoBps = format?.bitrate ?: -1
        val position = player.currentPosition
        val buffered = player.totalBufferedDuration
        return PlayerNow(
            playing = player.isPlaying, video = video, bufferedMs = buffered, bufferEndMs = position + buffered,
            fileBps = if (disc) Float.NaN else StatMath.fileBitrate(vm.controller.currentVideoSize, duration),
            declaredBps = if (videoBps > 0) (videoBps + (audio?.bitrate ?: 0).coerceAtLeast(0)).toFloat() else Float.NaN,
        )
    }

    private companion object {
        const val COMPONENT = "stats"
        /** Over the controls panel, so it stays visible with the controls and the menu open. */
        val QUAD = TheaterQuad.STATS
        /** Practically the screen plane; the order comes from [TheaterQuad]. */
        const val RAISE_M = 0.004f
        const val PERIOD_MS = 1000L
        const val LOG_EVERY = 10
        val NOTHING = PlayerNow()
    }
}

/** Where the overlay sits on the screen; pure. */
internal object StatsPlacement {
    /** Share of the screen width: about 27° at the 65° wide reference screen, 0.95° per line. */
    const val WIDTH = 0.42f
    const val INSET = 0.008f

    /** Top-left rectangle that keeps the picture's shape on a screen of [screenAspect]. */
    fun rect(screenAspect: Float): UvRect {
        val height = WIDTH * screenAspect * StatsPainter.HEIGHT / StatsPainter.WIDTH
        val top = INSET * screenAspect
        return UvRect(INSET, top, INSET + WIDTH, top + height)
    }
}

/** Draws the lines; objects are created once. */
internal class StatsPainter {
    private val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = TEXT_PX
    }
    private val back = Paint().apply { color = Color.argb(170, 0, 0, 0) }

    fun draw(canvas: Canvas, lines: List<List<StatText>>, menuOpen: Boolean) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val step = linePx(lines.size, menuOpen)
        canvas.drawRoundRect(0f, 0f, WIDTH.toFloat(), lines.size * step + 2 * PAD_Y, 14f, 14f, back)
        text.textSize = step * TEXT_PX / LINE_PX
        var y = PAD_Y + text.textSize
        for (line in lines) {
            text.textScaleX = 1f
            var width = 0f
            for (part in line) width += text.measureText(part.text)
            val room = WIDTH - 2 * PAD
            if (width > room) text.textScaleX = room / width  // squeeze rather than cut
            var x = PAD
            for (part in line) {
                text.color = color(part.level)
                canvas.drawText(part.text, x, y, text)
                x += text.measureText(part.text)
            }
            y += step
        }
    }

    private fun color(level: StatLevel) = when (level) {
        StatLevel.LABEL -> 0xFF8AB4F8.toInt()
        StatLevel.NORMAL -> 0xFFF1F3F4.toInt()
        StatLevel.WARN -> 0xFFFFC94D.toInt()
        StatLevel.HOT -> 0xFFFF6B5E.toInt()
    }

    companion object {
        const val TEXT_PX = 22f
        const val LINE_PX = 25f
        const val PAD = 14f
        const val PAD_Y = 8f
        const val WIDTH = 848

        /** The box grows with its lines. Over the open HMD view menu it ends above the menu's title (BL36) and they get tighter. */
        fun linePx(lines: Int, menuOpen: Boolean = false): Float =
            minOf(LINE_PX, ((if (menuOpen) MENU_HEIGHT else HEIGHT) - 2 * PAD_Y) / lines.coerceAtLeast(1))

        /** Twelve lines: the usual eight, 2D to 3D and three of effects. Below the last line the texture is clear. */
        const val HEIGHT = 316
        const val MENU_HEIGHT = 216
    }
}
