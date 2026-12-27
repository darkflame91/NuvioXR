package com.nuvio.tv.xr.theater

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.StringRes
import com.nuvio.tv.R
import com.nuvio.tv.xr.mvstereo.LoaderStats
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.UvRect

/**
 * HF17: a short message at the top of the theater screen, for things the viewer must know while the film plays (3D
 * switched off, stream too slow). Shows for [SHOW_MS] and leaves nothing behind; takes neither focus nor pointer. Main
 * thread.
 */
internal class TheaterNotice(private val context: Context, private val session: XrImmersiveSession) {
    private val main = Handler(Looper.getMainLooper())
    private var rig: ScreenRig? = null
    private var texture: XrExternalTexture? = null

    /** P5.2: in front of VR video a notice shows where the viewer looks when it appears; null = [setRig]'s place. */
    var vrRig: () -> ScreenRig? = { null }
    private var ownRig: ScreenRig? = null
    private var shiftM = 0f
    private var request = 0
    private val hide = Runnable { clear() }

    fun setRig(rig: ScreenRig) {
        this.rig = rig
        push()
    }

    /** P3.6 (D123), D107: the notice lies over the film, so it comes as near as the film ([XrQuad.eyeShiftM]). */
    fun setShift(eyeShiftM: Float) {
        if (shiftM == eyeShiftM) return
        shiftM = eyeShiftM
        push()
    }

    fun show(@StringRes message: Int) = show(context.getString(message))

    /** Playback keeps stopping for data; HF23: with the file as the reason if our own range requests took much of the time. */
    fun showStreamSlow() =
        show(if (LoaderStats.current?.scattered == true) R.string.xr_notice_stream_scattered else R.string.xr_notice_stream_slow)

    /** P4.4: the notice about 3D that cannot be shown, with its reason. */
    fun showUnsupported3d(why: Unsupported3d) =
        show(context.getString(R.string.xr_notice_3d_unsupported, context.getString(why.text)))

    private fun show(text: String) {
        clear()
        val mine = request
        XrLog.i("theater", "notice", "text" to text)
        session.createExternalTexture(WIDTH, HEIGHT) { tex ->
            if (mine != request) return@createExternalTexture session.releaseExternalTexture(tex)
            texture = tex
            ownRig = vrRig()
            val drawn = runCatching {
                val canvas = tex.surface.lockCanvas(null)
                try {
                    draw(canvas, text)
                } finally {
                    tex.surface.unlockCanvasAndPost(canvas)
                }
            }
            if (drawn.isFailure) return@createExternalTexture clear()
            push()
            main.postDelayed(hide, SHOW_MS)
        }
    }

    fun clear() {
        request++
        main.removeCallbacks(hide)
        val tex = texture ?: return
        texture = null
        session.removeQuad(TheaterQuad.NOTICE.id)
        session.releaseExternalTexture(tex)
    }

    private fun push() {
        val tex = texture ?: return
        val r = ownRig ?: rig ?: return
        val height = SHARE * r.settings.aspect * HEIGHT / WIDTH
        val left = (1f - SHARE) / 2f
        val top = 0.03f * r.settings.aspect
        session.setQuad(
            XrQuad(TheaterQuad.NOTICE.id, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, tex.id,
                zOrder = TheaterQuad.NOTICE.z, contentWidthPx = WIDTH, contentHeightPx = HEIGHT,
                layerFilter = XrQuad.LayerFilter.NONE, textureAlpha = true,
                eyeShiftM = if (ownRig == null) shiftM else 0f)  // not the film's place in front of VR video
                .onSurface(r.surface(UvRect(left, top, left + SHARE, top + height), RAISE_M)),
        )
    }

    private fun draw(canvas: Canvas, message: String) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE
            textSize = TEXT_PX
        }
        val layout = StaticLayout.Builder.obtain(message, 0, message.length, paint, WIDTH - 2 * PAD)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(3).build()
        val back = Paint().apply { color = Color.argb(205, 20, 20, 24) }
        val height = (layout.height + 2 * PAD).coerceAtMost(HEIGHT)
        canvas.drawRoundRect(0f, 0f, WIDTH.toFloat(), height.toFloat(), 28f, 28f, back)
        canvas.translate(PAD.toFloat(), PAD.toFloat())
        layout.draw(canvas)
    }

    private companion object {
        const val WIDTH = 1200
        const val HEIGHT = 208
        const val PAD = 28
        const val TEXT_PX = 40f
        /** Share of the screen width. */
        const val SHARE = 0.6f
        const val RAISE_M = 0.005f
        const val SHOW_MS = 12_000L
    }
}
