package com.nuvio.tv.xr.probe

import android.os.Handler
import android.os.Looper
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.diag.Distribution
import com.nuvio.xr.runtime.diag.ProbeStatus
import com.nuvio.xr.runtime.input.PanelPointer
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.QuadHitTest
import com.nuvio.xr.runtime.math.Ray
import com.nuvio.xr.runtime.math.Vec3
import com.nuvio.xr.runtime.panel.XrPanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Probe d (PROBE-ONLY around reusable parts): a Compose test screen in a [XrPanel] (VirtualDisplay + Presentation →
 * external texture → quad), driven by ray → [QuadHitTest] → [PanelPointer] → MotionEvent injection.
 *
 * Phase 1 (automated): synthetic rays from a fixed "hand" position aimed at the button / slider / list go through the
 * exact same per-frame path as the controller (only the ray source differs): click, slider drag, list drag-scroll.
 * Phase 2 (needs a person): the real controller aim pose + trigger drive the panel for `durationS` (default 20 s).
 * Latency: injection → panel frame arrival → latch → predicted display.
 */
class PanelProbe(host: ProbeHost) : BaseImmersiveProbe(host, "d", "Compose panel via VirtualDisplay, ray → MotionEvent") {

    private class Step(val ray: Ray, val trigger: Float, val targetX: Float, val targetY: Float)

    private val main = Handler(Looper.getMainLooper())
    private val steps = ConcurrentLinkedQueue<Step>()
    private val state = PanelTestState()
    private var panel: XrPanel? = null
    private val pointer = PanelPointer(WIDTH_PX, HEIGHT_PX)
    private val panelPose = Pose(Vec3(0f, 0f, -PANEL_DISTANCE))

    // Render-thread counters (read after the phases).
    @Volatile private var source = "synthetic"
    @Volatile private var controllerFrames = 0
    @Volatile private var activeFrames = 0
    @Volatile private var poseFrames = 0
    @Volatile private var panelHitFrames = 0
    @Volatile private var controllerDowns = 0
    @Volatile private var controllerUps = 0
    @Volatile private var maxAimErrorPx = 0f
    private val hopMs = ArrayList<Double>()          // event (render thread) → injected (main thread)
    private val pendingMarks = ArrayList<LongArray>() // [injectNs, arrivalNs, latchNs, displayNs]
    private val resolvedMarks = ArrayList<LongArray>()

