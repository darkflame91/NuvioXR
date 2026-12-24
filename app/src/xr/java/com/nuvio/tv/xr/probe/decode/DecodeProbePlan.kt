package com.nuvio.tv.xr.probe.decode

/**
 * What probe (g) decodes. Pure: unit-tested.
 *
 * Paths are relative to the local test media server (`xr-scripts/device.sh serve` + `connect`, reached from the headset
 * as `http://127.0.0.1:8765/`). Most are catalog items (`xr-scripts/catalog.json`); `probe/...` are realistic-bitrate
 * files made from real content for this probe (see notes:TESTING section 3). A missing file is reported as skipped.
 *
 * [doubleRate] items simulate the output of the MV-HEVC / MVC rewrite (ARCHITECTURE-bitstream.md): one single-layer stream with
 * both views, i.e. twice the frames per second at about twice the bitrate. The probe decodes them unpaced (how fast
 * can the hardware go) and paced at 2x the nominal frame rate (does a player keep up without drops).
 */
data class DecodeItem(
    val id: String,
    val path: String,
    val label: String,
    val nominalFps: Double,
    val doubleRate: Boolean = false,
    /** Also run every other hardware decoder (and the software one, if [compareSoftware]) for this item. */
    val compareCodecs: Boolean = false,
    val compareSoftware: Boolean = false,
    val notes: String = "",
)

object DecodeProbePlan {
    const val DEFAULT_BASE_URL = "http://127.0.0.1:8765"

    /** Unpaced pass: stop after this many output frames (looping short files) or [UNPACED_MAX_MS]. */
    const val UNPACED_MAX_FRAMES = 900
    const val UNPACED_MIN_FRAMES = 300
    const val UNPACED_MAX_MS = 30_000L
    /** Paced passes run this long (looping short files). */
    const val PACED_MS = 10_000L
    /** Codec comparison passes (alternative decoders) are shorter. */
    const val COMPARE_MAX_FRAMES = 450
    const val COMPARE_MAX_MS = 15_000L

    val ITEMS: List<DecodeItem> = listOf(
        DecodeItem("h264_1080p30", "2d/ref_1080p_h264_sdr_30fps.mp4", "1080p H.264 30 fps (synthetic, 0.8 Mbps)", 30.0,
            compareCodecs = true, compareSoftware = true),
        DecodeItem("h264_1080p60", "2d/fps_59.94_1080p.mp4", "1080p H.264 59.94 fps (synthetic; highest fps in catalog)",
            60000.0 / 1001),
        DecodeItem("h264_1080p30_real", "real/bbb_1080p_60s.mp4", "1080p H.264 30 fps (Big Buck Bunny, 2.3 Mbps)", 30.0),
        DecodeItem("h264_1080p30_30mbps", "probe/h264_1080p30_bbb_30mbps.mp4",
            "1080p H.264 30 fps, 30 Mbps, B-frames (Blu-ray-like AVC; MVC rewrite proxy)", 30.0, doubleRate = true),
        DecodeItem("mvc_trailer_base", "probe/mvc_trailer_base_1080p24.mp4",
            "Real 3D MVC trailer 1080p 23.976, 37.5 Mbps, MVC NALs inline (decoder sees base view)", 24000.0 / 1001,
            doubleRate = true, notes = "MVC rewrite proxy: base view at 2x = 47.95 fps"),
        DecodeItem("lg_hsbs_real", "probe/lg_hsbs_1080p24.mp4", "Real HSBS 3D 1080p 23.976 H.264, 11 Mbps",
            24000.0 / 1001),
        DecodeItem("hevc_1080p30_mvhevc", "3d/mvhevc_1080p_labelled.mov",
            "MV-HEVC 1080p 30 fps (base view only; layer-1 NALs inline)", 30.0, doubleRate = true, compareCodecs = true,
            compareSoftware = true, notes = "Hardware HEVC decoder given both layers: base view decode check"),
        DecodeItem("hevc_1080p30_16mbps", "probe/hevc_1080p30_bbb_16mbps.mp4",
            "1080p HEVC 30 fps, 16 Mbps, B-frames (MV-HEVC rewrite proxy)", 30.0, doubleRate = true),
        DecodeItem("hevc_mvhevc_fate", "ext/fate_hevc_multiview.mov", "MV-HEVC FATE sample 1080p (11 frames, looped)",
            30.0),
        DecodeItem("hevc_2160p30_sdr", "2d/ref_2160p_hevc_sdr_30fps.mp4", "4K HEVC Main 30 fps SDR (synthetic)", 30.0,
            compareCodecs = true),
        DecodeItem("hevc_2160p30_hdr10", "2d/ref_2160p_hevc_hdr10_30fps.mp4", "4K HEVC Main10 30 fps HDR10 (synthetic)",
            30.0),
        DecodeItem("hevc_2160p30_hlg", "2d/ref_2160p_hevc_hlg_30fps.mp4", "4K HEVC Main10 30 fps HLG (synthetic)", 30.0),
        DecodeItem("hevc_2160p30_40mbps", "probe/hevc_2160p30_bbb_40mbps.mp4",
            "4K HEVC 30 fps, 40 Mbps, B-frames (4K MV-HEVC rewrite proxy)", 30.0, doubleRate = true),
        DecodeItem("h264_fsbs_3840x1080", "3d/fsbs_3840x1080_meta.mp4", "Full SBS 3840x1080 H.264 30 fps", 30.0),
        DecodeItem("h264_ftb_1920x2160", "3d/ftb_1920x2160_meta.mp4", "Full TB 1920x2160 H.264 30 fps", 30.0),
        DecodeItem("hevc_erp360_3840x1920", "vr/erp360_mono_3840x1920_meta.mp4", "360 ERP 3840x1920 HEVC 30 fps", 30.0),
        DecodeItem("hevc_erp360tb_2880x2880", "vr/erp360_tb_2880x2880_meta.mp4", "360 TB 2880x2880 HEVC 30 fps", 30.0),
    )

