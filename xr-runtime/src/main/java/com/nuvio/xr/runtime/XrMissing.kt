package com.nuvio.xr.runtime

/**
 * OH4, debug builds: functions the session is made to believe that this headset does not have, so a Quest shows how the
 * app does on a lesser one. Only the xrDebug receiver sets it (`--es missing "cylinder,passthrough"`), before the theater
 * is entered: the session asks once, when it is created ([offered], the single place where extensions are read). Empty
 * in normal use. Pure (JVM-tested).
 */
object XrMissing {
    /** The buttons' profiles (Touch, Pico, Vive), which leaves hands and the simple controller: [com.nuvio.xr.runtime.input.InteractionProfiles]. */
    const val TOUCH = "touch"
    const val HANDS = "hands"
    /** The direction of the head, for the first 20 s of a session (as while the headset's tracking starts). No extension: [NO_HEAD_POSE]. */
    const val HEAD_POSE = "headpose"
    /** What the native session looks for among the extensions (xr_session_runner.cpp kTestNoHeadPose). */
    const val NO_HEAD_POSE = "NUVIOXR_test_no_head_pose"

    /** Names for the command, and the extension without which the function counts as missing. */
    val EXTENSIONS: Map<String, String> = mapOf(
        "cylinder" to "XR_KHR_composition_layer_cylinder",
        "equirect2" to "XR_KHR_composition_layer_equirect2",
        "layersettings" to "XR_FB_composition_layer_settings",
        "refreshrate" to "XR_FB_display_refresh_rate",
        "passthrough" to "XR_FB_passthrough",
        "perfsettings" to "XR_EXT_performance_settings",
        "perfmetrics" to "XR_META_performance_metrics",
        "foveation" to "XR_FB_foveation",
        "threadsettings" to "XR_KHR_android_thread_settings",
        "presence" to "XR_EXT_user_presence",
        "colorspace" to "XR_FB_color_space",
        "timespec" to "XR_KHR_convert_timespec_time",
        HANDS to "XR_EXT_hand_interaction",
        "multiview" to "GL_OVR_multiview2",
        "yuvtarget" to "GL_EXT_YUV_target",
    )

    @Volatile var current: Set<String> = emptySet()

    /** `none`, or names from [EXTENSIONS], [TOUCH] and [HEAD_POSE] with commas between; null if one is unknown. */
    fun parse(value: String): Set<String>? {
        val names = value.lowercase().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (names == setOf("none")) return emptySet()
        return names.takeIf { it.isNotEmpty() && it.all { name -> name == TOUCH || name == HEAD_POSE || name in EXTENSIONS } }
    }

    /** The extensions of [all] that the session may know about. */
    fun offered(all: List<String>, missing: Set<String> = current): List<String> {
        if (missing.isEmpty()) return all
        val hidden = missing.mapNotNull { EXTENSIONS[it] }.toSet()
        // Not for the GL extensions, which are asked for one by one.
        val instance = HEAD_POSE in missing && all.any { it.startsWith("XR_") }
        return all.filter { it !in hidden } + listOfNotNull(NO_HEAD_POSE.takeIf { instance })
    }
}
