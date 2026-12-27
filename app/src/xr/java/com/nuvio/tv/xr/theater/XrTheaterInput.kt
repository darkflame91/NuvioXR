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
import com.nuvio.tv.xr.pointer.XrPanelHover
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrMovingQuad
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.input.ActiveHand.Hand
import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.PanelPointer
import com.nuvio.xr.runtime.input.PointerLook
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import com.nuvio.xr.runtime.panel.XrPanel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/**
 * P2.5b controller input of the theater (ARCHITECTURE-input.md §5.9.1, D66): owns the session's single
 * [XrImmersiveSession.frameListener] slot while the theater runs. Per frame (render thread) [XrTheaterInputModel]
 * turns the controllers into panel pointer events and keys, and the beam and the cursor are updated ([PointerLook]); the
 * events and keys are posted to the main thread, which injects them into the panel's window ([XrPanel.dispatch] /
 * [XrPanel.dispatchKey], through the tap layer installed by [XrTheater]).
 *
 * - [setScene]: the panel and where it is; null turns input off. [cancel] (main): ends a held touch, hover and keys at
 *   once on the main thread (panel disposed, phase not FOCUSED, close) and makes the render thread reset its state on
 *   the next frame; outputs computed before that are dropped (epoch).
 * - Keys while the controls are hidden show them first (the key is swallowed until its UP), unless a prompt or overlay
 *   takes them ([XrPlayerControlsLink.panelTakesKey]). BACK (B/Y, [XrFaceButtons]) is not sent to the panel and
 *   needs none (P6.6): on release it closes what is open or leaves the film ([onBack]), de-duplicated against a
 *   system KEYCODE_BACK ([onSystemBack]). The log names the hand and button of every A/B/X/Y press.
 */
