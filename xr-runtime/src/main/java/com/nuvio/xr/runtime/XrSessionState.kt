package com.nuvio.xr.runtime

/** Mirror of OpenXR `XrSessionState` (values are the spec's enum values). */
enum class XrSessionState(val nativeValue: Int) {
    UNKNOWN(0),
    IDLE(1),
    READY(2),
    SYNCHRONIZED(3),
    VISIBLE(4),
    FOCUSED(5),
    STOPPING(6),
    LOSS_PENDING(7),
    EXITING(8);

    /** True while the runtime shows our frames (SYNCHRONIZED frames are paced but not displayed). */
    val isVisible: Boolean get() = this == VISIBLE || this == FOCUSED

    companion object {
        fun fromNative(value: Int): XrSessionState = entries.firstOrNull { it.nativeValue == value } ?: UNKNOWN
    }
}