    override suspend fun run(): String {
        val texture = createTexture(WIDTH_PX, HEIGHT_PX) ?: run {
            recorder.check("external texture", ProbeStatus.FAIL, "texture not created")
            return "no external texture"
        }
        val created = runCatching { createPanel(texture) }
        if (created.isFailure) {
            val e = created.exceptionOrNull()!!
            recorder.check("VirtualDisplay + Presentation", ProbeStatus.FAIL, "${e.javaClass.simpleName}: ${e.message}")
            return "panel creation failed: ${e.javaClass.simpleName}"
        }
        session.setQuad(XrQuad(
            PANEL_QUAD, panelPose, PANEL_W, PANEL_H, XrQuad.Content.EXTERNAL_TEXTURE, texture.id,
            contentWidthPx = WIDTH_PX, contentHeightPx = HEIGHT_PX, layerFilter = contentFilter,
        ))
        session.frameListener = XrImmersiveSession.FrameListener { frame -> onFrame(frame, texture) }

        val ready = withTimeoutOrNull(5_000) {
            while (texture.framesLatched == 0L || state.buttonBounds == null || state.sliderBounds == null ||
                state.listBounds == null) delay(50)
            true
        } == true
        recorder.check("VirtualDisplay + Presentation render to the quad", ready,
            "frames latched ${texture.framesLatched}, layout known ${state.buttonBounds != null}")
        if (!ready) return "panel did not render"
        recorder.metric("panel", linkedMapOf("widthPx" to WIDTH_PX, "heightPx" to HEIGHT_PX, "dpi" to DPI,
            "quadM" to "${PANEL_W}x$PANEL_H", "distanceM" to PANEL_DISTANCE))

        // --- Phase 1: synthetic rays through the real per-frame path ---
        val button = state.buttonBounds!!
        val clicksBefore = state.clicks
        val clickMarks = markCount()
        runSteps(press(button.center.x, button.center.y))
        delay(700)
        val clicked = state.clicks - clicksBefore
        recorder.check("synthetic click on button", clicked == 1, "clicks +$clicked")

        val slider = state.sliderBounds!!
        val sliderChangesBefore = state.sliderChanges
        val y = slider.center.y
        runSteps(drag(slider.left + slider.width * 0.2f, y, slider.left + slider.width * 0.8f, y, 30))
        delay(500)
        val sliderValue = state.slider
        val sliderChanges = state.sliderChanges - sliderChangesBefore
        recorder.check("synthetic drag on slider", sliderValue in 0.7f..0.95f && sliderChanges >= 10,
            "value %.3f after drag 20%%→80%% of the track, %d changes".format(sliderValue, sliderChanges))

        val list = state.listBounds!!
        val scrollBefore = state.listScrollPx()
        runSteps(drag(list.center.x, list.center.y + 90f, list.center.x, list.center.y - 210f, 20))
        delay(1_200)
        val scrolled = state.listScrollPx() - scrollBefore
        recorder.check("synthetic drag-scroll on list", scrolled >= 150,
            "scrolled $scrolled px (first visible row ${state.listState.firstVisibleItemIndex})")
        recorder.check("hit-test accuracy", maxAimErrorPx < 1.0f, "max error %.3f px between aimed and hit pixel".format(maxAimErrorPx))

        val latency = latencySummary(clickMarks)
        recorder.metric("syntheticLatency", latency)

        // --- Phase 2: real controller ---
        val seconds = host.request.durationS ?: 20
        source = "controller"
        main.post { state.source = "controller (aim + trigger)" }
        val beforeClicks = state.clicks
        val beforeSlider = state.sliderChanges
        val beforeScroll = state.listScrollPx()
        val marksBefore = markCount()
        controllerFrames = 0; activeFrames = 0; poseFrames = 0; panelHitFrames = 0; controllerDowns = 0; controllerUps = 0
        recorder.event("controllerPhase", "${seconds}s")
        delay(seconds * 1_000L)
        val controller = linkedMapOf(
            "seconds" to seconds,
            "interactionProfiles" to mapOf("left" to interactionProfiles.first, "right" to interactionProfiles.second),
            "frames" to controllerFrames,
            "framesControllerActive" to activeFrames,
            "framesPoseValid" to poseFrames,
            "framesRayOnPanel" to panelHitFrames,
            "downs" to controllerDowns,
            "ups" to controllerUps,
            "clicks" to state.clicks - beforeClicks,
            "sliderChanges" to state.sliderChanges - beforeSlider,
            "scrolledPx" to state.listScrollPx() - beforeScroll,
            "latency" to latencySummary(marksBefore),
        )
        recorder.metric("controllerPhase", controller)
        if (activeFrames == 0) {
            recorder.check("controller ray input", ProbeStatus.SKIPPED,
                "no active controller during the ${seconds}s window (nobody in the headset / controllers asleep)")
        } else {
            recorder.check("controller ray input", controllerDowns > 0 && panelHitFrames > 0,
                "active $activeFrames frames, ray on panel $panelHitFrames, presses $controllerDowns, clicks ${controller["clicks"]}")
        }
        recorder.metric("layers", layerMetrics())
        recorder.needsUser("Probe d: run with `durationS` 60, point a controller at the panel (white cursor dot " +
            "follows the ray), pull the trigger on 'Click me' (counter +1), drag the slider, drag the list up/down; " +
            "the panel text is crisp and readable at 1.5 m.")
        cleanup()
        return "synthetic click ${if (clicked == 1) "ok" else "FAILED"}, slider %.2f, list scrolled %d px; ".format(sliderValue, scrolled) +
            "latency inject→display p50 ${(latency["injectToDisplayMs"] as? Distribution)?.p50?.let { "%.1f".format(it) } ?: "-"} ms; " +
            "controller frames active $activeFrames"
    }

