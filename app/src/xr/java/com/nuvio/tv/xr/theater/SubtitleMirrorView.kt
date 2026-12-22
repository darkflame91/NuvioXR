package com.nuvio.tv.xr.theater

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.media3.ui.SubtitleView
import com.nuvio.xr.runtime.XrLog

/**
 * P2.7 (ARCHITECTURE-render-subtitles.md SU-4): draws the 2D window's Media3 `SubtitleView` ([source]) into the
 * theater subtitle panel, fit-centred ([TheaterSubtitlePlacement.fit]). That view already holds every native cue the
 * 2D player shows (embedded and sidecar text with the user's caption style and bottom padding, bitmap cues: PGS,
 * VobSub, DVB), so nothing is re-laid out here.
 *
 * - The source is drawn in software into a bitmap ([View.draw], as `drawToBitmap` does) only when its subtree is
 *   dirty: a `setCues` invalidates it, and nothing clears the flag while the 2D window does not draw; when the 2D
 *   window does draw, its draw listener catches the change first. [poll] runs once per frame.
 * - A hidden source (upstream hides it for post-play) draws nothing.
 *
 * Main thread only.
 */
internal class SubtitleMirrorView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var bitmapCanvas: Canvas? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private var listenedObserver: ViewTreeObserver? = null
    private var pending = true

    private val drawListener = ViewTreeObserver.OnDrawListener {
        val s = source ?: return@OnDrawListener
        if (s.dirtyDeep()) post { invalidate() }
    }

    /** The 2D `SubtitleView` (null = draw nothing). */
    var source: View? = null
        set(value) {
            if (field === value) return
            unlisten()
            field = value
            listen()
            pending = true
            invalidate()
        }

    /**
     * HF6: gives the source's text the same share of the frame height as on a 1080p TV. [stamp] changes whenever
     * upstream re-applies its own (sp based) subtitle style, which resets the text size; [sizePercent] is the user's
     * size setting. Call before [poll], once per frame (cheap: acts only on a change).
     */
    fun syncTextSize(sizePercent: Int, baseSp: Float, stamp: Any?) {
        val sv = source as? SubtitleView ?: return
        val h = sv.height
        if (h <= 0) return
        if (appliedView === sv && appliedStamp === stamp && appliedHeight == h && appliedPercent == sizePercent) return
        appliedView = sv
        appliedStamp = stamp
        appliedHeight = h
        appliedPercent = sizePercent
        sv.setFixedTextSize(
            android.util.TypedValue.COMPLEX_UNIT_PX,
            TheaterSubtitlePlacement.tvTextSizePx(baseSp, sizePercent, h),
        )
    }

    private var appliedView: View? = null
    private var appliedStamp: Any? = null
    private var appliedHeight = 0
    private var appliedPercent = -1

    private var draws = 0
    private var drawFailed = false
    private var cueVersion = -1L
    private var drawsAtCue = 0
    private var framesSinceCue = 0

    /**
     * HF11: a player opened while the theater is up (next episode, another title) gets its `SubtitleView` in a 2D
     * window Quest has stopped, and a stopped window never lays out: the view keeps size 0x0 and has nothing to
     * mirror. Give it the panel's size here. The window lays it out again itself when it comes back. Call before
     * [syncTextSize], once per frame (acts only on a view without a size).
     */
    fun ensureLaidOut() {
        val s = source ?: return
        if ((s.width > 0 && s.height > 0) || width <= 0 || height <= 0) return
        s.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        s.layout(0, 0, width, height)
        pending = true
        XrLog.i("theater-subs", "laid out the subtitle view of a stopped window", "size" to "${s.width}x${s.height}")
    }

    /** Diagnostics: true once cue [version] was drawn with the layer up, or after ~0.5 s without (log that too). */
    fun settledSinceCue(version: Long, layerVisible: Boolean): Boolean {
        if (version != cueVersion) {
            cueVersion = version
            drawsAtCue = draws
            framesSinceCue = 0
        }
        return (draws > drawsAtCue && layerVisible) || ++framesSinceCue > 30
    }

    /** Diagnostics: the mirrored view's state and whether the last drawing has a visible pixel (sampled; log only). */
    fun describe(): String {
        val s = source ?: return "no view"
        return "${s.width}x${s.height} vis=${s.visibility == VISIBLE} draws=$draws pixels=${bitmap?.anyPixel() == true}"
    }

    private fun Bitmap.anyPixel(): Boolean {
        val row = IntArray(width)
        for (y in 0 until height step 4) {
            getPixels(row, 0, width, 0, y, width, 1)
            for (x in row.indices step 2) if (row[x] ushr 24 != 0) return true
        }
        return false
    }

    /** Once per frame: redraw when the source changed. */
    fun poll() {
        val s = source ?: return
        if (pending || s.dirtyDeep()) {
            pending = false
            invalidate()
        }
        if (listenedObserver?.isAlive != true) listen()
    }

    override fun onDraw(canvas: Canvas) {
        val s = source ?: return
        val fit = TheaterSubtitlePlacement.fit(s.width, s.height, width, height) ?: return
        val bmp = bitmapFor(s.width, s.height) ?: return
        val c = bitmapCanvas ?: return
        bmp.eraseColor(0)
        // Drawn even when hidden: drawing clears the dirty flags, so a hidden source does not redraw every frame.
        runCatching { s.draw(c) }.onFailure {
            if (!drawFailed) XrLog.e("theater-subs", "drawing the subtitle view failed", throwable = it)
            drawFailed = true
        }
        draws++
        if (s.visibility != VISIBLE) return
        canvas.save()
        canvas.translate(fit.dx, fit.dy)
        canvas.scale(fit.scale, fit.scale)
        canvas.drawBitmap(bmp, 0f, 0f, paint)
        canvas.restore()
    }

    private fun bitmapFor(w: Int, h: Int): Bitmap? {
        val current = bitmap
        if (current != null && current.width == w && current.height == h) return current
        current?.recycle()
        val created = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
        bitmap = created
        bitmapCanvas = created?.let { Canvas(it) }
        return created
    }

    private fun listen() {
        val s = source ?: return
        val observer = s.viewTreeObserver
        if (!observer.isAlive) return
        runCatching { observer.addOnDrawListener(drawListener) }
        listenedObserver = observer
    }

    private fun unlisten() {
        listenedObserver?.takeIf { it.isAlive }?.let { o -> runCatching { o.removeOnDrawListener(drawListener) } }
        listenedObserver = null
    }

    /** Releases the bitmap and the listener (idempotent). */
    fun release() {
        source = null
        bitmap?.recycle()
        bitmap = null
        bitmapCanvas = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unlisten()
    }
}

/** Whether this view or a descendant changed since it was last drawn. */
private fun View.dirtyDeep(): Boolean {
    if (isDirty) return true
    if (this is ViewGroup) for (i in 0 until childCount) if (getChildAt(i).dirtyDeep()) return true
    return false
}
