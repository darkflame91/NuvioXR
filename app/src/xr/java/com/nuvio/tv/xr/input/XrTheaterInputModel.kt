package com.nuvio.tv.xr.input

import com.nuvio.xr.runtime.input.ActiveHand
import com.nuvio.xr.runtime.input.ActiveHand.Hand
import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.HandInput
import com.nuvio.xr.runtime.input.PanelHitMapper
import com.nuvio.xr.runtime.input.PanelHitMapper.Target
import com.nuvio.xr.runtime.input.PanelPointer
import com.nuvio.xr.runtime.input.RayPointerGesture
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.QuadHit
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.Vec3

/**
 * P2.5b per-frame input of the immersive theater (ARCHITECTURE-input.md §5.9.1, D32, D66), pure (JVM-tested); one
 * instance per theater, render thread. Order per frame: [ActiveHand] → [XrImmersiveButtons] → [RayPointerGesture]
 * (gesture and hand times in ns, buttons in ms).
 * - Both hands' rays are hit-tested against the panel ([Scene.surface]) so A/X knows whether its hand points at it.
 * - A hand switch cancels the gesture in the same frame (the switching press only activates the hand).
 * - OH3: a hand that is gone ([HandInput.active] false: out of the cameras' sight, controller off, or the frame in which
 *   its device changes) ends what it held without a click; what it still holds on its return presses only after a release.
 * - Not focused or no [Scene] (panel missing or its composition disposed): everything still held is canceled once
 *   ([cancel]: `XrImmersiveButtons.cancelAll` and `RayPointerGesture.cancel` together, so the gesture never sees a
 *   release and clicks), then nothing until both are back.
 * - P6.8c: a press beside the panel ([Output.offPanelTap]) closes menus, so it must be meant: clearly beside what can be
 *   pointed at ([besidePanel]), and not the end of a pull that began on it (the pinch dips the ray).
 * - [Output.laser] / [Output.cursor]: what the renderer shows for the active hand (null = hidden).
 */