    private fun createPanel(texture: XrExternalTexture) {
        val activity = host.activity
        val xrPanel = XrPanel(activity, texture, WIDTH_PX, HEIGHT_PX, DPI)
        panel = xrPanel
        val view = ComposeView(xrPanel.presentation.context).apply {
            setViewTreeLifecycleOwner(activity)
            setViewTreeViewModelStoreOwner(activity)
            setViewTreeSavedStateRegistryOwner(activity)
            setContent { PanelTestScreen(state) }
        }
        xrPanel.show(view)
        texture.onFrameAvailable = { arrivalNs -> onPanelFrameArrived(arrivalNs) }
    }

    /** Render thread. */
    private fun onFrame(frame: XrImmersiveSession.XrFrame, texture: XrExternalTexture) {
        frame.latches.firstOrNull { it.textureId == texture.id }?.let { onPanelLatched(it.latchNs, it.displayNs, it.arrivalNs) }
        val nowNs = System.nanoTime()
        val step = steps.poll()
        val ray: Ray?
        val trigger: Float
        if (step != null) {
            ray = step.ray
            trigger = step.trigger
        } else {
            if (source != "controller") return
            controllerFrames++
            val c = frame.controllers
            val hand = when {
                c.right.active && c.right.poseValid -> c.right
                c.left.active && c.left.poseValid -> c.left
                else -> if (c.right.active) c.right else c.left
            }
            if (hand.active) activeFrames++
            if (hand.poseValid) poseFrames++
            ray = hand.ray()
            trigger = hand.trigger
        }
        val hit = ray?.let { QuadHitTest.intersect(it, panelPose, PANEL_W, PANEL_H) }
        if (step != null && hit != null && step.targetX >= 0f) {
            val err = sqrt(sq(hit.pixelX(WIDTH_PX) - step.targetX) + sq(hit.pixelY(HEIGHT_PX) - step.targetY))
            maxAimErrorPx = max(maxAimErrorPx, err)
        }
        if (step == null && hit?.inside == true) panelHitFrames++
        updateCursor(hit, pointer.pressed || trigger >= 0.6f)
        val events = pointer.update(hit, trigger, nowNs)
        for (event in events) {
            if (step == null && event.action == PanelPointer.Action.DOWN) controllerDowns++
            if (step == null && event.action == PanelPointer.Action.UP) controllerUps++
            main.post { inject(event) }
        }
    }

    /** Main thread. */
    private fun inject(event: PanelPointer.Event) {
        val p = panel ?: return
        val injectNs = System.nanoTime()
        synchronized(hopMs) { hopMs += (injectNs - event.timeNs) / 1e6 }
        p.dispatch(event)
        if (event.action == PanelPointer.Action.DOWN || event.action == PanelPointer.Action.UP) {
            synchronized(pendingMarks) { pendingMarks += longArrayOf(injectNs, 0, 0, 0) }
        }
    }

    // First panel frame arriving after an injection, then its latch and predicted display time.
    private fun onPanelFrameArrived(arrivalNs: Long) = synchronized(pendingMarks) {
        pendingMarks.forEach { if (it[1] == 0L && arrivalNs >= it[0]) it[1] = arrivalNs }
    }

    private fun onPanelLatched(latchNs: Long, displayNs: Long, arrivalNs: Long) = synchronized(pendingMarks) {
        val done = pendingMarks.filter { it[1] != 0L && arrivalNs >= it[1] }
        done.forEach { it[2] = latchNs; it[3] = displayNs }
        pendingMarks.removeAll(done.toSet())
        resolvedMarks += done
    }

    private fun markCount(): Int = synchronized(pendingMarks) { resolvedMarks.size }

