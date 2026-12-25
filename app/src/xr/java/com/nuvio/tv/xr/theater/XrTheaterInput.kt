package com.nuvio.tv.xr.theater

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.ViewConfiguration
import com.nuvio.tv.xr.input.XrBackDedup
import com.nuvio.tv.xr.input.XrFaceButtons
import com.nuvio.tv.xr.input.XrKeyOut
import com.nuvio.tv.xr.input.XrTheaterInputModel
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.input.LaserGeometry
import com.nuvio.xr.runtime.input.PanelPointer
import com.nuvio.xr.runtime.panel.XrPanel
import java.util.concurrent.atomic.AtomicInteger

/**
 * P2.5b controller input of the theater (ARCHITECTURE-input.md §5.9.1, D66): owns the session's single
 * [XrImmersiveSession.frameListener] slot while the theater runs. Per frame (render thread) [XrTheaterInputModel]
 * turns the controllers into panel pointer events and keys, and the laser and cursor SOLID quads are updated; the
 * events and keys are posted to the main thread, which injects them into the panel's window ([XrPanel.dispatch] /
 * [XrPanel.dispatchKey], through the tap layer installed by [XrTheater]).
 *
 * - [setScene]: the panel and where it is; null turns input off. [cancel] (main): ends a held touch, hover and keys at
 *   once on the main thread (panel disposed, phase not FOCUSED, close) and makes the render thread reset its state on
 *   the next frame; outputs computed before that are dropped (epoch).
 * - Keys while the controls are hidden show them first (the key is swallowed until its UP), unless a prompt or overlay
 *   takes them ([XrPlayerControlsLink.panelTakesKey]). BACK (B/Y, [XrFaceButtons]) is not sent to the panel and
 *   needs none (P6.6): on release it runs the 2D player's back logic (hook H22) via [onBack], de-duplicated against a
 *   system KEYCODE_BACK ([onSystemBack]). The log names the hand and button of every A/B/X/Y press.
 */