    /**
     * Items for one run. [singleUrl] (extra `url`) probes just that file (at [singleFps], default 30, with a
     * double-rate pass); otherwise every item of [ITEMS] (optionally filtered by id substring [only]) against [baseUrl].
     */
    fun resolve(baseUrl: String?, singleUrl: String?, singleFps: Double?, only: String?): List<Pair<DecodeItem, String>> {
        if (!singleUrl.isNullOrBlank()) {
            val name = singleUrl.substringBefore('?').substringAfterLast('/').ifBlank { "custom" }
            val item = DecodeItem("custom", name, "Custom: $name", singleFps?.takeIf { it > 0 } ?: 30.0,
                doubleRate = true, compareCodecs = true)
            return listOf(item to singleUrl.trim())
        }
        val base = (baseUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL).trim().trimEnd('/')
        val filters = only?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return ITEMS.filter { item -> filters.isEmpty() || filters.any { item.id.contains(it) } }
            .map { it to "$base/${it.path}" }
    }

    /** Cache file name for a URL: stable, filesystem-safe. */
    fun cacheName(url: String): String {
        val tail = url.substringBefore('?').substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        val hash = Integer.toHexString(url.hashCode())
        return "$hash-$tail"
    }
}

/** Codec facts the chooser needs (from MediaCodecInfo). */
data class CodecCandidate(
    val name: String,
    val hardware: Boolean,
    val alias: Boolean = false,
    val sizeSupported: Boolean = true,
    /** Secure-only decoder (needs a protected surface): never used by the probe, listed for the record. */
    val secure: Boolean = false,
) {
    val usable: Boolean get() = sizeSupported && !alias && !secure
}

object CodecRanking {
    /**
     * Ranks decoders for one stream: hardware before software, then Qualcomm Codec2 (`c2.qti.*`) before Qualcomm OMX
     * (`OMX.qcom.*`) before other hardware; size-unsupported, secure-only and aliases last. Stable within a class.
     */
    fun rank(candidates: List<CodecCandidate>): List<CodecCandidate> =
        candidates.withIndex().sortedWith(
            compareBy<IndexedValue<CodecCandidate>>(
                { if (it.value.sizeSupported && !it.value.secure) 0 else 1 },
                { if (it.value.alias) 1 else 0 },
                { if (it.value.hardware) 0 else 1 },
                { vendorRank(it.value.name) },
                { it.index },
            ),
        ).map { it.value }

    private fun vendorRank(name: String): Int = when {
        name.startsWith("c2.qti.", ignoreCase = true) -> 0
        name.startsWith("OMX.qcom.", ignoreCase = true) -> 1
        else -> 2
    }

    /** The decoder the probe uses for the main passes. */
    fun primary(candidates: List<CodecCandidate>): CodecCandidate? =
        rank(candidates).firstOrNull { it.usable }

    /** Other decoders worth comparing: other hardware decoders and (optionally) the best software one. */
    fun alternates(candidates: List<CodecCandidate>, includeSoftware: Boolean): List<CodecCandidate> {
        val ranked = rank(candidates).filter { it.usable }
        val first = ranked.firstOrNull() ?: return emptyList()
        val hw = ranked.filter { it.hardware && it.name != first.name }
        val sw = if (includeSoftware) ranked.filter { !it.hardware && it.name != first.name }.take(1) else emptyList()
        return hw + sw
    }
}