    private fun latencySummary(fromIndex: Int): Map<String, Any?> {
        val marks = synchronized(pendingMarks) { resolvedMarks.drop(fromIndex) }
        val hops = synchronized(hopMs) { hopMs.toList() }
        return linkedMapOf(
            "samples" to marks.size,
            "frameToInjectMs" to Distribution.of(hops),
            "injectToPanelFrameMs" to Distribution.of(marks.map { (it[1] - it[0]) / 1e6 }),
            "injectToLatchMs" to Distribution.of(marks.map { (it[2] - it[0]) / 1e6 }),
            "injectToDisplayMs" to Distribution.of(marks.map { (it[3] - it[0]) / 1e6 }),
        )
    }

    private fun updateCursor(hit: com.nuvio.xr.runtime.math.QuadHit?, pressed: Boolean) {
        if (hit == null || (!hit.inside && !pointer.pressed)) {
            session.setQuad(cursorQuad(panelPose, false, pressed))
            return
        }
        val u = hit.u.coerceIn(0f, 1f)
        val v = hit.v.coerceIn(0f, 1f)
        val point = QuadHitTest.pointOnQuad(panelPose, PANEL_W, PANEL_H, u, v) + Vec3(0f, 0f, 0.004f)
        session.setQuad(cursorQuad(Pose(point, panelPose.orientation), true, pressed))
    }

    private fun cursorQuad(pose: Pose, visible: Boolean, pressed: Boolean) = XrQuad(
        CURSOR_QUAD, pose, 0.016f, 0.016f, XrQuad.Content.SOLID,
        color = if (pressed) XrQuad.Rgba(1f, 0.35f, 0.2f) else XrQuad.Rgba(1f, 1f, 1f),
        zOrder = 1, visible = visible,
    )

    // --- synthetic ray scripts (pixel targets on the panel) ---

    private fun rayTo(px: Float, py: Float): Ray =
        Ray.through(HAND, QuadHitTest.pointOnQuad(panelPose, PANEL_W, PANEL_H, px / WIDTH_PX, py / HEIGHT_PX))

    private fun press(x: Float, y: Float): List<Step> =
        List(3) { Step(rayTo(x, y), 0f, x, y) } + List(3) { Step(rayTo(x, y), 1f, x, y) } + List(3) { Step(rayTo(x, y), 0f, x, y) }

    private fun drag(x0: Float, y0: Float, x1: Float, y1: Float, frames: Int): List<Step> {
        val out = ArrayList<Step>()
        repeat(2) { out += Step(rayTo(x0, y0), 0f, x0, y0) }
        repeat(2) { out += Step(rayTo(x0, y0), 1f, x0, y0) }
        for (i in 1..frames) {
            val t = i.toFloat() / frames
            val x = x0 + (x1 - x0) * t
            val y = y0 + (y1 - y0) * t
            out += Step(rayTo(x, y), 1f, x, y)
        }
        repeat(2) { out += Step(rayTo(x1, y1), 0f, x1, y1) }
        return out
    }

    private suspend fun runSteps(list: List<Step>) {
        steps.addAll(list)
        withTimeoutOrNull(5_000) { while (steps.isNotEmpty()) delay(20) }
        delay(100)
    }

    override fun cleanup() {
        session.frameListener = null
        steps.clear()
        panel?.let { p ->
            p.texture.onFrameAvailable = null
            p.release()
        }
        panel = null
        session.removeQuad(PANEL_QUAD)
        session.removeQuad(CURSOR_QUAD)
    }

    private fun sq(v: Float) = v * v

    private companion object {
        const val WIDTH_PX = 1280
        const val HEIGHT_PX = 720
        const val DPI = 240
        const val PANEL_W = 1.6f
        const val PANEL_H = 0.9f
        const val PANEL_DISTANCE = 1.5f
        const val PANEL_QUAD = 20
        const val CURSOR_QUAD = 21
        /** Synthetic "right hand" position (app space, m): below-right of the head. */
        val HAND = Vec3(0.18f, -0.3f, -0.15f)
    }
}
