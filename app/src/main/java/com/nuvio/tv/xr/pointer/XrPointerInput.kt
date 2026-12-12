package com.nuvio.tv.xr.pointer

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.inspector.WindowInspector
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.window.DialogWindowProvider
import com.nuvio.tv.xr.XrFeaturePolicy

/** Semantics a component sets to tell the tap layer it handles pointer input itself. */
object XrPointerSemantics {
    /**
     * Taps on (or inside) a node with this property are replayed to the view tree instead of being
     * turned into a semantics click; the tap layer still moves focus there. Set by the seek bar (H6).
     */
    val PointerPassthrough = SemanticsPropertyKey<Boolean>("NuvioXrPointerPassthrough")
}

/**
 * NuvioXR tap layer (task P1.2, hook H5; notes:ARCHITECTURE §5).
 *
 * TV Material clickables (`tvClickable`) have no pointer handling, so on a headset (controller laser
 * = touch/mouse events) nothing reacts to clicks. [install] wraps the activity window's
 * [Window.Callback] (and the window of every Compose `Dialog` the activity opens, since dialog
 * windows never route through the activity) with a layer that:
 * - turns a tap into "request focus + invoke the OnClick semantics action" of the clickable under
 *   the pointer, or replays the tap unchanged if nothing there is clickable;
 * - turns a long press into the OnLongClick action;
 * - lets drags through to the view tree, so lists scroll natively;
 * - moves focus to the clickable under a hovering pointer, under the rules of [XrHoverFocusPolicy]
 *   (intentional movement, key priority, dwell) and only to fully visible targets.
 *
 * No-op outside the xr flavor ([XrFeaturePolicy.isXr]); the pure rules live in XrPointerLogic.kt.
 */
object XrPointerInput {
    internal const val TAG = "NuvioXR"

    /**
     * Hook H5 (`MainActivity.onCreate`). Call after `super.onCreate`. [enabled] is only overridden by
     * instrumentation tests.
     */
    fun install(activity: Activity, enabled: Boolean = XrFeaturePolicy.isXr) {
        if (!enabled) return
        val window = activity.window ?: return
        XrPointerSession(activity).attach(window, onUserInteraction = activity::onUserInteraction)
    }
}

/** One per activity: wraps its window and the Compose dialog windows it opens. */
private class XrPointerSession(private val activity: Activity) {

    fun attach(window: Window, onUserInteraction: (() -> Unit)?) {
        val current = window.callback ?: return
        if (current is XrPointerWindowCallback) return
        val decor = window.decorView
        window.callback = XrPointerWindowCallback(current, XrTapLayer(decor, onUserInteraction, isActivityWindow = onUserInteraction != null))
        // A Compose dialog takes window focus from the window below it: look for new dialog windows
        // then (WindowInspector needs API 29; headsets are far above that).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            decor.viewTreeObserver.addOnWindowFocusChangeListener(
                ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                    if (!hasFocus) decor.post { attachToDialogs() }
                }
            )
        }
    }

    @SuppressLint("NewApi") // only reached on API 29+ (see attach)
    private fun attachToDialogs() {
        val roots = try {
            WindowInspector.getGlobalWindowViews()
        } catch (t: Throwable) {
            Log.w(XrPointerInput.TAG, "[pointer] cannot list windows: $t")
            return
        }
        for (root in roots) {
            if (!root.isAttachedToWindow) continue
            val provider = findDialogWindowProvider(root, depth = 0) ?: continue
            val dialogWindow = provider.window
            if (dialogWindow.callback is XrPointerWindowCallback) continue
            if (findActivity(root.context) !== activity) continue
            attach(dialogWindow, onUserInteraction = null)
            Log.d(XrPointerInput.TAG, "[pointer] tap layer attached to dialog window")
        }
    }

    private fun findDialogWindowProvider(view: View, depth: Int): DialogWindowProvider? {
        if (view is DialogWindowProvider) return view
        if (view !is ViewGroup || depth >= MAX_DIALOG_SEARCH_DEPTH) return null
        for (i in 0 until view.childCount) {
            findDialogWindowProvider(view.getChildAt(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun findActivity(context: Context?): Activity? {
        var c = context
        while (c != null) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }

    private companion object {
        // DecorView > LinearLayout > FrameLayout(content) > DialogLayout, with some slack.
        const val MAX_DIALOG_SEARCH_DEPTH = 6
    }
}

/** Forwards everything to [delegate] except touch and generic motion events, which go through [layer]. */
private class XrPointerWindowCallback(
    private val delegate: Window.Callback,
    private val layer: XrTapLayer,
) : Window.Callback by delegate {

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        layer.dispatchTouchEvent(event, delegate::dispatchTouchEvent)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        layer.dispatchGenericMotionEvent(event, delegate::dispatchGenericMotionEvent) { key ->
            delegate.dispatchKeyEvent(key)
        }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) layer.onKeyInput()
        val mapped = XrControllerMapping.mapKey(event.keyCode) ?: return delegate.dispatchKeyEvent(event)
        return delegate.dispatchKeyEvent(
            KeyEvent(event.downTime, event.eventTime, event.action, mapped, event.repeatCount, event.metaState)
        )
    }

    // Java default methods of Window.Callback: forward them explicitly.
    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int,
    ) = delegate.onProvideKeyboardShortcuts(data, menu, deviceId)

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) delegate.onPointerCaptureChanged(hasCapture)
    }
}

