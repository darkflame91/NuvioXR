package com.nuvio.xr.runtime.diag

/**
 * Name tables for the capability report (pure Kotlin; values are the Android SDK / OpenGL constants, written as
 * literals so the tables work in JVM unit tests and do not depend on the compile SDK).
 */
object CapabilityNames {

    const val MIME_AVC = "video/avc"
    const val MIME_HEVC = "video/hevc"
    const val MIME_VP9 = "video/x-vnd.on2.vp9"
    const val MIME_AV1 = "video/av01"
    const val MIME_DOLBY_VISION = "video/dolby-vision"
    /** `MediaFormat.MIMETYPE_VIDEO_MV_HEVC` (Android 16). */
    const val MIME_MV_HEVC = "video/mv-hevc"

    /** Video types summarized in the report and the UI, in display order. */
    val KEY_VIDEO_MIMES = listOf(MIME_HEVC, MIME_AVC, MIME_AV1, MIME_VP9, MIME_DOLBY_VISION, MIME_MV_HEVC)

    /** Sizes probed per video decoder: common 2D, frame-packed 3D and 360/180 VR resolutions. */
    val PROBE_SIZES: List<Pair<Int, Int>> = listOf(
        1920 to 1080,
        3840 to 1080,   // full side-by-side 1080p
        1920 to 2160,   // full top-bottom 1080p
        3840 to 2160,
        4096 to 2048,   // 4K equirectangular 360
        5760 to 2880,   // 5.7K 360
        7680 to 3840,   // 8K 360
        7680 to 4320,
        8192 to 4096,
    )

    private val AVC_PROFILES = mapOf(
        0x01 to "Baseline", 0x02 to "Main", 0x04 to "Extended", 0x08 to "High", 0x10 to "High10",
        0x20 to "High422", 0x40 to "High444", 0x10000 to "ConstrainedBaseline", 0x80000 to "ConstrainedHigh",
    )
    private val AVC_LEVELS = mapOf(
        0x01 to "1", 0x02 to "1b", 0x04 to "1.1", 0x08 to "1.2", 0x10 to "1.3", 0x20 to "2", 0x40 to "2.1",
        0x80 to "2.2", 0x100 to "3", 0x200 to "3.1", 0x400 to "3.2", 0x800 to "4", 0x1000 to "4.1", 0x2000 to "4.2",
        0x4000 to "5", 0x8000 to "5.1", 0x10000 to "5.2", 0x20000 to "6", 0x40000 to "6.1", 0x80000 to "6.2",
    )
    private val HEVC_PROFILES = mapOf(
        0x01 to "Main", 0x02 to "Main10", 0x04 to "MainStill", 0x1000 to "Main10HDR10", 0x2000 to "Main10HDR10Plus",
    )
    // Main tier = even bit, high tier = the next bit, for levels 1 .. 6.2.
    private val HEVC_LEVELS: Map<Int, String> = buildMap {
        val levels = listOf("1", "2", "2.1", "3", "3.1", "4", "4.1", "5", "5.1", "5.2", "6", "6.1", "6.2")
        levels.forEachIndexed { index, level ->
            put(1 shl (2 * index), "Main $level")
            put(1 shl (2 * index + 1), "High $level")
        }
    }
    private val VP9_PROFILES = mapOf(
        0x01 to "Profile0", 0x02 to "Profile1", 0x04 to "Profile2", 0x08 to "Profile3", 0x1000 to "Profile2HDR",
        0x2000 to "Profile3HDR", 0x4000 to "Profile2HDR10Plus", 0x8000 to "Profile3HDR10Plus",
    )
    private val VP9_LEVELS: Map<Int, String> = listOf(
        "1", "1.1", "2", "2.1", "3", "3.1", "4", "4.1", "5", "5.1", "5.2", "6", "6.1", "6.2",
    ).withIndex().associate { (index, name) -> (1 shl index) to name }
    private val AV1_PROFILES = mapOf(
        0x01 to "Main8", 0x02 to "Main10", 0x1000 to "Main10HDR10", 0x2000 to "Main10HDR10Plus",
    )
    private val AV1_LEVELS: Map<Int, String> = (2..7).flatMap { major -> (0..3).map { "$major.$it" } }
        .withIndex().associate { (index, name) -> (1 shl index) to name.removeSuffix(".0") }
    private val DV_PROFILES = mapOf(
        0x01 to "dvav.per(0)", 0x02 to "dvav.pen(1)", 0x04 to "dvhe.der(2)", 0x08 to "dvhe.den(3)",
        0x10 to "dvhe.dtr(4)", 0x20 to "dvhe.stn(5)", 0x40 to "dvhe.dth(6)", 0x80 to "dvhe.dtb(7)",
        0x100 to "dvhe.st(8)", 0x200 to "dvav.se(9)", 0x400 to "dav1.10(10)",
    )
    private val DV_LEVELS = mapOf(
        0x01 to "hd24", 0x02 to "hd30", 0x04 to "fhd24", 0x08 to "fhd30", 0x10 to "fhd60", 0x20 to "uhd24",
        0x40 to "uhd30", 0x80 to "uhd48", 0x100 to "uhd60", 0x200 to "uhd120", 0x400 to "8k60",
    )

