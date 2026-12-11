package com.nuvio.xr.runtime.diag

/** A titled block of short lines for the diagnostics screen. */
data class SummarySection(val title: String, val lines: List<String>)

/** Human-readable summary of a [CapabilityReport] (the full detail is in the JSON file). Pure, unit-tested. */
object CapabilitySummary {

    fun sections(report: CapabilityReport): List<SummarySection> = buildList {
        add(openXr(report.openXr))
        add(SummarySection("Video decoders", decoders(report.decoders)))
        add(SummarySection("Displays", report.displays.map(::display).ifEmpty { listOf("none reported") }))
        add(SummarySection("Audio", audio(report.audio)))
        add(SummarySection("Device", device(report)))
        if (report.errors.isNotEmpty()) {
            add(SummarySection("Collection errors", report.errors.map { "${it.section}: ${it.message}" }))
        }
    }

    private fun openXr(x: OpenXrInfo): SummarySection {
        val lines = mutableListOf("${x.status}: ${x.statusDetail}")
        if (x.runtimeName != null) {
            lines += "Runtime: ${x.runtimeName} ${x.runtimeVersion.orEmpty()} (OpenXR ${x.instanceApiVersion ?: "?"}, " +
                "loader ${x.loaderHeaderVersion ?: "?"})"
        }
        x.system?.let {
            lines += "System: ${it.name}, max swapchain ${it.maxSwapchainImageWidth}x${it.maxSwapchainImageHeight}, " +
                "${it.maxLayerCount} layers, tracking rot/pos ${yn(it.orientationTracking)}/${yn(it.positionTracking)}"
        }
        x.viewConfigurations.forEach { c ->
            val view = c.views.firstOrNull()
            lines += "${c.type.removePrefix("XR_VIEW_CONFIGURATION_TYPE_")}: ${c.views.size} views" +
                (view?.let { ", recommended ${it.recommendedWidth}x${it.recommendedHeight} (max ${it.maxWidth}x${it.maxHeight})" } ?: "") +
                ", blend ${c.blendModes.joinToString("/") { it.removePrefix("XR_ENVIRONMENT_BLEND_MODE_") }.ifEmpty { "-" }}"
        }
        if (x.instanceExtensions.isNotEmpty()) {
            lines += "Instance extensions: ${x.instanceExtensions.size}"
            val notable = x.instanceExtensions.map { it.name }.filter(CapabilityNames::isNotableExtension)
            if (notable.isNotEmpty()) lines += "Notable: ${notable.joinToString()}"
        }
        x.passthrough?.let { p ->
            lines += if (p.fbExtensionVersion == 0) "Passthrough: XR_FB_passthrough not offered"
            else "Passthrough: XR_FB_passthrough v${p.fbExtensionVersion}, supported ${p.supportsPassthrough ?: "?"}" +
                (if (p.capabilities.isNotEmpty()) " (${p.capabilities.joinToString()})" else "")
        }
        if (x.glesMin != null) lines += "GLES required: ${x.glesMin} .. ${x.glesMax}"
        x.session?.let { s ->
            if (!s.created) {
                lines += "Session probe: not created (${s.xrResultName ?: s.error ?: "?"})"
            } else {
                lines += "Swapchain formats: ${s.swapchainFormats.size} (${s.swapchainFormats.take(6).joinToString { CapabilityNames.glFormatName(it) }}" +
                    (if (s.swapchainFormats.size > 6) ", ..." else "") + ")"
                lines += "Reference spaces: ${s.referenceSpaces.joinToString { it.removePrefix("XR_REFERENCE_SPACE_TYPE_") }}"
                if (s.displayRefreshRates.isNotEmpty()) {
                    lines += "Refresh rates: ${s.displayRefreshRates.joinToString { fmt(it.toDouble()) }} Hz" +
                        (s.currentDisplayRefreshRate?.let { " (current ${fmt(it.toDouble())})" } ?: "")
                }
            }
        }
        x.sessionSkipped?.let { lines += "Session probe skipped: $it" }
        return SummarySection("OpenXR", lines)
    }