class XrTheaterInputModel(
    pressSlopPx: Float,
    longPressTimeoutMs: Long = XrImmersiveButtons.DEFAULT_LONG_PRESS_MS,
) {
    /**
     * Where the panel is and how big its VirtualDisplay is; [panelSubmitted]: its layer is shown (controls up). P5.2, VR
     * video: only the panel below [hitTop] (0..1 from the top) can be pointed at, and with [offPanelTaps] a trigger press
     * elsewhere is reported ([Output.offPanelTap]). [primaryIsOk]: A / X is the OK key even with its ray on the panel (D103).
     */
    data class Scene(
        val surface: RigSurface,
        val widthPx: Int,
        val heightPx: Int,
        val panelSubmitted: Boolean,
        val hitTop: Float = 0f,
        val offPanelTaps: Boolean = false,
        val primaryIsOk: Boolean = false,
    )

    /** Beam from [origin] to [end]; [dim]: the ray misses the panel (a short stub). */
    data class Laser(val origin: Vec3, val end: Vec3, val dim: Boolean)

    data class Cursor(val pose: Pose, val pressed: Boolean)

    data class Output(
        val keys: List<XrKeyOut> = emptyList(),
        val events: List<PanelPointer.Event> = emptyList(),
        val hand: Hand? = null,
        val laser: Laser? = null,
        val cursor: Cursor? = null,
        val offPanelTap: Boolean = false,
    ) {
        companion object {
            val NONE = Output()
        }
    }

    private val activeHand = ActiveHand()
    private val buttons = XrImmersiveButtons(longPressTimeoutMs)
    private val gesture = RayPointerGesture(pressSlopPx)
    private var running = false
    private var leftTriggerHeld = false
    private var rightTriggerHeld = false

    /** When a pull of the trigger that goes on now last had its ray on the panel. */
    private var leftPullOnPanelNs = NEVER
    private var rightPullOnPanelNs = NEVER

    /** The pointer hand of the last frame (null before any hand was tracked). */
    val hand: Hand? get() = activeHand.current

    fun step(frame: ControllerFrame, focused: Boolean, scene: Scene?, timeNs: Long): Output {
        if (!focused || scene == null) {
            if (!running) return Output.NONE
            return cancel(timeNs)
        }
        running = true
        val timeMs = timeNs / NS_PER_MS
        val leftHit = hit(frame.left, scene)
        val rightHit = hit(frame.right, scene)
        val leftTarget = target(leftHit, scene)
        val rightTarget = target(rightHit, scene)
        val leftButtons = buttonsOf(frame.left, leftTarget, scene)
        val rightButtons = buttonsOf(frame.right, rightTarget, scene)

        val leftTriggerStarts = triggerStarts(frame.left.trigger, leftTriggerHeld)
        val rightTriggerStarts = triggerStarts(frame.right.trigger, rightTriggerHeld)
        if (frame.left.active) leftTriggerHeld = triggerHeld(frame.left.trigger, leftTriggerHeld)
        if (frame.right.active) rightTriggerHeld = triggerHeld(frame.right.trigger, rightTriggerHeld)

        leftPullOnPanelNs = pullOnPanel(frame.left.trigger, leftTarget, leftPullOnPanelNs, timeNs)
        rightPullOnPanelNs = pullOnPanel(frame.right.trigger, rightTarget, rightPullOnPanelNs, timeNs)

        val previous = activeHand.current
        val hand = activeHand.update(
            left = ActiveHand.Sample(frame.left.tracked, leftTriggerStarts || buttons.primaryPressStarts(Hand.LEFT, leftButtons)),
            right = ActiveHand.Sample(frame.right.tracked, rightTriggerStarts || buttons.primaryPressStarts(Hand.RIGHT, rightButtons)),
            locked = gesture.pressed,
            timeNs = timeNs,
        )
        val events = ArrayList<PanelPointer.Event>(2)
        if (previous != null && hand != previous) events += gesture.cancel(timeNs)
        val keys = buttons.update(leftButtons, rightButtons, timeMs)
        val input = when (hand) {
            Hand.LEFT -> frame.left
            Hand.RIGHT -> frame.right
            null -> null
        }
        val target = when (hand) {
            Hand.LEFT -> leftTarget
            Hand.RIGHT -> rightTarget
            null -> Target.Miss
        }
        val triggerStarts = if (hand == Hand.LEFT) leftTriggerStarts else rightTriggerStarts
        // The press that switches hands only does that, as on the panel.
        val offPanelTap = scene.offPanelTaps && hand != null && hand == previous && triggerStarts &&
            !gesture.pressed && besidePanel(if (hand == Hand.LEFT) leftHit else rightHit, scene) &&
            !pullBeganOnPanel(if (hand == Hand.LEFT) leftPullOnPanelNs else rightPullOnPanelNs, timeNs)
        val gone = input?.active == false
        if (gone && gesture.pressed) events += gesture.cancel(timeNs)
        val held = if (hand == Hand.LEFT) leftTriggerHeld else rightTriggerHeld
        val trigger = if (gone) (if (held) 1f else 0f) else input?.trigger ?: 0f
        events += gesture.update(target, trigger, buttons.pointerButton(hand), timeNs)

        val handHit = if (hand == Hand.LEFT) leftHit else rightHit
        return Output(keys, events, hand, laser(input, handHit, target, scene), cursor(handHit, target, scene, input),
            offPanelTap)
    }

    /**
     * Ends everything held (keys with FLAG_CANCELED, the gesture with CANCEL / HOVER_EXIT); nothing presses again until
     * released. Also the reset after the main thread canceled on its own (the caller may drop these outputs then).
     */
    fun cancel(timeNs: Long): Output {
        running = false
        val keys = buttons.cancelAll(timeNs / NS_PER_MS)
        val events = gesture.cancel(timeNs)
        return Output(keys = keys, events = events, hand = activeHand.current)
    }

    private fun hit(input: HandInput, scene: Scene): QuadHit? {
        if (!input.tracked) return null
        val ray = input.ray() ?: return null
        return scene.surface.intersect(ray)
    }

    private fun target(hit: QuadHit?, scene: Scene): Target {
        val target = PanelHitMapper.map(hit, scene.widthPx, scene.heightPx)
        // A press that began on the bar may leave it like any drag.
        if (gesture.pressed || hit == null || target !is Target.Inside || hit.v >= scene.hitTop) return target
        return Target.Outside(target.x, target.y, scene.hitTop - hit.v)
    }

    /** Off the part of the panel that can be pointed at by more than [BESIDE_MARGIN] of its size, or no hit at all. */
    private fun besidePanel(hit: QuadHit?, scene: Scene): Boolean {
        if (hit == null || !hit.u.isFinite() || !hit.v.isFinite()) return true
        return maxOf(-hit.u, hit.u - 1f, maxOf(scene.hitTop - hit.v, hit.v - 1f)) > BESIDE_MARGIN
    }

    private fun pullOnPanel(trigger: Float, target: Target, last: Long, timeNs: Long): Long = when {
        trigger < PULL_STARTS -> NEVER
        target is Target.Inside -> timeNs
        else -> last
    }

    private fun pullBeganOnPanel(onPanelNs: Long, timeNs: Long) = onPanelNs != NEVER && timeNs - onPanelNs <= PULL_MAX_NS

    private fun buttonsOf(input: HandInput, target: Target, scene: Scene) = XrHandButtons(
        primary = input.primary,
        stickX = input.stickX,
        stickY = input.stickY,
        rayOnPanel = target is Target.Inside && !scene.primaryIsOk,
        active = input.active,
    )

    private fun laser(input: HandInput?, hit: QuadHit?, target: Target, scene: Scene): Laser? {
        if (input == null || !input.tracked) return null
        val ray = input.ray() ?: return null
        val onPanel = target is Target.Inside || (gesture.pressed && target is Target.Outside)
        if (hit != null && onPanel) return Laser(ray.origin, hit.point, dim = false)
        // Misses the screen: a short dim stub, only while the controls are up (else nothing at all).
        return if (scene.panelSubmitted) Laser(ray.origin, ray.at(STUB_M), dim = true) else null
    }

    private fun cursor(hit: QuadHit?, target: Target, scene: Scene, input: HandInput?): Cursor? {
        if (hit == null || input == null) return null
        val onPanel = target is Target.Inside || (gesture.pressed && target is Target.Outside)
        if (!onPanel) return null
        val u = hit.u.coerceIn(0f, 1f)
        val v = hit.v.coerceIn(0f, 1f)
        return Cursor(scene.surface.poseAt(u, v, CURSOR_OFFSET_M), gesture.pressed || input.trigger >= PRESS)
    }

    private fun triggerStarts(trigger: Float, held: Boolean) = !held && trigger >= PRESS
    private fun triggerHeld(trigger: Float, held: Boolean) = if (held) trigger > RELEASE else trigger >= PRESS

    companion object {
        const val NS_PER_MS = 1_000_000L
        /** RayPointerGesture's press / release thresholds (for the hand switch and the cursor colour). */
        private const val PRESS = 0.6f
        private const val RELEASE = 0.35f
        /** As [RayPointerGesture] latches its DOWN point: the pull starts here, and one that takes longer is aiming. */
        private const val PULL_STARTS = 0.15f
        private const val PULL_MAX_NS = 150 * NS_PER_MS
        private const val NEVER = Long.MIN_VALUE
        const val BESIDE_MARGIN = 0.045f
        const val STUB_M = 0.3f
        const val CURSOR_OFFSET_M = 0.004f
    }
}