    private fun tablesFor(mime: String): Pair<Map<Int, String>, Map<Int, String>>? = when (mime.lowercase()) {
        MIME_AVC -> AVC_PROFILES to AVC_LEVELS
        MIME_HEVC, MIME_MV_HEVC -> HEVC_PROFILES to HEVC_LEVELS
        MIME_VP9 -> VP9_PROFILES to VP9_LEVELS
        MIME_AV1 -> AV1_PROFILES to AV1_LEVELS
        MIME_DOLBY_VISION -> DV_PROFILES to DV_LEVELS
        else -> null
    }

    /** Profile name for known video MIME types, else null (the raw number is always in the report). */
    fun profileName(mime: String, profile: Int): String? = tablesFor(mime)?.first?.get(profile)

    fun levelName(mime: String, level: Int): String? = tablesFor(mime)?.second?.get(level)

    /** HDR-capable profiles among [profileLevels] (HDR10/HDR10+/HLG-capable 10-bit profiles and Dolby Vision). */
    fun hdrProfiles(mime: String, profileLevels: List<ProfileLevel>): List<String> {
        val m = mime.lowercase()
        if (m == MIME_DOLBY_VISION) return profileLevels.map { profileName(m, it.profile) ?: "0x%x".format(it.profile) }.distinct()
        return profileLevels.mapNotNull { pl ->
            profileName(m, pl.profile)?.takeIf { it.contains("HDR") }
        }.distinct()
    }

    /**
     * Name of the highest level advertised for [mime] (levels are bit flags that grow with capability; for HEVC the
     * high-tier bit of a level is above the main-tier bit).
     */
    fun maxLevelName(mime: String, profileLevels: List<ProfileLevel>): String? {
        val max = profileLevels.maxOfOrNull { it.level } ?: return null
        return levelName(mime, max) ?: "0x%x".format(max)
    }

    /** True for MIME types that can carry two views (stereo 3D in one stream). */
    fun isMultiviewMime(mime: String): Boolean {
        val m = mime.lowercase()
        return m == MIME_MV_HEVC || m.contains("mvc") || m.contains("multiview") || m.contains("mv-hevc")
    }

