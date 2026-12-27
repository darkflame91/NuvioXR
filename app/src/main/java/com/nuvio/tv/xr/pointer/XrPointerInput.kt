package com.nuvio.tv.xr.pointer

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyCharacterMap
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
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.window.DialogWindowProvider
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.xr.XrFeaturePolicy
import com.nuvio.tv.xr.player.XrPlayerControlsLink

/** Semantics a component sets to tell the tap layer it handles pointer input itself. */
object XrPointerSemantics {
    /**
     * Taps on (or inside) a node with this property are replayed to the view tree instead of being
     * turned into a semantics click; the tap layer still moves focus there. Set by the seek bar (H6).
     */
    val PointerPassthrough = SemanticsPropertyKey<Boolean>("NuvioXrPointerPassthrough")

    /** P6.8c: a dialog drawn over the player: the menu a click may be beside of is its content only. */
    val Modal = SemanticsPropertyKey<Boolean>("NuvioXrModal")

    /** P6.8c: our button that closes a menu: not a part of the menu, so a near miss closes it too. */
    val LeavesMenu = SemanticsPropertyKey<Boolean>("NuvioXrLeavesMenu")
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
 * - turns a long press into the OnLongClick action or, when that does not handle it, into a held DPAD_CENTER
 *   on the clickable under the pointer, so key long-press menus open as on a TV ([XrKeyLongPress], P1.4f);
 * - lets drags through to the view tree, so lists scroll natively;
 * - moves focus to the clickable under a hovering pointer, under the rules of [XrHoverFocusPolicy]
 *   (intentional movement, key priority) and only to fully visible targets; such a focus never scrolls a
 *   list ([XrHoverScrollGuard], P1.4e);
 * - passes stick / mouse-wheel SCROLL through to Compose, so the scrollable under the pointer scrolls, and
 *   keeps hover focus off until the pointer moves 48 dp after it (P1.4d);
 * - right after D-pad key navigation (pointer not moved 48 dp since), turns a tap or long press into a
 *   DPAD_CENTER press or hold on the focused control instead ([XrFocusSelect], P1.4c). Quest controllers
 *   send no D-pad keys in the 2D window, so there selection is by pointer only.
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

    /**
     * P2.5b (ARCHITECTURE-input.md §5.9.1, D66): wraps [window] (the immersive controls panel's Presentation window)
     * with the same tap layer, for events the app injects through `window.callback` itself. No dialog tracking.
     * - [activityWindow]: the window hosts the player controls, so the player bridge gets pointer activity and
     *   background taps as in the activity window (P1.3).
     * - [assumeWindowFocus]: the window never gets window focus (a Presentation on a private VirtualDisplay), so treat
     *   it as focused (otherwise hover focus, focus-select and the long OK press would stay off), and leave touch mode
     *   before each injected key (the injected events bypass ViewRootImpl, which does that for real keys).
     * Returns false if nothing was installed (not xr, no callback, already wrapped).
     */
    fun installOnWindow(
        window: Window,
        activityWindow: Boolean = true,
        assumeWindowFocus: Boolean = true,
        enabled: Boolean = XrFeaturePolicy.isXr,
    ): Boolean {
        if (!enabled) return false
        val current = window.callback ?: return false
        if (current is XrPointerWindowCallback) return false
        val layer = XrTapLayer(
            decorView = window.decorView,
            onUserInteraction = null,
            isActivityWindow = activityWindow,
            sendKey = { key -> current.dispatchKeyEvent(key) },
            assumeWindowFocus = assumeWindowFocus,
        )
        window.callback = XrPointerWindowCallback(current, layer)
        return true
    }
}

/** P6.7b: whether log lines may name what is on screen (upstream's debug build type is not debuggable here). */
private val LOG_PRIVATE = BuildConfig.BUILD_TYPE == "debug"

private fun failure(t: Throwable): String = if (LOG_PRIVATE) t.toString() else t.javaClass.simpleName

/** One per activity: wraps its window and the Compose dialog windows it opens. */
private class XrPointerSession(private val activity: Activity) {