class XrTheaterInput(
    private val session: XrImmersiveSession,
    /** Main thread: B/Y or system BACK accepted. */
    private val onBack: () -> Unit,
) {
    /** What the render thread needs about the panel (immutable snapshot). */
    class Target(
        val panel: XrPanel,
        val scene: XrTheaterInputModel.Scene,
        /** Viewer to panel, for the press slop; a new value ends what is held. */
        val distanceM: Float = scene.surface.pose.position.length(),
    )

    private val main = Handler(Looper.getMainLooper())
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val epoch = AtomicInteger(0)
    private val backDedup = XrBackDedup()

    @Volatile private var target: Target? = null
    @Volatile private var closed = false

    /** P6.6, main thread: the theater is being left ([endInput]); a second BACK must not reach the 2D player. */
    private var ending = false

    /** P3.3a: the last head pose the runtime reported (render thread writes, recenter reads on the main thread). */
    @Volatile var headPose: com.nuvio.xr.runtime.math.Pose? = null
        private set

    /** Held while setting/removing the laser and cursor quads, so a late frame cannot resurrect them after close(). */
    private val quadLock = Any()

    // --- render thread ---
    private var model: XrTheaterInputModel? = null
    private var modelSlopPx = Float.NaN
    private var seenEpoch = 0
    private var laserShown = true
    private var cursorShown = true
    private var lastHand: Any? = null
    private val faceButtons = XrFaceButtons()

    // --- main thread ---
    private var touchOpen = false
    /** P5.2, main thread: a press or drag on the panel is going on. */
    val touching: Boolean get() = touchOpen
    private var hoverOpen = false
    private var lastX = 0f
    private var lastY = 0f
    private val heldKeys = HashMap<Int, Long>()
    private val swallowedKeys = HashSet<Int>()

    private val listener = XrImmersiveSession.FrameListener { frame -> onFrame(frame) }

    fun start() {
        session.frameListener = listener
    }

    /** Main thread. The current panel target, or null (input off; anything held is canceled). */
    fun setScene(newTarget: Target?) {
        val old = target
        if (newTarget == null && old != null) cancel("no panel")
        target = newTarget
    }

    /** Main thread: everything held ends now (no click), the render thread resets on its next frame. */
    fun cancel(reason: String) {
        epoch.incrementAndGet()
        val p = target?.panel
        val now = SystemClock.uptimeMillis()
        if (p != null) {
            if (touchOpen) p.dispatch(PanelPointer.Event(PanelPointer.Action.CANCEL, lastX, lastY, now * NS_PER_MS))
            if (hoverOpen) p.dispatch(PanelPointer.Event(PanelPointer.Action.HOVER_EXIT, lastX, lastY, now * NS_PER_MS))
            for ((code, downTime) in heldKeys) p.dispatchKey(key(code, KeyEvent.ACTION_UP, downTime, now, 0, KeyEvent.FLAG_CANCELED))
        }
        if (touchOpen || hoverOpen || heldKeys.isNotEmpty()) XrLog.d(COMPONENT, "input canceled", "reason" to reason)
        touchOpen = false
        hoverOpen = false
        heldKeys.clear()
        swallowedKeys.clear()
    }

    /** Main thread: the theater is being left: [cancel], and no BACK from here on. */
    fun endInput() {
        ending = true
        cancel("exit")
    }

    /** Main thread: the activity got a system BACK (KEYCODE_BACK) while the theater runs. */
    fun onSystemBack() {
        if (ending) return
        if (backDedup.accept(XrBackDedup.Source.SYSTEM_KEY, SystemClock.uptimeMillis())) {
            XrLog.i(COMPONENT, "back", "source" to "system")
            onBack()
        } else {
            XrLog.i(COMPONENT, "back deduplicated", "source" to "system")
        }
    }

    /** Main thread: B or Y was released (P6.6: independent of the panel, the pointer hand and [cancel]). */
    private fun onControllerBack(button: XrFaceButtons.Button) {
        if (closed || ending) return
        val accepted = backDedup.accept(XrBackDedup.Source.XR_ACTION, SystemClock.uptimeMillis())
        XrLog.i(COMPONENT, if (accepted) "back" else "back deduplicated", "source" to "xr", "hand" to button.hand,
            "button" to button)
        if (accepted) onBack()
    }

    fun close() {
        if (closed) return
        synchronized(quadLock) { closed = true }
        cancel("close")
        target = null
        if (session.frameListener === listener) session.frameListener = null
        synchronized(quadLock) {
            session.removeQuad(LASER_QUAD)
            session.removeQuad(CURSOR_QUAD)
        }
    }

    // --- render thread ---

    private fun onFrame(frame: XrImmersiveSession.XrFrame) {
        if (closed) return
        frame.controllers.head?.let {
            val head = TheaterPointerOverride.turnHead(it)
            headPose = head
            // P5.4: the pose was located for the last frame's display time.
            com.nuvio.tv.xr.audio.SpatialScene.onHead(frame.predictedDisplayNs - frame.displayPeriodNs, head.orientation)
        }
        val nowNs = System.nanoTime()
        val t = target
        val controllers = TheaterPointerOverride.apply(frame.controllers, t?.scene?.surface?.pose?.position, t?.scene?.surface)
        val face = faceButtons.update(controllers, frame.focused)
        for (b in face.pressed) XrLog.i(COMPONENT, "button", "hand" to b.hand, "button" to b, "pointer" to lastHand)
        for (b in face.backs) main.post { onControllerBack(b) }
        val m = modelFor(t)
        val currentEpoch = epoch.get()
        if (currentEpoch != seenEpoch) {
            // The main thread already ended everything: reset silently.
            seenEpoch = currentEpoch
            m?.cancel(nowNs)
        }
        if (m == null) {
            showLaser(null, frame)
            showCursor(null)
            return
        }
        val out = m.step(controllers, frame.focused, t?.scene, nowNs)
        if (out.hand != lastHand) {
            lastHand = out.hand
            XrLog.i(COMPONENT, "pointer hand", "hand" to out.hand)
        }
        showLaser(out.laser, frame)
        showCursor(out.cursor)
        if (out.offPanelTap) main.post { if (!closed && currentEpoch == epoch.get()) XrPlayerControlsLink.onTapOffPanel() }
        if (out.keys.isEmpty() && out.events.isEmpty()) return
        val keys = out.keys
        val events = out.events
        main.post { deliver(currentEpoch, keys, events) }
    }

    /** One model per press slop (the panel size / rig only changes when the theater rebuilds it). */
    private fun modelFor(t: Target?): XrTheaterInputModel? {
        if (t == null) return model
        val s = t.scene
        val slop = com.nuvio.xr.runtime.input.PanelHitMapper.slopPxForAngle(
            PRESS_SLOP_DEG, t.distanceM, s.surface.width, s.widthPx,
        )
        if (model == null || slop != modelSlopPx) {
            if (model != null) {
                // Silent cancel would leave main-thread touch/held keys open: end them on main (bumps the epoch).
                main.post { cancel("model") }
            }
            modelSlopPx = slop
            model = XrTheaterInputModel(slop, longPressMs)
            XrLog.i(COMPONENT, "input model", "pressSlopPx" to slop, "panel" to "${s.widthPx}x${s.heightPx}",
                "radius" to s.surface.radius)
        }
        return model
    }

    private fun setQuadUnlessClosed(q: XrQuad) {
        synchronized(quadLock) { if (!closed) session.setQuad(q) }
    }

    private fun showLaser(laser: XrTheaterInputModel.Laser?, frame: XrImmersiveSession.XrFrame) {
        val beam = laser?.let { LaserGeometry.beam(it.origin, it.end, frame.controllers.head?.position) }
        if (beam == null) {
            if (laserShown) setQuadUnlessClosed(XrQuad(LASER_QUAD, com.nuvio.xr.runtime.math.Pose.IDENTITY, LASER_WIDTH_M,
                LASER_WIDTH_M, XrQuad.Content.SOLID, visible = false, zOrder = LASER_Z, contentWidthPx = LASER_W_PX,
                contentHeightPx = LASER_H_PX))
            laserShown = false
            return
        }
        laserShown = true
        setQuadUnlessClosed(
            XrQuad(LASER_QUAD, beam.pose, LASER_WIDTH_M, beam.length, XrQuad.Content.SOLID,
                color = if (laser.dim) LASER_DIM else LASER_COLOR, zOrder = LASER_Z, contentWidthPx = LASER_W_PX,
                contentHeightPx = LASER_H_PX, layerFilter = XrQuad.LayerFilter.NONE),
        )
    }

    private fun showCursor(cursor: XrTheaterInputModel.Cursor?) {
        if (cursor == null) {
            if (cursorShown) setQuadUnlessClosed(XrQuad(CURSOR_QUAD, com.nuvio.xr.runtime.math.Pose.IDENTITY, CURSOR_M,
                CURSOR_M, XrQuad.Content.SOLID, visible = false, zOrder = CURSOR_Z, contentWidthPx = CURSOR_PX,
                contentHeightPx = CURSOR_PX))
            cursorShown = false
            return
        }
        cursorShown = true
        setQuadUnlessClosed(
            XrQuad(CURSOR_QUAD, cursor.pose, CURSOR_M, CURSOR_M, XrQuad.Content.SOLID,
                color = if (cursor.pressed) CURSOR_PRESSED else XrQuad.Rgba.WHITE, zOrder = CURSOR_Z,
                contentWidthPx = CURSOR_PX, contentHeightPx = CURSOR_PX, layerFilter = XrQuad.LayerFilter.NONE),
        )
    }

    // --- main thread ---

    private fun deliver(fromEpoch: Int, keys: List<XrKeyOut>, events: List<PanelPointer.Event>) {
        if (closed || fromEpoch != epoch.get()) return
        val p = target?.panel ?: return
        for (k in keys) deliverKey(p, k)
        for (e in events) {
            when (e.action) {
                PanelPointer.Action.DOWN -> { touchOpen = true; hoverOpen = false }
                PanelPointer.Action.UP, PanelPointer.Action.CANCEL -> touchOpen = false
                PanelPointer.Action.HOVER_MOVE -> hoverOpen = true
                PanelPointer.Action.HOVER_EXIT -> hoverOpen = false
                PanelPointer.Action.MOVE -> Unit
            }
            lastX = e.x
            lastY = e.y
            p.dispatch(e)
        }
    }

    private fun deliverKey(p: XrPanel, k: XrKeyOut) {
        val down = k.action == KeyEvent.ACTION_DOWN
        if (down && k.repeatCount == 0 && !XrPlayerControlsLink.panelTakesKey(k.keyCode)) {
            // Nothing takes keys on the panel while the controls are hidden: the first key shows them.
            swallowedKeys += k.keyCode
            XrPlayerControlsLink.showControls()
            return
        }
        if (k.keyCode in swallowedKeys) {
            if (!down) swallowedKeys -= k.keyCode
            return
        }
        if (down) heldKeys[k.keyCode] = k.downTimeMs else heldKeys.remove(k.keyCode)
        // Event times never in the future of the uptime clock (as for pointer events).
        val now = SystemClock.uptimeMillis()
        p.dispatchKey(key(k.keyCode, k.action, minOf(k.downTimeMs, now), minOf(k.eventTimeMs, now), k.repeatCount, k.flags))
    }

    private fun key(code: Int, action: Int, downTime: Long, eventTime: Long, repeat: Int, flags: Int) =
        KeyEvent(downTime, eventTime, action, code, repeat, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags)

    private companion object {
        const val COMPONENT = "theaterInput"
        const val NS_PER_MS = 1_000_000L
        /** Press slop: ≈ 1° of ray rotation at the panel's distance (§5.9.1). */
        const val PRESS_SLOP_DEG = 1f
        val LASER_QUAD = TheaterQuad.LASER.id
        val CURSOR_QUAD = TheaterQuad.CURSOR.id
        val LASER_Z = TheaterQuad.LASER.z
        val CURSOR_Z = TheaterQuad.CURSOR.z
        const val LASER_WIDTH_M = 0.003f
        const val CURSOR_M = 0.016f
        /** HF17: sizes that make them small layers of their own ([XrQuad.contentWidthPx]). The beam's far end is thinner than
         *  a pixel: with few texels it is drawn from a mip level that still has the beam in it. */
        const val LASER_W_PX = 4
        const val LASER_H_PX = 256
        const val CURSOR_PX = 16
        val LASER_COLOR = XrQuad.Rgba(0.85f, 0.85f, 0.85f)
        val LASER_DIM = XrQuad.Rgba(0.4f, 0.4f, 0.4f)
        val CURSOR_PRESSED = XrQuad.Rgba(1f, 0.35f, 0.2f)
    }
}
