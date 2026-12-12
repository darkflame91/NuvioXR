package com.nuvio.tv.xr.pointer

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import com.nuvio.tv.xr.XrFeaturePolicy
import kotlin.math.abs

/**
 * Hook H6 (`PlayerScreen.kt` `ProgressBar`): pointer seeking on the player progress bar in xr.
 *
 * Tap = seek to that point; horizontal drag = live preview while dragging, committed on release.
 * Uses the bar's own `onSeekPreview(deltaMs)` / `onSeekCommit()` callbacks (the same path as D-pad
 * seeking), stepping to absolute positions with [XrSeekMath.previewDeltasTo]. Also marks the bar
 * [XrPointerSemantics.PointerPassthrough] so the tap layer replays taps to it instead of clicking.
 * Returns an empty [Modifier] outside xr, so upstream flavors are unchanged.
 */
object XrSeekBarPointer {

    fun modifier(
        durationMs: Long,
        onSeekPreview: (Long) -> Unit,
        onSeekCommit: () -> Unit,
        enabled: Boolean = XrFeaturePolicy.isXr,
    ): Modifier = if (enabled) XrSeekBarElement(durationMs, onSeekPreview, onSeekCommit) else Modifier
}

private class XrSeekBarElement(
    private val durationMs: Long,
    private val onSeekPreview: (Long) -> Unit,
    private val onSeekCommit: () -> Unit,
) : ModifierNodeElement<XrSeekBarNode>() {

    override fun create() = XrSeekBarNode(durationMs, onSeekPreview, onSeekCommit)

    override fun update(node: XrSeekBarNode) {
        node.durationMs = durationMs
        node.onSeekPreview = onSeekPreview
        node.onSeekCommit = onSeekCommit
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "xrSeekBarPointer"
        properties["durationMs"] = durationMs
    }

    override fun equals(other: Any?): Boolean =
        other is XrSeekBarElement &&
            other.durationMs == durationMs &&
            other.onSeekPreview === onSeekPreview &&
            other.onSeekCommit === onSeekCommit

    override fun hashCode(): Int {
        var result = durationMs.hashCode()
        result = 31 * result + onSeekPreview.hashCode()
        result = 31 * result + onSeekCommit.hashCode()
        return result
    }
}

private class XrSeekBarNode(
    var durationMs: Long,
    var onSeekPreview: (Long) -> Unit,
    var onSeekCommit: () -> Unit,
) : DelegatingNode(), SemanticsModifierNode {

    init {
        // The gesture loop reads the node's current fields, so updates never restart it mid-drag.
        delegate(SuspendingPointerInputModifierNode { seekGestures() })
    }

    override fun SemanticsPropertyReceiver.applySemantics() {
        this[XrPointerSemantics.PointerPassthrough] = true
    }

    private fun previewTo(x: Float, widthPx: Float): Boolean {
        val target = XrSeekMath.targetPositionMs(x, widthPx, durationMs) ?: return false
        for (delta in XrSeekMath.previewDeltasTo(target)) onSeekPreview(delta)
        return true
    }

    private suspend fun PointerInputScope.seekGestures() {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            val slop = viewConfiguration.touchSlop
            var dragging = false
            var previewed = false
            var finished = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val width = size.width.toFloat()
                    if (change.changedToUpIgnoreConsumed()) {
                        change.consume()
                        // A tap seeks to where it went down; a drag ends where it was released.
                        val x = if (dragging) change.position.x else down.position.x
                        previewed = previewTo(x, width) || previewed
                        break
                    }
                    if (!dragging && abs(change.position.x - down.position.x) > slop) dragging = true
                    if (dragging) {
                        change.consume()
                        previewed = previewTo(change.position.x, width) || previewed
                    }
                }
                if (previewed) onSeekCommit()
                finished = true
            } finally {
                // Gesture cancelled mid-drag (node detached, pointer stolen): commit what was shown.
                if (!finished && previewed) onSeekCommit()
            }
        }
    }
}