    fun attach(window: Window, onUserInteraction: (() -> Unit)?) {
        val current = window.callback ?: return
        if (current is XrPointerWindowCallback) return
        val decor = window.decorView
        val layer = XrTapLayer(
            decorView = decor,
            onUserInteraction = onUserInteraction,
            isActivityWindow = onUserInteraction != null,
            sendKey = { key -> current.dispatchKeyEvent(key) },
        )
        window.callback = XrPointerWindowCallback(current, layer,
            XrWindowInputLines(if (onUserInteraction != null) "activity" else "dialog"))
        // A dialog opened by a focus-select must not leave the key anchor armed: disarm on window-focus loss.
        decor.viewTreeObserver.addOnWindowFocusChangeListener(
            ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> if (!hasFocus) layer.onWindowFocusLost() }
        )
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
            Log.w(XrPointerInput.TAG, "[pointer] cannot list windows: ${failure(t)}")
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
    /** P6.6: null for the theater's panel, whose events are our own. */
    private val inputLog: XrWindowInputLines? = null,
) : Window.Callback by delegate {
    /** P2.14: not for the theater's panel. */
    private val backAfterExit = inputLog?.let { com.nuvio.tv.xr.player.XrBackAfterExit() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        inputLog?.let { XrWindowInputLog.motion(it, event) }
        return layer.dispatchTouchEvent(event, delegate::dispatchTouchEvent)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        inputLog?.let { XrWindowInputLog.motion(it, event) }
        return layer.dispatchGenericMotionEvent(event, delegate::dispatchGenericMotionEvent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        inputLog?.let { XrWindowInputLog.key(it, event) }
        val mapped = XrControllerMapping.mapKey(event.keyCode)
        if (backAfterExit?.drops(mapped ?: event.keyCode, event.action, event.repeatCount, event.downTime) == true) {
            if (event.action == KeyEvent.ACTION_DOWN) Log.i(XrPointerInput.TAG, "[window2d] BACK dropped: the film was only just left")
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) layer.onKeyInput(XrFocusSelect.keyArmsFocusSelect(mapped ?: event.keyCode))
        if (mapped == null) return delegate.dispatchKeyEvent(event)
        return delegate.dispatchKeyEvent(
            KeyEvent(event.downTime, event.eventTime, event.action, mapped, event.repeatCount, event.metaState)
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (hasFocus) backAfterExit?.onFocus(SystemClock.uptimeMillis())
        delegate.onWindowFocusChanged(hasFocus)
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

/**
 * Per-window gesture handling: [XrTapClassifier] + semantics hit testing. Main thread only. [sendKey] delivers
 * a synthetic key to this window's original callback (bypassing the key remap and [onKeyInput]).
 */
private class XrTapLayer(
    private val decorView: View,
    private val onUserInteraction: (() -> Unit)?,
    private val isActivityWindow: Boolean,
    private val sendKey: (KeyEvent) -> Boolean,
    /** P2.5b panel window: never has window focus; treated as focused, keys leave touch mode ([XrPointerInput.installOnWindow]). */
    private val assumeWindowFocus: Boolean = false,
) {
    /** P1.4d: rate limit for the player bridge's pointer activity from scroll events. */
    private val scrollActivity = XrScrollActivityGate()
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

    /** P1.4c: at this gesture's DOWN a D-pad navigation key anchor was active nearby ([XrHoverFocusPolicy.tapSelectsFocus]). */
    private var selectArmedAtDown = false
    /**
     * P1.4c: the focused node at an armed DOWN. Quest trigger presses are touchscreen events, which put the window
     * in touch mode before they reach us; a node that is not focusable in touch mode (foundation `clickable`) may
     * lose focus before the UP, so the select falls back to this node (TV Material surfaces keep focus anyway).
     */
    private var focusedAtDown: SemanticsNode? = null
    /**
     * downTime of the DPAD_CENTER held by a long press, until the gesture ends: on the focused node after D-pad
     * navigation (P1.4c), or on the clickable under the pointer when its OnLongClick did not handle it (P1.4f).
     */
    private var heldSelectDownTime = NO_HELD_SELECT
    /** Whether releasing the held DPAD_CENTER re-arms the P1.4c key anchor (true only for a P1.4c hold). */
    private var heldSelectRearms = false

    /** P2.12: only the theater's panel shows a cursor of ours. */
    private val panelHover = if (assumeWindowFocus) XrPanelHover.also { it.onAttach(density) } else null

    fun dispatchTouchEvent(event: MotionEvent, deliver: (MotionEvent) -> Boolean): Boolean {
        val action = event.toPointerAction()
        if (action == XrPointerAction.DOWN) {
            finishHeldSelect(canceled = true) // the previous gesture never ended
            cancelLongPressCheck()
            releaseHeldDown()
            hoverGate.reset()
            selectArmedAtDown = hoverFocus.tapSelectsFocus(event.x, event.y)
            focusedAtDown = if (selectArmedAtDown) findFocusedNode() else null
            hoverFocus.onGestureStart()
            cancelDwellCheck()
            // P1.4e: a tap may focus (and click) here; that focus scrolls into view as upstream intends.
            XrHoverScrollGuard.onNonHoverInput()
        } else if (action == XrPointerAction.UP || action == XrPointerAction.CANCEL) {
            // Whatever the gesture did (a tap below may refine this with the node it focused), hover needs
            // fresh pointer movement before it takes focus again.
            hoverFocus.onGestureEnd(event.x, event.y)
            anchorNode = null
            anchorBounds = null
            // A long press held DPAD_CENTER on the focused node: release it (and re-arm the key anchor).
            finishHeldSelect(canceled = action == XrPointerAction.CANCEL)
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
        val handled = when (decision) {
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
        if (action == XrPointerAction.UP || action == XrPointerAction.CANCEL) focusedAtDown = null
        return handled
    }

    fun dispatchGenericMotionEvent(
        event: MotionEvent,
        deliver: (MotionEvent) -> Boolean,
    ): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL && XrControllerMapping.isPointerScroll(event.source)) {
            // P1.4d: controller thumbstick (probe f) or mouse wheel. Compose scrollables handle SCROLL at the
            // pointer position natively (smoothed wheel scrolling), so deliver it unchanged; focus never moves.
            // The content under the pointer is now moving: hover must not focus (and bring-into-view) there.
            onScrollInput(event.x, event.y)
            val handled = deliver(event)
            if (isActivityWindow && scrollActivity.onScroll(event.eventTime)) {
                // Player: stick = pointer activity (shows the controls, or keeps them up); a no-op elsewhere.
                XrPlayerPointerBridge.onPointerActivity()
                val kind = if (XrControllerMapping.isStickScroll(event.source)) "stick" else "wheel"
                Log.d(XrPointerInput.TAG, "[pointer] $kind scroll handled=$handled")
            }
            return handled
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (hoverGate.onHover(event.x, event.y) && isActivityWindow) XrPlayerPointerBridge.onPointerActivity()
                evaluateHover(event.x, event.y, event.eventTime)
                if (panelHover?.needsLook(event.x, event.y, SystemClock.uptimeMillis()) == true) {
                    val target = hitTest(event.x, event.y) { path -> XrPointerHitTest.resolveClickable(path, ::traitsOf) }
                    noteHover(target, event.x, event.y)
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                panelHover?.onExit()
                hoverGate.reset()
                hoverFocus.onExit()
                cancelDwellCheck()
            }
        }
        return deliver(event)
    }

    private fun onTap(up: MotionEvent, deliver: (MotionEvent) -> Boolean): Boolean {
        if (selectArmedAtDown) {
            val focused = focusedSelectTarget()
            if (focused != null) {
                // P1.4c: D-pad navigation then trigger (or X) = select the focused node, like DPAD_CENTER.
                beginFocusedSelect(focused, "tap")
                onKeyInput(selectsFocus = true)
                sendKeyPress(KeyEvent.KEYCODE_DPAD_CENTER)
                return true
            }
        }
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
                // P6.8c: beside an open menu a click is BACK (bare hands have no other way out); on an empty spot of the
                // menu it stays what it was.
                val menu = isActivityWindow && XrPlayerControlsLink.menuClosesOutside()
                if (menu && !onMenu(x, y)) {
                    releaseHeldDown()
                    onUserInteraction?.invoke()
                    Log.i(XrPointerInput.TAG, "[pointer] tap beside the menu closes it")
                    XrPlayerControlsLink.closeTop()
                    return true
                }
                if (isActivityWindow && !menu) XrPlayerPointerBridge.onBackgroundTap()
                deliverHeldDown(deliver)
                deliver(up)
            }
        }
    }

    /** P6.8c: whether ([x], [y]), where nothing is clickable, still belongs to the open menu ([XrMenuArea]). */
    private fun onMenu(x: Float, y: Float): Boolean {
        val width = decorView.width.toFloat()
        val height = decorView.height.toFloat()
        val parts = ArrayList<XrBounds>()
        // In front of VR video the content has its own density; texts of ours may be larger still, so the smallest counts.
        var contentDensity = Float.MAX_VALUE
        val roots = ArrayList<ViewRootForTest>()
        collectComposeRoots(decorView, roots)
        for (root in roots) {
            val tree = try {
                root.semanticsOwner.unmergedRootSemanticsNode
            } catch (t: Throwable) {
                Log.w(XrPointerInput.TAG, "[pointer] semantics unavailable: ${failure(t)}")
                continue
            }
            val scope = topModal(tree) ?: tree
            val seen = HashSet<LayoutInfo>()
            fun collect(node: SemanticsNode) {
                val c = node.config
                if (c.getOrNull(XrPointerSemantics.LeavesMenu) == true) return
                if (CONTENT.any { it in c }) {
                    parts += node.boundsInWindow.toXrBounds()
                    contentDensity = minOf(contentDensity, node.layoutInfo.density.density)
                    var parent = node.layoutInfo.parentInfo
                    while (parent != null && parent !== scope.layoutInfo && seen.add(parent)) {
                        if (parent.coordinates.isAttached) {
                            parent.coordinates.boundsInWindow().toXrBounds()
                                .takeIf { XrMenuArea.isSidePanel(it, width, height) }?.let { parts += it }
                        }
                        parent = parent.parentInfo
                    }
                }
                node.children.forEach(::collect)
            }
            collect(scope)
        }
        val dp = if (parts.isEmpty()) density else contentDensity
        if (XrPlayerControlsLink.stylePanelOpen()) parts += XrMenuArea.stylePanel(width, dp)
        return XrMenuArea.inside(parts, x, y, width, height, XrMenuArea.MARGIN_DP * dp)
    }

    private fun topModal(node: SemanticsNode): SemanticsNode? {
        for (child in node.children.asReversed()) topModal(child)?.let { return it }
        return node.takeIf { it.config.getOrNull(XrPointerSemantics.Modal) == true }
    }

    private fun onLongPressTimeout() {
        if (!classifier.isLongPressDue(SystemClock.uptimeMillis())) return
        if (selectArmedAtDown) {
            val focused = focusedSelectTarget()
            if (focused != null) {
                // P1.4c: a held trigger after D-pad navigation = a held select key on the focused node, so
                // TV Material (repeat 1 = long click) and upstream key long-press handlers decide what it does.
                // The key goes up when the gesture ends (dispatchTouchEvent → finishHeldSelect).
                classifier.consume()
                beginFocusedSelect(focused, "long press")
                startHeldSelect(rearmOnRelease = true)
                return
            }
        }
        val target = hitTest(classifier.downX, classifier.downY) { path ->
            XrKeyLongPress.resolve(path, ::traitsOf)
        } ?: return
        onUserInteraction?.invoke()
        val handled = target.longClick?.let { node ->
            if (traitsOf(node).canRequestFocus) requestFocus(node)
            node.config.getOrNull(SemanticsActions.OnLongClick)?.action?.invoke().also {
                Log.d(XrPointerInput.TAG, "[pointer] long click ${describe(node)} handled=$it")
            }
        }
        // P1.4f: upstream long-press menus mostly listen for a held select key only (LongPressKeyTracker); their
        // OnLongClick returns false. Then hold DPAD_CENTER on the clickable under the pointer, as a long OK press.
        when (XrKeyLongPress.afterLongClick(handled, target.keyHold != null, windowFocused())) {
            XrKeyLongPress.Action.DONE -> {
                classifier.consume()
                releaseHeldDown()
            }
            XrKeyLongPress.Action.KEY_HOLD -> {
                val node = target.keyHold ?: return
                if (isActivityWindow) XrPlayerPointerBridge.onPointerActivity()
                leaveTouchMode()
                if (findFocusedNode()?.id != node.id) requestFocus(node)
                // Focus did not land on the target: never send the held key to another item; the release stays a tap.
                if (findFocusedNode()?.id != node.id) {
                    Log.d(XrPointerInput.TAG, "[pointer] long press: focus not on ${describe(node)}, no key hold")
                    return
                }
                classifier.consume()
                releaseHeldDown()
                Log.d(XrPointerInput.TAG, "[pointer] long press holds select on ${describe(node)}")
                startHeldSelect(rearmOnRelease = false)
            }
            // Nothing took the long press: the gesture stays pending, so the release is still a tap.
            XrKeyLongPress.Action.KEEP_PENDING -> Unit
        }
    }

    /**
     * Presses and holds DPAD_CENTER on the focused node, as a long OK press: DOWN, then DOWN repeat 1 with
     * FLAG_LONG_PRESS (what TV Material and LongPressKeyTracker act on). The UP follows when the gesture ends
     * ([finishHeldSelect]); [rearmOnRelease]: the P1.4c key anchor is re-armed then (key-anchor selects only).
     */
    private fun startHeldSelect(rearmOnRelease: Boolean) {
        val now = SystemClock.uptimeMillis()
        heldSelectDownTime = now
        heldSelectRearms = rearmOnRelease
        sendKey(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        sendKey(
            KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 1, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_LONG_PRESS,
            )
        )
    }

    /** The window lost window focus (e.g. a dialog opened): disarm focus-select, keep the hover anchor. */
    fun onWindowFocusLost() = hoverFocus.disarmFocusSelect()

    /**
     * P1.4d: a stick/wheel scroll event with the pointer at ([x], [y]): hover stays off until the pointer moves
     * 48 dp ([XrHoverFocusPolicy.onScroll]); disarms focus-select.
     */
    private fun onScrollInput(x: Float, y: Float) {
        hoverFocus.onScroll(x, y)
        anchorNode = null
        anchorBounds = null
        cancelDwellCheck()
    }

    /**
     * Key input in this window (real or synthetic key): keys take priority over hover focus.
     * [selectsFocus]: see [XrHoverFocusPolicy.onKey] / [XrFocusSelect.keyArmsFocusSelect].
     */
    fun onKeyInput(selectsFocus: Boolean?) {
        // P1.4e: key focus moves scroll into view as upstream intends (before the key is delivered).
        XrHoverScrollGuard.onNonHoverInput()
        // P2.5b panel: every key there is injected (no ViewRootImpl), so leave touch mode as a real key would.
        if (assumeWindowFocus) leaveTouchMode()
        hoverFocus.onKey(selectsFocus)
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
                if (!windowFocused()) {
                    null
                } else {
                    // P2.12: the cursor's look comes out of the same search.
                    val look = panelHover?.needsLook(x, y, nowMs) == true
                    var clickable: SemanticsNode? = null
                    val focus = hitTest(x, y) { path ->
                        if (look && clickable == null) clickable = XrPointerHitTest.resolveClickable(path, ::traitsOf)
                        XrPointerHitTest.resolveHoverFocus(path, ::traitsOf)
                    }
                    if (look) noteHover(clickable, x, y)
                    focus?.takeIf(::isFullyVisible)
                }
            },
            keyOf = { it.id },
        )
        if (node != null) {
            // P1.4e: before the focus, so its bring-into-view request finds the guard set: highlight only, no scroll.
            XrHoverScrollGuard.onHoverFocus()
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

    /**
     * P1.4c: the focused semantics node a focus-select should press DPAD_CENTER on, or null to fall back to the
     * normal tap at the pointer (see [XrFocusSelect.route]).
     */
    private fun focusedSelectTarget(): SemanticsNode? {
        val focused = findFocusedNode() ?: focusedAtDown?.takeIf { it.layoutInfo.isAttached }
        val route = XrFocusSelect.route(
            armed = true,
            windowFocused = windowFocused(),
            focused = focused?.let(::traitsOf),
        )
        return focused.takeIf { route == XrFocusSelect.Route.SELECT_FOCUSED }
    }

    private fun beginFocusedSelect(node: SemanticsNode, kind: String) {
        releaseHeldDown()
        onUserInteraction?.invoke()
        // A select of the focused control: keep the player controls up, never toggle them (P1.3 bridge).
        if (isActivityWindow) XrPlayerPointerBridge.onFocusedSelect()
        leaveTouchMode()
        // Focus dropped by touch mode during the press (see focusedAtDown): put it back before the key.
        if (findFocusedNode()?.id != node.id) requestFocus(node)
        Log.d(XrPointerInput.TAG, "[pointer] $kind selects focused ${describe(node)} (key anchor)")
    }

    /**
     * Releases the DPAD_CENTER a long press is holding, if any. After a focus-select (P1.4c) the key anchor stays
     * armed; after a pointer hold (P1.4f) hover just follows the gesture end, as after a tap.
     */
    private fun finishHeldSelect(canceled: Boolean) {
        val downTime = heldSelectDownTime
        if (downTime == NO_HELD_SELECT) return
        heldSelectDownTime = NO_HELD_SELECT
        sendKey(
            KeyEvent(
                downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, if (canceled) KeyEvent.FLAG_CANCELED else 0,
            )
        )
        if (heldSelectRearms) onKeyInput(selectsFocus = true)
    }

    /** The deepest focused semantics node of the Compose root that holds view focus in this window, if any. */
    private fun findFocusedNode(): SemanticsNode? {
        val roots = ArrayList<ViewRootForTest>()
        collectComposeRoots(decorView, roots)
        for (i in roots.indices.reversed()) {
            val root = roots[i]
            if (!root.view.hasFocus()) continue
            val semanticsRoot = try {
                root.semanticsOwner.unmergedRootSemanticsNode
            } catch (t: Throwable) {
                Log.w(XrPointerInput.TAG, "[pointer] semantics unavailable: ${failure(t)}")
                continue
            }
            XrFocusSelect.findFocused(
                root = semanticsRoot,
                children = { node -> node.children },
                isFocused = { node -> node.config.getOrNull(SemanticsProperties.Focused) == true },
            )?.let { return it }
        }
        return null
    }

    private fun windowFocused(): Boolean = assumeWindowFocus || decorView.hasWindowFocus()

    /** Synthetic keys bypass ViewRootImpl, so leave touch mode ourselves (public API, no-op if already out). */
    private fun leaveTouchMode() {
        if (decorView.isInTouchMode) (decorView.findFocus() ?: decorView).requestFocusFromTouch()
    }

    /** One press and release of [keyCode] through this window's original callback. */
    private fun sendKeyPress(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        sendKey(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        sendKey(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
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

    /** P2.12: tells the theater's cursor what a tap at ([x], [y]) would act on (null = nothing). */
    private fun noteHover(clickable: SemanticsNode?, x: Float, y: Float) {
        panelHover?.onLook(clickable?.boundsInWindow?.toXrBounds(), x, y, SystemClock.uptimeMillis())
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
                Log.w(XrPointerInput.TAG, "[pointer] semantics unavailable: ${failure(t)}")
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
        // P6.7b: on-screen text (titles, addon names, addresses) goes to logcat in debug builds only.
        if (!LOG_PRIVATE) return "#${node.id}"
        val c = node.config
        val label = c.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
            ?: c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
            ?: c.getOrNull(SemanticsProperties.TestTag)
        return "#${node.id}" + (label?.let { " \"${it.take(40)}\"" } ?: "")
    }

    private companion object {
        const val NO_HELD_SELECT = Long.MIN_VALUE

        /** P6.8c: what a menu shows: texts, pictures with a name, buttons, sliders and lists. */
        val CONTENT = listOf(
            SemanticsProperties.Text, SemanticsProperties.EditableText, SemanticsProperties.ContentDescription,
            SemanticsActions.OnClick, SemanticsActions.OnLongClick, SemanticsProperties.ProgressBarRangeInfo,
            SemanticsProperties.VerticalScrollAxisRange, SemanticsProperties.HorizontalScrollAxisRange,
        )
    }
}
