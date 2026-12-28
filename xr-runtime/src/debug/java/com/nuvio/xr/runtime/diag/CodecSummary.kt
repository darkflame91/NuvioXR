package com.nuvio.xr.runtime.diag

/**
 * Per key video type (HEVC, AVC, AV1, VP9, Dolby Vision, MV-HEVC): the decoders that handle it, hardware first, with
 * the numbers that decide what NuvioXR can play (max size, fps at 1080p/4K/8K, top profile/level, HDR, secure,
 * tunneled). Pure function of the report's decoder list.
 */
data class DecoderSummary(
    val mime: String,
    val name: String,
    val hardware: Boolean,
    val maxWidth: Int?,
    val maxHeight: Int?,
    val profiles: List<String>,
    val maxLevel: String?,
    val hdrProfiles: List<String>,
    val fps1080p: Double?,
    val fps4k: Double?,
    val fps8k: Double?,
    val achievable4k: Double?,
    val secure: Boolean,
    val tunneled: Boolean,
    val maxInstances: Int?,
)

object CodecSummary {

    fun hardware(codec: CodecInfo): Boolean =
        codec.hardwareAccelerated ?: codec.softwareOnly?.not() ?: CapabilityNames.isLikelyHardware(codec.name)

    /** Key MIME type -> decoders (hardware first, aliases skipped). Types without decoders map to an empty list. */
    fun summarize(decoders: List<CodecInfo>): Map<String, List<DecoderSummary>> =
        CapabilityNames.KEY_VIDEO_MIMES.associateWith { mime ->
            decoders.filter { it.alias != true }.flatMap { codec ->
                codec.types.filter { it.mime.equals(mime, ignoreCase = true) }.map { type -> summarize(codec, type) }
            }.sortedWith(compareByDescending<DecoderSummary> { it.hardware }.thenBy { it.name })
        }

    fun summarize(codec: CodecInfo, type: CodecTypeInfo): DecoderSummary {
        val video = type.video
        fun fpsFor(w: Int, h: Int) = video?.sizes?.firstOrNull { it.width == w && it.height == h }
        return DecoderSummary(
            mime = type.mime,
            name = codec.name,
            hardware = hardware(codec),
            maxWidth = video?.widths?.upper,
            maxHeight = video?.heights?.upper,
            profiles = type.profileLevels.map { CapabilityNames.profileName(type.mime, it.profile) ?: "0x%x".format(it.profile) }
                .distinct(),
            maxLevel = CapabilityNames.maxLevelName(type.mime, type.profileLevels),
            hdrProfiles = CapabilityNames.hdrProfiles(type.mime, type.profileLevels),
            fps1080p = fpsFor(1920, 1080)?.maxFps,
            fps4k = fpsFor(3840, 2160)?.maxFps,
            fps8k = (fpsFor(7680, 4320) ?: fpsFor(7680, 3840))?.maxFps,
            achievable4k = fpsFor(3840, 2160)?.achievableFpsUpper,
            secure = "secure-playback" in type.features,
            tunneled = "tunneled-playback" in type.features,
            maxInstances = type.maxSupportedInstances,
        )
    }

    /** Every MIME type (any decoder) that can carry two views: MV-HEVC, MVC, ... Empty on today's headsets. */
    fun multiviewTypes(decoders: List<CodecInfo>): List<String> =
        decoders.flatMap { codec -> codec.types.map { it.mime } }.filter { CapabilityNames.isMultiviewMime(it) }
            .distinct().sorted()
}
