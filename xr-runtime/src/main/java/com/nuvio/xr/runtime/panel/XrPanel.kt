package com.nuvio.xr.runtime.panel

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.input.PanelPointer

/**
 * A 2D UI panel for the immersive scene (ARCHITECTURE.md §4): a private [VirtualDisplay] renders into an
 * [XrExternalTexture]'s surface, a [Presentation] on that display hosts any View (a ComposeView in practice), and
 * the texture is drawn on an [com.nuvio.xr.runtime.XrQuad]. Pointer input arrives as [PanelPointer.Event]s (from
 * the controller ray) and is dispatched into the Presentation's window as touch MotionEvents — our own view tree,
 * so no INJECT_EVENTS permission is needed.
 *
 * Main thread only. Proven in P0.6d; P2.4 hosts the player controls this way.
 *
 * P2.4: [transparent] makes the Presentation window translucent with a transparent background, so the texture carries
 * premultiplied alpha (show it with [com.nuvio.xr.runtime.XrQuad.textureAlpha]); [setProducerAttached] detaches the
 * display's surface while nobody latches the texture (session stopped; [PanelRedraw.producerAttached]).
 */
class XrPanel(
    context: Context,
    val texture: XrExternalTexture,
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val transparent: Boolean = false,
) {
    val virtualDisplay: VirtualDisplay
    val presentation: Presentation
    private var downTime = 0L
    private var content: View? = null

    /** Whether the VirtualDisplay currently renders into [texture]. */
    var producerAttached: Boolean = true
        private set

    init {
        val displayManager = context.getSystemService(DisplayManager::class.java)
        // Private (not PUBLIC) display owned by this app; PRESENTATION lets a Presentation window use it.
        virtualDisplay = displayManager.createVirtualDisplay(
            "NuvioXR-panel-${texture.id}", widthPx, heightPx, densityDpi, texture.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
        )
        presentation = Presentation(context, virtualDisplay.display)
        if (transparent) {
            presentation.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            presentation.window?.setFormat(PixelFormat.TRANSLUCENT)
        }
        XrLog.i(COMPONENT, "created", "display" to virtualDisplay.display.displayId, "size" to "${widthPx}x$heightPx",
            "dpi" to densityDpi)
    }

    /** Sets the panel content and shows the Presentation. */
    fun show(content: View) {
        this.content = content
        presentation.setContentView(content)
        presentation.show()
    }

    /**
     * Attaches / detaches the display's output surface (VirtualDisplay.setSurface). Detached, the display stops
     * producing frames; on re-attach the content is invalidated so a fresh frame arrives.
     */
    fun setProducerAttached(attached: Boolean) {
        if (attached == producerAttached) return
        producerAttached = attached
        virtualDisplay.surface = if (attached) texture.surface else null
        if (attached) content?.invalidate()
        XrLog.i(COMPONENT, "producer", "attached" to attached)
    }

    /**
     * Dispatches a pointer event as a MotionEvent (DOWN/MOVE/UP/CANCEL as touchscreen; HOVER_* as mouse hover).
     * Returns whether the view tree consumed it.
     */
    fun dispatch(event: PanelPointer.Event): Boolean {
        val now = SystemClock.uptimeMillis()
        val (action, isTouch) = when (event.action) {
            PanelPointer.Action.DOWN -> {
                downTime = now
                MotionEvent.ACTION_DOWN to true
            }
            PanelPointer.Action.MOVE -> MotionEvent.ACTION_MOVE to true
            PanelPointer.Action.UP -> MotionEvent.ACTION_UP to true
            PanelPointer.Action.CANCEL -> MotionEvent.ACTION_CANCEL to true
            PanelPointer.Action.HOVER_MOVE -> MotionEvent.ACTION_HOVER_MOVE to false
            PanelPointer.Action.HOVER_EXIT -> MotionEvent.ACTION_HOVER_EXIT to false
        }
        val motion = MotionEvent.obtain(if (isTouch) downTime else now, now, action, event.x, event.y, 0)
        return try {
            if (isTouch) {
                motion.source = InputDevice.SOURCE_TOUCHSCREEN
                presentation.dispatchTouchEvent(motion)
            } else {
                motion.source = InputDevice.SOURCE_MOUSE
                presentation.window?.decorView?.dispatchGenericMotionEvent(motion) ?: false
            }
        } finally {
            motion.recycle()
        }
    }

    fun release() {
        content = null
        runCatching { presentation.dismiss() }
        virtualDisplay.release()
        XrLog.i(COMPONENT, "released")
    }

    private companion object {
        const val COMPONENT = "panel"
    }
}