    /** Heuristic for API < 29 (no isHardwareAccelerated): Google/AOSP software codecs have well-known prefixes. */
    fun isLikelyHardware(codecName: String): Boolean {
        val n = codecName.lowercase()
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.") ||
            n.startsWith("omx.ffmpeg.") || n.contains(".sw."))
    }

    private val GL_FORMATS = mapOf(
        0x8051L to "GL_RGB8", 0x8058L to "GL_RGBA8", 0x8059L to "GL_RGB10_A2", 0x8C41L to "GL_SRGB8",
        0x8C43L to "GL_SRGB8_ALPHA8", 0x881AL to "GL_RGBA16F", 0x881BL to "GL_RGB16F", 0x8C3AL to "GL_R11F_G11F_B10F",
        0x8D62L to "GL_RGB565", 0x8056L to "GL_RGBA4", 0x8057L to "GL_RGB5_A1", 0x8229L to "GL_R8", 0x822BL to "GL_RG8",
        0x822DL to "GL_R16F", 0x822FL to "GL_RG16F", 0x8814L to "GL_RGBA32F", 0x81A5L to "GL_DEPTH_COMPONENT16",
        0x81A6L to "GL_DEPTH_COMPONENT24", 0x8CACL to "GL_DEPTH_COMPONENT32F", 0x88F0L to "GL_DEPTH24_STENCIL8",
        0x8CADL to "GL_DEPTH32F_STENCIL8", 0x8D48L to "GL_STENCIL_INDEX8", 0x8C3DL to "GL_RGB9_E5",
        0x93B0L to "GL_COMPRESSED_RGBA_ASTC_4x4", 0x93D0L to "GL_COMPRESSED_SRGB8_ALPHA8_ASTC_4x4",
        0x9274L to "GL_COMPRESSED_RGB8_ETC2", 0x9278L to "GL_COMPRESSED_RGBA8_ETC2_EAC",
    )

    /** OpenGL ES internal format name for an OpenXR GLES swapchain format, or its hex value. */
    fun glFormatName(format: Long): String = GL_FORMATS[format] ?: "0x%x".format(format)

    /**
     * OpenXR extensions that matter for NuvioXR (video layers, refresh rate, passthrough, Android surfaces, input):
     * shown in the summary and listed under `notableExtensions` in the JSON.
     */
    val NOTABLE_EXTENSION_PATTERNS = listOf(
        "XR_KHR_android_surface_swapchain",
        "XR_KHR_composition_layer_",
        "XR_FB_composition_layer_",
        "XR_FB_display_refresh_rate",
        "XR_FB_passthrough",
        "XR_META_passthrough",
        "XR_FB_swapchain_update_state",
        "XR_FB_color_space",
        "XR_FB_foveation",
        "XR_META_foveation",
        "XR_FB_space_warp",
        "XR_META_recommended_layer_resolution",
        "XR_ANDROID_",
        "XR_KHR_composition_layer_equirect",
        "XR_KHR_composition_layer_cylinder",
        "XR_KHR_composition_layer_cube",
        "XR_EXT_hand_tracking",
        "XR_FB_hand_tracking",
        "XR_EXT_performance_settings",
        "XR_KHR_loader_init",
        "XR_KHR_opengl_es_enable",
        "XR_KHR_vulkan_enable",
    )

    fun isNotableExtension(name: String): Boolean = NOTABLE_EXTENSION_PATTERNS.any { name.startsWith(it) }

    private val ENCODINGS = mapOf(
        1 to "DEFAULT", 2 to "PCM_16BIT", 3 to "PCM_8BIT", 4 to "PCM_FLOAT", 5 to "AC3", 6 to "E_AC3", 7 to "DTS",
        8 to "DTS_HD", 9 to "MP3", 10 to "AAC_LC", 11 to "AAC_HE_V1", 12 to "AAC_HE_V2", 13 to "IEC61937",
        14 to "DOLBY_TRUEHD", 15 to "AAC_ELD", 16 to "AAC_XHE", 17 to "AC4", 18 to "E_AC3_JOC", 19 to "DOLBY_MAT",
        20 to "OPUS", 21 to "PCM_24BIT_PACKED", 22 to "PCM_32BIT", 23 to "MPEGH_BL_L3", 24 to "MPEGH_BL_L4",
        25 to "MPEGH_LC_L3", 26 to "MPEGH_LC_L4", 27 to "DTS_UHD_P1", 28 to "DRA", 29 to "DTS_HD_MA",
        30 to "DTS_UHD_P2", 31 to "DSD",
    )

    fun encodingName(encoding: Int): String = ENCODINGS[encoding] ?: "ENCODING_$encoding"

    private val DEVICE_TYPES = mapOf(
        1 to "BUILTIN_EARPIECE", 2 to "BUILTIN_SPEAKER", 3 to "WIRED_HEADSET", 4 to "WIRED_HEADPHONES",
        5 to "LINE_ANALOG", 6 to "LINE_DIGITAL", 7 to "BLUETOOTH_SCO", 8 to "BLUETOOTH_A2DP", 9 to "HDMI",
        10 to "HDMI_ARC", 11 to "USB_DEVICE", 12 to "USB_ACCESSORY", 13 to "DOCK", 14 to "FM", 15 to "BUILTIN_MIC",
        16 to "FM_TUNER", 17 to "TV_TUNER", 18 to "TELEPHONY", 19 to "AUX_LINE", 20 to "IP", 21 to "BUS",
        22 to "USB_HEADSET", 23 to "HEARING_AID", 24 to "BUILTIN_SPEAKER_SAFE", 25 to "REMOTE_SUBMIX",
        26 to "BLE_HEADSET", 27 to "BLE_SPEAKER", 28 to "ECHO_REFERENCE", 29 to "HDMI_EARC", 30 to "BLE_BROADCAST",
        31 to "DOCK_ANALOG",
    )

    fun audioDeviceTypeName(type: Int): String = DEVICE_TYPES[type] ?: "TYPE_$type"

    /** AudioFormat output channel masks used for probes and naming. */
    const val CHANNEL_OUT_MONO = 0x4
    const val CHANNEL_OUT_STEREO = 0xC
    const val CHANNEL_OUT_QUAD = 0xCC
    const val CHANNEL_OUT_5POINT1 = 0xFC
    const val CHANNEL_OUT_7POINT1_SURROUND = 0x18FC

    private val CHANNEL_MASKS = mapOf(
        CHANNEL_OUT_MONO to "mono", CHANNEL_OUT_STEREO to "stereo", CHANNEL_OUT_QUAD to "quad",
        CHANNEL_OUT_5POINT1 to "5.1", CHANNEL_OUT_7POINT1_SURROUND to "7.1",
    )

    /** "5.1 (0xfc)" for known layouts, else "N ch (0x...)". */
    fun channelMaskName(mask: Int): String =
        CHANNEL_MASKS[mask]?.let { "$it (0x%x)".format(mask) } ?: "${Integer.bitCount(mask)} ch (0x%x)".format(mask)

    fun immersiveAudioLevelName(level: Int): String = when (level) {
        -1 -> "OTHER"
        0 -> "NONE"
        1 -> "MULTICHANNEL"
        2 -> "MCHAN_BED_PLUS_OBJECTS"
        else -> "LEVEL_$level"
    }
}