    private fun decoders(decoders: List<CodecInfo>): List<String> {
        val lines = mutableListOf<String>()
        CodecSummary.summarize(decoders).forEach { (mime, list) ->
            if (list.isEmpty()) {
                lines += "$mime: no decoder"
                return@forEach
            }
            list.filter { it.hardware }.ifEmpty { list }.forEach { d ->
                lines += "$mime ${d.name}${if (d.hardware) "" else " (sw)"}: max ${d.maxWidth}x${d.maxHeight}, " +
                    "1080p ${fmt(d.fps1080p)} / 4K ${fmt(d.fps4k)} / 8K ${fmt(d.fps8k)} fps" +
                    (d.achievable4k?.let { " (4K measured ${fmt(it)})" } ?: "") +
                    ", ${d.profiles.joinToString("/")} up to ${d.maxLevel ?: "?"}" +
                    (if (d.hdrProfiles.isNotEmpty()) ", HDR ${d.hdrProfiles.joinToString("/")}" else "") +
                    (if (d.secure) ", secure" else "") + (if (d.tunneled) ", tunneled" else "")
            }
        }
        val multiview = CodecSummary.multiviewTypes(decoders)
        lines += "Multiview (MV-HEVC/MVC) types: ${multiview.joinToString().ifEmpty { "none" }}"
        lines += "${decoders.size} decoders in total (full list in the JSON report)"
        return lines
    }

    private fun display(d: DisplayInfo): String =
        "#${d.id} ${d.name}: ${d.width}x${d.height} @ ${fmt(d.refreshRate.toDouble())} Hz, modes " +
            d.modes.joinToString { "${it.width}x${it.height}@${fmt(it.refreshRate.toDouble())}" }.ifEmpty { "-" } +
            ", HDR ${d.hdrTypes.joinToString("/").ifEmpty { "none" }}"

    private fun audio(a: AudioInfo?): List<String> {
        if (a == null) return listOf("not collected")
        val s = a.spatializer
        val lines = mutableListOf(
            if (!s.apiPresent) "Spatializer: API not present (Android < 12L)"
            else "Spatializer: level ${s.immersiveAudioLevel}, available ${s.available}, enabled ${s.enabled}, " +
                "head tracker ${s.headTrackerAvailable ?: "?"}" +
                (if (s.canSpatialize.isNotEmpty()) ", can spatialize " + s.canSpatialize.entries.joinToString { "${it.key}=${yn(it.value)}" } else ""),
            "Output: ${a.outputSampleRate ?: "?"} Hz, ${a.outputFramesPerBuffer ?: "?"} frames/buffer",
        )
        a.outputDevices.forEach { d ->
            lines += "${d.type} \"${d.productName}\": channels ${d.channelCounts.joinToString().ifEmpty { "any" }}, " +
                "encodings ${d.encodings.joinToString { CapabilityNames.encodingName(it) }.ifEmpty { "any" }}"
        }
        val direct = a.directPlayback.filterValues { it }.keys
        lines += "Direct playback: ${direct.joinToString().ifEmpty { "none" }}"
        return lines
    }

    private fun device(r: CapabilityReport): List<String> {
        val d = r.device ?: return listOf("not collected")
        return listOf(
            "${d.manufacturer} ${d.model} (${d.device}), Android ${d.androidRelease} / SDK ${d.sdkInt}",
            "SoC ${d.socManufacturer ?: "?"} ${d.socModel ?: "?"}, GLES ${d.glEsVersion ?: "?"}, RAM ${d.totalRamMb ?: "?"} MB",
            "XR features: " + d.xrSystemFeatures.entries.joinToString { "${it.key.substringAfterLast('.')}=${yn(it.value)}" },
            "App ${r.app.packageName} ${r.app.versionName ?: ""} (${r.app.versionCode})${if (r.app.debuggable) " debug" else ""}",
        )
    }

    private fun yn(value: Boolean) = if (value) "yes" else "no"

    /** "72", "72.5", or "-" for null. */
    fun fmt(value: Double?): String = when {
        value == null -> "-"
        value == Math.floor(value) && value < 1e9 -> value.toLong().toString()
        else -> "%.1f".format(java.util.Locale.ROOT, value)
    }
}
