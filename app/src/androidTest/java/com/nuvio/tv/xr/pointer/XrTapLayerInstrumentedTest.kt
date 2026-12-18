package com.nuvio.tv.xr.pointer

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.nuvio.tv.ui.util.LongPressKeyTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * NuvioXR tap layer (P1.2, P1.4a, P1.4c, P1.4d, P1.4f) end to end: real input injected through the window manager reaches the
 * window callback [XrPointerInput.install] wraps, exactly like the Quest controller laser in the 2D
 * window. Runs in every flavor ([XrPointerInput.install] and [XrSeekBarPointer.modifier] are forced on).
 */
@RunWith(AndroidJUnit4::class)
class XrTapLayerInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val clicks = mutableListOf<String>()
    private val longClicks = mutableListOf<String>()
    /** P1.4f: long presses seen by an upstream-style key handler (LongPressKeyTracker on a held select key). */
    private val keyLongPresses = mutableListOf<String>()
    private val keyTracker = LongPressKeyTracker()
    private var showDialog by mutableStateOf(false)
    private val rowState = LazyListState()

    // Fake player for the seek bar: same preview/commit rules as PlayerRuntimeController.
    private val durationMs = 100_000L
    private var livePositionMs = 50_000L
    private var pendingPreviewMs: Long? = null
    private val commits = mutableListOf<Long>()

    @Before
    fun setUp() {
        composeRule.runOnUiThread { XrPointerInput.install(composeRule.activity, enabled = true) }
        composeRule.setContent { Screen() }
        composeRule.waitForIdle()
    }

    @Composable
    private fun Screen() {
        Column {
            Row {
                Surface(
                    onClick = { clicks += "cardA" },
                    onLongClick = { longClicks += "cardA" },
                    modifier = Modifier.size(200.dp, 100.dp).testTag("cardA"),
                ) { Text("A") }
                Spacer(Modifier.size(24.dp))
                Surface(
                    onClick = { clicks += "cardB" },
                    modifier = Modifier.size(200.dp, 100.dp).testTag("cardB"),
                ) { Text("B") }
                Spacer(Modifier.size(24.dp))
                Surface(
                    onClick = { showDialog = true },
                    modifier = Modifier.size(200.dp, 100.dp).testTag("openDialog"),
                ) { Text("Dialog") }
            }
            Spacer(Modifier.height(24.dp))
            // P1.4f: like upstream's cards and buttons, the long press comes from the key path only.
            Surface(
                onClick = { clicks += "keyCard" },
                modifier = Modifier
                    .size(200.dp, 100.dp)
                    .testTag("keyCard")
                    .onPreviewKeyEvent { event ->
                        keyTracker.handle(
                            event.nativeKeyEvent,
                            { it == KeyEvent.KEYCODE_DPAD_CENTER || it == KeyEvent.KEYCODE_ENTER },
                        ) { keyLongPresses += "keyCard" }
                    },
            ) { Text("Key") }
            Spacer(Modifier.height(24.dp))
            LazyRow(state = rowState, modifier = Modifier.fillMaxWidth().height(100.dp).testTag("row")) {
                items(40) { i ->
                    Surface(
                        onClick = { clicks += "row$i" },
                        modifier = Modifier.size(160.dp, 90.dp).testTag("row$i"),
                    ) { Text("$i") }
                }
            }
            Spacer(Modifier.height(24.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .testTag("seek")
                    .focusable()
                    .then(
                        XrSeekBarPointer.modifier(
                            durationMs = durationMs,
                            onSeekPreview = { delta ->
                                val base = pendingPreviewMs ?: livePositionMs
                                pendingPreviewMs = (base + delta).coerceAtLeast(0L).coerceAtMost(durationMs)
                            },
                            onSeekCommit = {
                                pendingPreviewMs?.let { commits += it; livePositionMs = it }
                                pendingPreviewMs = null
                            },
                            enabled = true,
                        )
                    )
            )
        }
        if (showDialog) {
            Dialog(onDismissRequest = { showDialog = false }) {
                Surface(
                    onClick = { clicks += "dialogButton"; showDialog = false },
                    modifier = Modifier.size(240.dp, 100.dp).testTag("dialogButton"),
                ) { Text("OK") }
            }
        }
    }

    @Test
    fun tapOnTvSurface_clicksAndFocusesIt() {
        tap(centerOf("cardB"))
        composeRule.waitForIdle()
        assertEquals(listOf("cardB"), clicks)
        composeRule.onNodeWithTag("cardB").assertIsFocused()
    }

    @Test
    fun longPress_invokesOnLongClickOnly() {
        val p = centerOf("cardA")
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, p, down)
        Thread.sleep(900)
        send(MotionEvent.ACTION_UP, p, down)
        composeRule.waitForIdle()
        assertEquals(listOf("cardA"), longClicks)
        assertTrue("no click after a long press: $clicks", clicks.isEmpty())
    }

    @Test
    fun longPress_withKeyOnlyLongPress_holdsSelectOnce_withoutClicking() {
        val p = centerOf("keyCard")
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, p, down)
        Thread.sleep(900)
        send(MotionEvent.ACTION_UP, p, down)
        composeRule.waitForIdle()
        assertEquals(listOf("keyCard"), keyLongPresses)
        assertTrue("no click after a long press: $clicks", clicks.isEmpty())
        composeRule.onNodeWithTag("keyCard").assertIsFocused()
    }

    @Test
    fun longPress_withoutAnyLongPress_clicksOnceOnRelease() {
        val p = centerOf("cardB")
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, p, down)
        Thread.sleep(900)
        assertTrue("no click while held: $clicks", clicks.isEmpty())
        send(MotionEvent.ACTION_UP, p, down)
        composeRule.waitForIdle()
        assertEquals(listOf("cardB"), clicks)
    }

    @Test
    fun dragOnList_scrollsNatively_withoutClicking() {
        val (origin, size) = boundsOf("row")
        val y = origin.y + size.y / 2f
        drag(Offset(origin.x + size.x * 0.8f, y), Offset(origin.x + size.x * 0.2f, y))
        composeRule.waitForIdle()
        assertTrue(
            "row did not scroll: index=${rowState.firstVisibleItemIndex} offset=${rowState.firstVisibleItemScrollOffset}",
            rowState.firstVisibleItemIndex > 0 || rowState.firstVisibleItemScrollOffset > 0,
        )
        assertTrue("drag must not click: $clicks", clicks.isEmpty())
    }

    @Test
    fun tapInComposeDialog_clicksDialogContent() {
        tap(centerOf("openDialog"))
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { showDialog }
        composeRule.onNodeWithTag("dialogButton").assertExists()
        // The dialog window is wrapped once it takes window focus (posted), so retry until the tap
        // lands; a tap before that reaches the TV Surface natively and does nothing.
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (!clicks.contains("dialogButton") && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(200)
            tap(centerOf("dialogButton"))
            composeRule.waitForIdle()
        }
        assertEquals(listOf("dialogButton"), clicks)
    }

    @Test
    fun hover_movesFocusToHoveredCard() {
        hover(centerOf("cardA"))
        waitForDwell()
        composeRule.onNodeWithTag("cardA").assertIsFocused()
        hover(centerOf("cardB"))
        waitForDwell()
        composeRule.onNodeWithTag("cardB").assertIsFocused()
        assertTrue("hover must not click: $clicks", clicks.isEmpty())
    }

    @Test
    fun hover_doesNotTakeFocusBackAfterAKey() {
        val a = centerOf("cardA")
        hover(a)
        waitForDwell()
        composeRule.onNodeWithTag("cardA").assertIsFocused()
        // The first D-pad key may only take the window out of touch mode (instrumentation starts in it).
        repeat(2) {
            if (!isFocused("cardB")) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                composeRule.waitForIdle()
            }
        }
        composeRule.onNodeWithTag("cardB").assertIsFocused()
        // Jitter around the old spot (well under the intent distance) must not pull focus back to A.
        val density = composeRule.activity.resources.displayMetrics.density
        for (i in 1..6) {
            hover(Offset(a.x + (if (i % 2 == 0) 12f else -12f) * density, a.y))
            Thread.sleep(60)
        }
        waitForDwell()
        composeRule.onNodeWithTag("cardB").assertIsFocused()
    }

    @Test
    fun tapAfterDpadNavigation_selectsTheFocusedCard() {
        hover(centerOf("cardA"))
        waitForDwell()
        composeRule.onNodeWithTag("cardA").assertIsFocused()
        moveFocusRightToCardB()
        // P1.4c: the pointer has not moved since the key, so the tap selects the focused card, not the pointed one.
        tap(centerOf("cardA"))
        composeRule.waitForIdle()
        assertEquals(listOf("cardB"), clicks)
        composeRule.onNodeWithTag("cardB").assertIsFocused()
        // Still armed: a second tap selects it again.
        tap(centerOf("cardA"))
        composeRule.waitForIdle()
        assertEquals(listOf("cardB", "cardB"), clicks)
    }

    @Test
    fun tapAfterDpadNavigation_andAPointerMove_tapsAtThePointer() {
        val a = centerOf("cardA")
        hover(a)
        waitForDwell()
        moveFocusRightToCardB()
        val density = composeRule.activity.resources.displayMetrics.density
        val moved = Offset(a.x + 60f * density, a.y) // past the 48 dp intent distance, still on card A
        hover(moved)
        composeRule.waitForIdle()
        tap(moved)
        composeRule.waitForIdle()
        assertEquals(listOf("cardA"), clicks)
    }

    @Test
    fun stickScroll_scrollsTheListUnderThePointer_withoutMovingFocus() {
        val p = centerOf("row1")
        hover(p)
        waitForDwell()
        composeRule.onNodeWithTag("row1").assertIsFocused()
        // P1.4d: Quest stick = ACTION_SCROLL from source 0x2 at the pointer, AXIS_HSCROLL +0.25 = right (probe f).
        repeat(40) {
            stickScroll(p, horizontal = 0.25f)
            Thread.sleep(11)
        }
        Thread.sleep(300) // let the smoothed wheel scroll finish
        composeRule.waitForIdle()
        val index = rowState.firstVisibleItemIndex
        val offset = rowState.firstVisibleItemScrollOffset
        assertTrue("row did not scroll: index=$index offset=$offset", index > 0 || offset > 0)
        assertTrue("stick must not click: $clicks", clicks.isEmpty())
        // Jitter around the resting pointer (under the 48 dp intent distance) must not hover-focus the item now
        // under it, which would bring it into view and move the list.
        val density = composeRule.activity.resources.displayMetrics.density
        for (i in 1..6) {
            hover(Offset(p.x + (if (i % 2 == 0) 12f else -12f) * density, p.y))
            Thread.sleep(60)
        }
        waitForDwell()
        assertEquals(index, rowState.firstVisibleItemIndex)
        assertEquals(offset, rowState.firstVisibleItemScrollOffset)
        composeRule.onNodeWithTag("row1").assertIsFocused()
    }

    private fun moveFocusRightToCardB() {
        // The first D-pad key may only take the window out of touch mode (instrumentation starts in it).
        repeat(2) {
            if (!isFocused("cardB")) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                composeRule.waitForIdle()
            }
        }
        composeRule.onNodeWithTag("cardB").assertIsFocused()
    }

    @Test
    fun hover_ignoresAPartlyVisibleListItem() {
        val (rowOrigin, rowSize) = boundsOf("row")
        val rowRight = rowOrigin.x + rowSize.x
        val partial = (0 until 40).map { "row$it" }.firstOrNull { tag ->
            val nodes = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
            nodes.isNotEmpty() && boundsOf(tag).let { (o, s) -> o.x < rowRight - 8f && o.x + s.x > rowRight + 8f }
        } ?: return // the row happens to end exactly on an item edge on this screen
        val (o, s) = boundsOf(partial)
        hover(Offset((o.x + rowRight) / 2f, o.y + s.y / 2f))
        waitForDwell()
        composeRule.onNodeWithTag(partial).assertIsNotFocused()
        assertEquals(0, rowState.firstVisibleItemIndex)
        assertEquals(0, rowState.firstVisibleItemScrollOffset)
    }

    @Test
    fun tapOnSeekBar_seeksToThatPoint() {
        val (origin, size) = boundsOf("seek")
        tap(Offset(origin.x + size.x * 0.25f, origin.y + size.y / 2f))
        composeRule.waitForIdle()
        assertEquals(1, commits.size)
        assertEquals(25_000.0, commits.single().toDouble(), 1_000.0)
        composeRule.onNodeWithTag("seek").assertIsFocused()
    }

    @Test
    fun dragOnSeekBar_previewsAndCommitsOnceAtRelease() {
        val (origin, size) = boundsOf("seek")
        val y = origin.y + size.y / 2f
        drag(Offset(origin.x + size.x * 0.1f, y), Offset(origin.x + size.x * 0.8f, y))
        composeRule.waitForIdle()
        assertEquals(1, commits.size)
        assertEquals(80_000.0, commits.single().toDouble(), 1_500.0)
    }

    // --- input injection -------------------------------------------------------------------

    /** Center of a node in screen coordinates. */
    private fun centerOf(tag: String): Offset {
        val (origin, size) = boundsOf(tag)
        return Offset(origin.x + size.x / 2f, origin.y + size.y / 2f)
    }

    /** (top-left on screen, size) of a node. */
    private fun boundsOf(tag: String): Pair<Offset, Offset> {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.positionOnScreen to Offset(node.size.width.toFloat(), node.size.height.toFloat())
    }

    private fun send(action: Int, p: Offset, downTime: Long, source: Int = InputDevice.SOURCE_TOUCHSCREEN) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, p.x, p.y, 0)
        event.source = source
        instrumentation.sendPointerSync(event)
        event.recycle()
    }

    private fun tap(p: Offset) {
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, p, down)
        send(MotionEvent.ACTION_UP, p, down)
    }

    private fun drag(from: Offset, to: Offset, steps: Int = 12) {
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, from, down)
        for (i in 1..steps) {
            val f = i / steps.toFloat()
            send(MotionEvent.ACTION_MOVE, Offset(from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f), down)
            Thread.sleep(16)
        }
        send(MotionEvent.ACTION_UP, to, down)
    }

    private fun isFocused(tag: String): Boolean =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true

    /** Lets hover focus settle ([XrHoverFocusPolicy.DWELL_MS] is 0 since P1.4e; the margin covers event delivery). */
    private fun waitForDwell() {
        Thread.sleep(XrHoverFocusPolicy.DWELL_MS + 200L)
        composeRule.waitForIdle()
    }

    /** One Quest thumbstick event as probe f saw it: ACTION_SCROLL, source 0x2 (pointer class only), at [p]. */
    private fun stickScroll(p: Offset, horizontal: Float = 0f, vertical: Float = 0f) {
        val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_UNKNOWN }
        val coords = MotionEvent.PointerCoords().apply {
            x = p.x
            y = p.y
            setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
            setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
        }
        val t = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(
            t, t, MotionEvent.ACTION_SCROLL, 1, arrayOf(props), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_CLASS_POINTER, 0,
        )
        instrumentation.sendPointerSync(event)
        event.recycle()
    }

    private fun hover(p: Offset) {
        val t = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_HOVER_MOVE, p, t, InputDevice.SOURCE_MOUSE)
    }
}
