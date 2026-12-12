package com.nuvio.tv.xr.pointer

import android.os.SystemClock
import android.view.InputDevice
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * NuvioXR tap layer (P1.2) end to end: real input injected through the window manager reaches the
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
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("cardA").assertIsFocused()
        hover(centerOf("cardB"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("cardB").assertIsFocused()
        assertTrue("hover must not click: $clicks", clicks.isEmpty())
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

    private fun hover(p: Offset) {
        val t = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_HOVER_MOVE, p, t, InputDevice.SOURCE_MOUSE)
    }
}
