package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.XrMissing

/**
 * OH3: the controllers and hands the app suggests bindings for, one suggestion each: the runtime uses the one that fits
 * the device in the hand, or the nearest. A profile's list is refused as a whole if one path does not belong to it; the
 * others are not affected. Pure (JVM-tested); `xr_input.cpp` makes the calls.
 */
object InteractionProfiles {
    const val TOUCH = "/interaction_profiles/oculus/touch_controller"
    const val HAND = "/interaction_profiles/ext/hand_interaction_ext"
    const val PICO_4 = "/interaction_profiles/bytedance/pico4_controller"
    const val PICO_NEO3 = "/interaction_profiles/bytedance/pico_neo3_controller"
    const val PICO_ULTRA = "/interaction_profiles/bytedance/pico_ultra_controller_bd"
    const val VIVE_FOCUS3 = "/interaction_profiles/htc/vive_focus3_controller"
    const val SIMPLE = "/interaction_profiles/khr/simple_controller"

    const val EXT_HAND = "XR_EXT_hand_interaction"
    const val EXT_PICO = "XR_BD_controller_interaction"
    const val EXT_PICO_ULTRA = "XR_BD_ultra_controller_interaction"
    const val EXT_VIVE_FOCUS3 = "XR_HTC_vive_focus3_controller_interaction"

    private const val LEFT = "/user/hand/left"
    private const val RIGHT = "/user/hand/right"

    /** Touch, Pico and Vive Focus 3 have the same buttons under the same names. */
    private val BUTTONS = both("aim", "/input/aim/pose") + both("trigger", "/input/trigger/value") +
        listOf(
            "primary $LEFT/input/x/click", "primary $RIGHT/input/a/click",
            "secondary $LEFT/input/y/click", "secondary $RIGHT/input/b/click",
        ) + both("thumbstick", "/input/thumbstick")

    /** Thumb and index finger together = the trigger ([Pinch]). No grasp: the hand of a viewer at rest is half closed. */
    private val PINCH = both("aim", "/input/aim/pose") + both("trigger", "/input/pinch_ext/value")

    /** The last resort: pointing, one button, and its menu button for BACK. */
    private val BASIC = both("aim", "/input/aim/pose") + both("trigger", "/input/select/click") + both("secondary", "/input/menu/click")

    /**
     * D130: what of the [offered] extensions to use on a headset of this [manufacturer]. HTC's runtime switches to the bare
     * hands while a controller is held, which loses its buttons, so there hands are not asked for (WiVRn does the same).
     */
    fun usable(offered: List<String>, manufacturer: String?): List<String> =
        if (manufacturer.equals("HTC", ignoreCase = true)) offered - EXT_HAND else offered

    /**
     * What to suggest, as text for the native side: a profile's path, then its bindings (`action path`), and so on.
     * [api11]: OpenXR 1.1, where Pico's two older controllers need no extension. The simple controller only without hand
     * interaction: next to it, Google's guide warns, it can take the place of Galaxy XR's own controllers.
     */
    fun suggestions(enabled: Collection<String>, api11: Boolean, missing: Set<String> = XrMissing.current): List<String> {
        val hands = EXT_HAND in enabled
        val out = ArrayList<String>()
        fun add(profile: String, bindings: List<String>) {
            out += profile
            out += bindings
        }
        if (XrMissing.TOUCH !in missing) {
            add(TOUCH, BUTTONS)
            if (api11 || EXT_PICO in enabled) {
                add(PICO_4, BUTTONS)
                add(PICO_NEO3, BUTTONS)
            }
            if (EXT_PICO_ULTRA in enabled) add(PICO_ULTRA, BUTTONS)
            if (EXT_VIVE_FOCUS3 in enabled) add(VIVE_FOCUS3, BUTTONS)
        }
        if (hands) add(HAND, PINCH) else add(SIMPLE, BASIC)
        return out
    }

    private fun both(action: String, path: String) = listOf("$action $LEFT$path", "$action $RIGHT$path")
}

/**
 * OH3: a pinch as a trigger value. 1 = the fingertips touch. Google's guide presses at 0.8 and releases at 0.6 (fingers
 * come near each other all the time); moved here onto the trigger's own 0.6 and 0.35, so all press logic stays one.
 */
object Pinch {
    private const val PRESS = 0.8f
    private const val RELEASE = 0.6f
    private const val TRIGGER_PRESS = 0.6f
    private const val TRIGGER_RELEASE = 0.35f

    fun toTrigger(pinch: Float): Float = when {
        pinch >= 1f -> 1f
        pinch >= PRESS -> TRIGGER_PRESS + (pinch - PRESS) / (1f - PRESS) * (1f - TRIGGER_PRESS)
        pinch >= RELEASE -> TRIGGER_RELEASE + (pinch - RELEASE) / (PRESS - RELEASE) * (TRIGGER_PRESS - TRIGGER_RELEASE)
        else -> (pinch / RELEASE * TRIGGER_RELEASE).coerceAtLeast(0f)
    }
}