/** Per-window gesture handling: [XrTapClassifier] + semantics hit testing. Main thread only. */
private class XrTapLayer(
    private val decorView: View,
    private val onUserInteraction: (() -> Unit)?,
    private val isActivityWindow: Boolean,
) {
    private val stickRepeater = XrStickRepeater()
    private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val touchSlopPx = ViewConfiguration.get(decorView.context).scaledTouchSlop.toFloat()
    private val classifier = XrTapClassifier(touchSlopPx, longPressTimeoutMs)
    /** Only for the player bridge's pointer activity (P1.3); hover focus uses [hoverFocus]. */
    private val hoverGate = XrHoverGate(touchSlopPx)
    private val density = decorView.resources.displayMetrics.density
    private val tolerancePx = XrHoverFocusPolicy.TOLERANCE_DP * density
    private val hoverFocus = XrHoverFocusPolicy(
        slopPx = touchSlopPx,
        intentPx = XrHoverFocusPolicy.INTENT_DP * density,
        dwellMs = XrHoverFocusPolicy.DWELL_MS,
    )

    /** The node the pointer last focused and its unclipped bounds then, to notice content moving under the pointer. */
    private var anchorNode: SemanticsNode? = null
    private var anchorBounds: XrBounds? = null
    private var scheduledDwellAt = Long.MIN_VALUE
    private val dwellCheck = Runnable {
        scheduledDwellAt = Long.MIN_VALUE
        if (hoverFocus.pointerKnown) evaluateHover(hoverFocus.pointerX, hoverFocus.pointerY, SystemClock.uptimeMillis())
    }
    private var heldDown: MotionEvent? = null
    private val longPressCheck = Runnable { onLongPressTimeout() }

    fun dispatchTouchEvent(event: MotionEvent, deliver: (MotionEvent) -> Boolean): Boolean {
        val action = event.toPointerAction()
        if (action == XrPointerAction.DOWN) {
            cancelLongPressCheck()
            releaseHeldDown()
            hoverGate.reset()
            hoverFocus.onGestureStart()
            cancelDwellCheck()
        } else if (action == XrPointerAction.UP || action == XrPointerAction.CANCEL) {
            // Whatever the gesture did (a tap below may refine this with the node it focused), hover needs
            // fresh pointer movement before it takes focus again.
            hoverFocus.onGestureEnd(event.x, event.y)
            anchorNode = null
            anchorBounds = null
        }
        val decision = classifier.onEvent(action, event.x, event.y, event.eventTime)
        // Player controls: only a real drag counts as pointer activity; in-slop jitter inside a tap does not.
        if (isActivityWindow && XrControllerMapping.shouldNotifyPlayerOnTouch(action, decision)) {
            XrPlayerPointerBridge.onPointerActivity()
        }
        if (action == XrPointerAction.DOWN && isNonPrimaryMouseButton(event)) {
            classifier.passThrough()
            return deliver(event)
        }
        return when (decision) {
            XrTapClassifier.Decision.HOLD -> {
                if (action == XrPointerAction.DOWN) {
                    heldDown = MotionEvent.obtain(event)
                    decorView.postDelayed(longPressCheck, longPressTimeoutMs)
                }
                true
            }
            XrTapClassifier.Decision.PASS_THROUGH -> deliver(event)
            XrTapClassifier.Decision.START_PASS_THROUGH -> {
                cancelLongPressCheck()
                deliverHeldDown(deliver)
                deliver(event)
            }
            XrTapClassifier.Decision.SWALLOW -> {
                cancelLongPressCheck()
                releaseHeldDown()
                true
            }
            XrTapClassifier.Decision.TAP -> {
                cancelLongPressCheck()
                onTap(event, deliver)
            }
        }
    }

    fun dispatchGenericMotionEvent(
        event: MotionEvent,
        deliver: (MotionEvent) -> Boolean,
        sendKey: (KeyEvent) -> Boolean,
    ): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL && XrControllerMapping.isStickScroll(event.source)) {
            // Controller thumbstick (probe f): becomes D-pad presses; a mouse wheel is left alone.
            val dir = stickRepeater.onScroll(
                event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                event.eventTime,
            )
            if (dir != null) {
                onKeyInput()
                // Synthetic keys bypass ViewRootImpl, so leave touch mode ourselves (public API, no-op if already out).
                if (decorView.isInTouchMode) (decorView.findFocus() ?: decorView).requestFocusFromTouch()
                val now = SystemClock.uptimeMillis()
                sendKey(KeyEvent(now, now, KeyEvent.ACTION_DOWN, dir.keyCode, 0))
                sendKey(KeyEvent(now, now, KeyEvent.ACTION_UP, dir.keyCode, 0))
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (hoverGate.onHover(event.x, event.y) && isActivityWindow) XrPlayerPointerBridge.onPointerActivity()
                evaluateHover(event.x, event.y, event.eventTime)
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                hoverGate.reset()
                hoverFocus.onExit()
                cancelDwellCheck()
            }
        }
        return deliver(event)
    }

    private fun onTap(up: MotionEvent, deliver: (MotionEvent) -> Boolean): Boolean {
        val x = classifier.downX
        val y = classifier.downY
        val target = hitTest(x, y) { path -> XrPointerHitTest.resolveTap(path, ::traitsOf) }
            ?: XrPointerHitTest.TapTarget.None
        return when (target) {
            is XrPointerHitTest.TapTarget.Click -> {
                releaseHeldDown()
                onUserInteraction?.invoke()
                if (isActivityWindow) XrPlayerPointerBridge.onPointerActivity()
                target.focus?.let {
                    requestFocus(it)
                    setAnchorNode(it)
                }
                val handled = target.click.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                Log.d(XrPointerInput.TAG, "[pointer] tap click ${describe(target.click)} handled=$handled")
                true
            }
            is XrPointerHitTest.TapTarget.Disabled -> {
                releaseHeldDown()
                onUserInteraction?.invoke()
                Log.d(XrPointerInput.TAG, "[pointer] tap on disabled ${describe(target.node)}")
                true
            }
            is XrPointerHitTest.TapTarget.Passthrough -> {
                target.focus?.let(::requestFocus)
                Log.d(XrPointerInput.TAG, "[pointer] tap replayed to pointer-aware ${describe(target.node)}")
                deliverHeldDown(deliver)
                deliver(up)
            }
            XrPointerHitTest.TapTarget.None -> {
                if (isActivityWindow) XrPlayerPointerBridge.onBackgroundTap()
                deliverHeldDown(deliver)
                deliver(up)
            }
        }
    }

    private fun onLongPressTimeout() {
        if (!classifier.isLongPressDue(SystemClock.uptimeMillis())) return
        val node = hitTest(classifier.downX, classifier.downY) { path ->
            XrPointerHitTest.resolveLongClick(path, ::traitsOf)
        } ?: return
        classifier.consume()
        releaseHeldDown()
        onUserInteraction?.invoke()
        if (traitsOf(node).canRequestFocus) requestFocus(node)
        val handled = node.config.getOrNull(SemanticsActions.OnLongClick)?.action?.invoke()
        Log.d(XrPointerInput.TAG, "[pointer] long click ${describe(node)} handled=$handled")
    }

    /** Key input in this window (real key or stick-derived D-pad): keys take priority over hover focus. */
    fun onKeyInput() {
        hoverFocus.onKey()
        anchorNode = null
        anchorBounds = null
        cancelDwellCheck()
    }

    /**
     * A hover event (or the dwell timer) at ([x], [y]): maybe move focus there, see [XrHoverFocusPolicy].
     * Never while this window lacks window focus (a dialog or overlay opened above it, possibly after the
     * dwell timer was scheduled): focusing a node behind it could scroll content the user can't see.
     */
    private fun evaluateHover(x: Float, y: Float, nowMs: Long) {
        val node = hoverFocus.onHover(
            x = x,
            y = y,
            nowMs = nowMs,
            anchorContentMoved = anchorContentMoved(),
            resolve = {
                if (!decorView.hasWindowFocus()) {
                    null
                } else {
                    hitTest(x, y) { path -> XrPointerHitTest.resolveHoverFocus(path, ::traitsOf) }
                        ?.takeIf(::isFullyVisible)
                }
            },
            keyOf = { it.id },
        )
        if (node != null) {
            requestFocus(node)
            hoverFocus.onPointerFocus(x, y)
            setAnchorNode(node)
            Log.d(XrPointerInput.TAG, "[pointer] hover focus ${describe(node)}")
        }
        val deadline = hoverFocus.dwellDeadlineMs
        if (deadline == null) {
            cancelDwellCheck()
        } else if (deadline != scheduledDwellAt) {
            decorView.removeCallbacks(dwellCheck)
            scheduledDwellAt = deadline
            decorView.postDelayed(dwellCheck, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }
    }

    private fun cancelDwellCheck() {
        decorView.removeCallbacks(dwellCheck)
        scheduledDwellAt = Long.MIN_VALUE
    }

    private fun setAnchorNode(node: SemanticsNode) {
        anchorNode = node
        anchorBounds = unclippedBounds(node)
    }

    /** Whether the node the pointer last focused moved (scrolled, or left the screen) since then. */
    private fun anchorContentMoved(): Boolean {
        val node = anchorNode ?: return false
        val before = anchorBounds
        val now = unclippedBounds(node)
        val moved = before == null || now == null || XrHoverFocusPolicy.centerMoved(before, now, tolerancePx)
        // The policy keeps the flag until the next anchor; drop the reference to the (maybe stale) node.
        if (moved) {
            anchorNode = null
            anchorBounds = null
        }
        return moved
    }

    /** Partly clipped targets (cut off by a list's viewport) never take hover focus: focusing them would scroll. */
    private fun isFullyVisible(node: SemanticsNode): Boolean {
        val coords = node.layoutInfo.takeIf { it.isAttached }?.coordinates?.takeIf { it.isAttached } ?: return false
        val root = coords.findRootCoordinates()
        return XrHoverFocusPolicy.isFullyVisible(
            clipped = root.localBoundingBoxOf(coords, clipBounds = true).toXrBounds(),
            full = root.localBoundingBoxOf(coords, clipBounds = false).toXrBounds(),
            tolerancePx = tolerancePx,
        )
    }

    private fun unclippedBounds(node: SemanticsNode): XrBounds? {
        val coords = node.layoutInfo.takeIf { it.isAttached }?.coordinates?.takeIf { it.isAttached } ?: return null
        return coords.findRootCoordinates().localBoundingBoxOf(coords, clipBounds = false).toXrBounds()
    }

    private fun Rect.toXrBounds() = XrBounds(left, top, right, bottom)

    /**
     * Runs [resolve] on the hit path of every Compose root in this window, topmost root first, and
     * returns the first non-null answer (a [XrPointerHitTest.TapTarget.None] counts as no answer).
     */
    private fun <T : Any> hitTest(x: Float, y: Float, resolve: (List<SemanticsNode>) -> T?): T? {
        val roots = ArrayList<ViewRootForTest>()
        collectComposeRoots(decorView, roots)
        for (i in roots.indices.reversed()) {
            val root = roots[i]
            val semanticsRoot = try {
                root.semanticsOwner.unmergedRootSemanticsNode
            } catch (t: Throwable) {
                Log.w(XrPointerInput.TAG, "[pointer] semantics unavailable: $t")
                continue
            }
            val path = XrPointerHitTest.hitPath(
                root = semanticsRoot,
                x = x,
                y = y,
                bounds = { node ->
                    val r = node.boundsInWindow
                    XrBounds(r.left, r.top, r.right, r.bottom)
                },
                children = { node -> node.children },
            )
            if (path.isEmpty()) continue
            val answer = resolve(path) ?: continue
            if (answer == XrPointerHitTest.TapTarget.None) continue
            return answer
        }
        return null
    }

    @SuppressLint("VisibleForTests") // ViewRootForTest is the public marker of Compose root views.
    private fun collectComposeRoots(view: View, out: MutableList<ViewRootForTest>) {
        if (!view.isShown) return
        if (view is ViewRootForTest) {
            out.add(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectComposeRoots(view.getChildAt(i), out)
        }
    }

    private fun requestFocus(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
    }

    private fun deliverHeldDown(deliver: (MotionEvent) -> Boolean) {
        val down = heldDown ?: return
        heldDown = null
        deliver(down)
        down.recycle()
    }

    private fun releaseHeldDown() {
        heldDown?.recycle()
        heldDown = null
    }

    private fun cancelLongPressCheck() {
        decorView.removeCallbacks(longPressCheck)
    }

    private fun isNonPrimaryMouseButton(event: MotionEvent): Boolean =
        event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE &&
            event.buttonState != 0 &&
            event.buttonState and MotionEvent.BUTTON_PRIMARY == 0

    private fun MotionEvent.toPointerAction(): XrPointerAction = when (actionMasked) {
        MotionEvent.ACTION_DOWN -> XrPointerAction.DOWN
        MotionEvent.ACTION_POINTER_DOWN -> XrPointerAction.POINTER_DOWN
        MotionEvent.ACTION_MOVE -> XrPointerAction.MOVE
        MotionEvent.ACTION_POINTER_UP -> XrPointerAction.POINTER_UP
        MotionEvent.ACTION_UP -> XrPointerAction.UP
        MotionEvent.ACTION_CANCEL -> XrPointerAction.CANCEL
        else -> XrPointerAction.OTHER
    }

    private fun traitsOf(node: SemanticsNode): XrNodeTraits {
        val c = node.config
        return XrNodeTraits(
            hasClick = SemanticsActions.OnClick in c,
            hasLongClick = SemanticsActions.OnLongClick in c,
            canRequestFocus = SemanticsActions.RequestFocus in c,
            isFocused = c.getOrNull(SemanticsProperties.Focused) == true,
            isDisabled = SemanticsProperties.Disabled in c,
            pointerPassthrough = c.getOrNull(XrPointerSemantics.PointerPassthrough) == true,
        )
    }

    private fun describe(node: SemanticsNode): String {
        val c = node.config
        val label = c.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
            ?: c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
            ?: c.getOrNull(SemanticsProperties.TestTag)
        return "#${node.id}" + (label?.let { " \"${it.take(40)}\"" } ?: "")
    }
}
