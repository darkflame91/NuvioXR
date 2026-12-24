package com.nuvio.tv.xr.pointer

import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent

/**
 * P6.6: which controller buttons reach the 2D window: one log line per button event the window gets, always on (a few
 * lines per tap, none while hovering or dragging). Horizon OS sends no button codes there: trigger, A and X are a touch,
 * B and Y a BACK key plus `buttonState` BACK on the hovering controller, so the lines name the device and its hand.
 * Keys that type a character are never logged. [sink] is set by the xr flavor (rolling file `nuvioxr.log`).
 */
object XrWindowInputLog {
    @Volatile var sink: (String) -> Unit = { Log.i(XrPointerInput.TAG, "[window2d] $it") }

    fun key(lines: XrWindowInputLines, event: KeyEvent) {
        if (event.repeatCount > 0) return
        val typed = event.unicodeChar != 0 || event.isPrintingKey
        lines.key(event.action, if (typed) null else KeyEvent.keyCodeToString(event.keyCode), event.deviceId, event.source)
            ?.let(sink)
    }

    fun motion(lines: XrWindowInputLines, event: MotionEvent) {
        lines.motion(event.actionMasked, event.deviceId, event.source, event.buttonState, event.eventTime)?.let(sink)
    }
}

/** The lines of [XrWindowInputLog] for one window ([window] names it). Pure (JVM-tested), main thread. */
class XrWindowInputLines(private val window: String) {
    private var pointerDevice = NO_DEVICE
    private var buttons = 0
    private var lastScrollAt = Long.MIN_VALUE

    /** [name] is null for a key that types a character: nothing is logged. */
    fun key(action: Int, name: String?, deviceId: Int, source: Int): String? {
        if (name == null) return null
        val what = if (action == KeyEvent.ACTION_DOWN) "down" else "up"
        // The key itself comes from a virtual device: the hand is the one that was pointing.
        return "key $what $name device=$deviceId source=${hex(source)} pointing=${deviceName(pointerDevice)} window=$window"
    }

    fun motion(action: Int, deviceId: Int, source: Int, buttonState: Int, timeMs: Long): String? {
        if (action == MotionEvent.ACTION_SCROLL) {
            val quiet = lastScrollAt != Long.MIN_VALUE && timeMs - lastScrollAt in 0..SCROLL_GAP_MS
            lastScrollAt = timeMs
            return if (quiet) null else line("scroll", deviceId, source, buttonState)
        }
        val otherDevice = deviceId != pointerDevice
        val otherButtons = buttonState != buttons
        pointerDevice = deviceId
        buttons = buttonState
        return when (action) {
            MotionEvent.ACTION_DOWN -> line("touch down", deviceId, source, buttonState)
            MotionEvent.ACTION_UP -> line("touch up", deviceId, source, buttonState)
            MotionEvent.ACTION_CANCEL -> line("touch cancel", deviceId, source, buttonState)
            MotionEvent.ACTION_HOVER_EXIT -> null  // comes before every touch down, already with its button
            else -> if (otherDevice || otherButtons) line("pointer", deviceId, source, buttonState) else null
        }
    }

    private fun line(what: String, deviceId: Int, source: Int, buttonState: Int) =
        "$what device=${deviceName(deviceId)} source=${hex(source)} buttons=${buttonNames(buttonState)} window=$window"

    companion object {
        private const val NO_DEVICE = Int.MIN_VALUE
        private const val SCROLL_GAP_MS = 1_000L

        /** Device ids Horizon OS gives the pointers in 2D windows (probe f; v81). */
        fun deviceName(id: Int): String = when (id) {
            NO_DEVICE -> "none"
            0x100001 -> "LEFT_CONTROLLER"
            0x100002 -> "RIGHT_CONTROLLER"
            0x100003 -> "LEFT_HAND"
            0x100004 -> "RIGHT_HAND"
            else -> id.toString()
        }

        fun buttonNames(state: Int): String {
            if (state == 0) return "none"
            val names = BUTTONS.filter { state and it.first != 0 }.map { it.second }
            val rest = state and BUTTONS.fold(0) { all, b -> all or b.first }.inv()
            return (if (rest != 0) names + hex(rest) else names).joinToString("+")
        }

        private fun hex(value: Int) = "0x" + Integer.toHexString(value)

        private val BUTTONS = listOf(
            MotionEvent.BUTTON_PRIMARY to "PRIMARY",
            MotionEvent.BUTTON_SECONDARY to "SECONDARY",
            MotionEvent.BUTTON_TERTIARY to "TERTIARY",
            MotionEvent.BUTTON_BACK to "BACK",
            MotionEvent.BUTTON_FORWARD to "FORWARD",
        )
    }
}