class XrTheaterInput(
    private val session: XrImmersiveSession,
    /** Main thread: B/Y or system BACK accepted. */
    private val onBack: () -> Unit,
    /** The app theme's accent colour (ARGB, [theaterAccent]): the cursor's colour while pressed. */
    private val accent: Flow<Int> = emptyFlow(),
) {
    /** What the render thread needs about the panel (immutable snapshot). */
    class Target(
        val panel: XrPanel,
        val scene: XrTheaterInputModel.Scene,
        /** Viewer to panel, for the press slop; a new value ends what is held. */
        val distanceM: Float = scene.surface.pose.position.length(),
        /** P5.2, VR video: a press beside the panel shows or hides the controls; else it only closes a menu (P6.8c). */
        val offPanelToggles: Boolean = false,
    ) {
        /** The screen's right side. */
        val right: Vec3 = scene.surface.pose.transformDirection(Vec3(1f, 0f, 0f))
    }

    private val main = Handler(Looper.getMainLooper())
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val epoch = AtomicInteger(0)
    private val backDedup = XrBackDedup()

    @Volatile private var target: Target? = null
    @Volatile private var closed = false

    /** P2.12: how far each eye's picture of the film is moved inwards (D107), for the cursor's depth. */
    @Volatile var filmShiftM = 0f
    /** P3.6 (D123): the same for the controls panel. */
    @Volatile var panelShiftM = 0f

    /** Written on the main thread, read per frame; null until the theme is read. */
    @Volatile private var accentArgb: Int? = null
    private var accentJob: Job? = null

    /** P6.6, main thread: the theater is being left ([endInput]); a second BACK must not reach the 2D player. */
    private var ending = false

    /** P3.3a: the last head pose the runtime reported (render thread writes, recenter reads on the main thread). */
    @Volatile var headPose: Pose? = null
        private set

    /** Held while setting/removing the beam and cursor quads, so a late frame cannot resurrect them after close(). */
    private val quadLock = Any()

    // --- render thread ---
    private var model: XrTheaterInputModel? = null
    private var modelSlopPx = Float.NaN
    private var seenEpoch = 0
    private val look = PointerLook()
    private val beamQuad = XrMovingQuad(session, pointerQuad(TheaterQuad.LASER, XrQuad.SolidShape.BEAM, BEAM_W_PX, BEAM_H_PX))
    private val cursorQuad = XrMovingQuad(session, pointerQuad(TheaterQuad.CURSOR, XrQuad.SolidShape.CURSOR, CURSOR_PX, CURSOR_PX))
    private var lastHand: Any? = null
    private var byHand = false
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
        accentJob = CoroutineScope(Dispatchers.Main.immediate).launch { accent.collect { accentArgb = it } }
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
        accentJob?.cancel()
        target = null
        if (session.frameListener === listener) session.frameListener = null
        synchronized(quadLock) {
            beamQuad.remove()
            cursorQuad.remove()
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
            showPointer(XrTheaterInputModel.Output.NONE, null, controllers, nowNs)
            return
        }
        val out = m.step(controllers, frame.focused, t?.scene, nowNs)
        if (out.hand != lastHand) {
            lastHand = out.hand
            XrLog.i(COMPONENT, "pointer hand", "hand" to out.hand)
        }
        val pointing = when (out.hand) {
            Hand.LEFT -> controllers.left
            Hand.RIGHT -> controllers.right
            null -> null
        }
        if (pointing?.active == true && pointing.byHand != byHand) {
            byHand = pointing.byHand
            XrLog.i(COMPONENT, "pointer device", "bareHand" to byHand)
        }
        showPointer(out, t, controllers, nowNs)
        if (out.offPanelTap) main.post { if (!closed && currentEpoch == epoch.get()) XrPlayerControlsLink.onTapOffPanel(t?.offPanelToggles == true) }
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

    private fun showPointer(out: XrTheaterInputModel.Output, t: Target?, controllers: ControllerFrame, nowNs: Long) {
        val head = controllers.head
        val laser = out.laser
        val cursor = out.cursor
        look.updateBeam(nowNs, laser?.origin, laser?.end, laser?.dim == true, head?.position)
        val controls = t?.scene?.panelSubmitted == true
        accentArgb?.let(look::setPressedColor)
        look.updateCursor(cursor?.pose, cursor?.pressed == true, controls && XrPanelHover.clickable, controls, filmShiftM,
            t?.right, head, controllers.eyeDistanceM, panelShiftM)
        synchronized(quadLock) {
            if (closed) return
            beamQuad.show(look.beam)
            cursorQuad.show(look.cursor)
        }
    }

    /** P2.12: a small layer of its own (HF17), drawn again only when its look changes. */
    private fun pointerQuad(quad: TheaterQuad, shape: XrQuad.SolidShape, widthPx: Int, heightPx: Int) =
        XrQuad(quad.id, Pose.IDENTITY, 1f, 1f, XrQuad.Content.SOLID, color = POINTER_COLOR, zOrder = quad.z,
            contentWidthPx = widthPx, contentHeightPx = heightPx, layerFilter = XrQuad.LayerFilter.NONE, solidShape = shape)

    // --- main thread ---

    private fun deliver(fromEpoch: Int, keys: List<XrKeyOut>, events: List<PanelPointer.Event>) {
        if (closed || fromEpoch != epoch.get()) return
        val p = target?.panel ?: return
        for (k in keys) deliverKey(p, k)
        for (e in events) {
            if (e.action == PanelPointer.Action.DOWN || e.action == PanelPointer.Action.UP) XrPlayerControlsLink.onViewerAct()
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
        XrPlayerControlsLink.onViewerAct()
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
        /** Texels: the beam is about 25 eye pixels wide at the hand, the cursor always about 26 on a Quest 2. */
        const val BEAM_W_PX = 16
        const val BEAM_H_PX = 64
        const val CURSOR_PX = 48
        val POINTER_COLOR = XrQuad.Rgba(PointerLook.RED, PointerLook.GREEN, PointerLook.BLUE)
    }
}
