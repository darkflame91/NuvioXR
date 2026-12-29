package com.nuvio.tv.xr.detect

import com.nuvio.tv.xr.detect.NameTokens.Family
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Ordered stereo/projection detection. Pure function of [DetectionInput].
 * 0. The viewer's override wins.
 * 1. Container/codec metadata: MV-HEVC/MVC markers, stereo mode, projection data.
 * 2. Name tokens ([NameTokens]): filename, then stream name, stream description, title.
 * 3. Frame aspect: never alone; decides half vs full of a known packing, the packing of a known VR projection, and
 *    confirms weak tokens (`SBS`, `TB`, `360`, `3D`).
 * 4. Default 2D (MONO / FLAT).
 * Layout and projection are decided separately: each takes the first confident source in that order; a later one that
 * disagrees goes to [DetectedFormat.conflicts]. Explicit "mono" metadata is not confident (muxers write it by default),
 * so a name token can still say stereo.
 */
object FormatDetector {

    /** Display aspect of one eye at which half and full packing are equally likely (16:9). */
    private const val CANONICAL_EYE_ASPECT = 16.0 / 9.0

    /** `3D` with no layout word becomes SBS_FULL / TB_FULL only for clearly double-width / double-height frames. */
    private const val BARE_3D_SBS_MIN_ASPECT = 3.0
    private const val BARE_3D_TB_MAX_ASPECT = 1.0

    /** A known VR projection: packing whose frame aspect is within this factor of mono / SBS / TB (16:9 ERP fits mono). */
    private const val VR_ASPECT_TOLERANCE = 1.15

    /** A bare `180` / `360` token is confirmed only by a frame that fits the projection this closely. */
    private const val VR_ASPECT_CONFIRM_TOLERANCE = 1.05

    fun detect(input: DetectionInput): DetectedFormat {
        input.override?.let {
            val s = DetectionSource.OVERRIDE
            return it.copy(confidence = DetectionConfidence.HIGH, source = s, layoutSource = s, projectionSource = s)
        }
        val acc = Accumulator(aspect(input.metadata))
        input.metadata?.let { acc.applyMetadata(it) }
        for (name in input.names) acc.applyName(name)
        return acc.finish()
    }

    internal fun aspect(meta: StreamMetadata?): Double? {
        val w = meta?.width ?: return null
        val h = meta.height ?: return null
        return if (w > 0 && h > 0) w.toDouble() / h else null
    }

    private enum class LayoutKind { SBS, TB, MV_HEVC, MVC }

    private class Accumulator(val aspect: Double?) {
        var kind: LayoutKind? = null
        var kindConfidence = DetectionConfidence.NONE
        var kindSource = DetectionSource.DEFAULT
        var half: Boolean? = null
        var eye: EyeOrder? = null
        var metadataMono = false

        var projection: Projection? = null
        var projectionConfidence = DetectionConfidence.NONE
        var projectionSource = DetectionSource.DEFAULT

        val hints = ArrayList<String>()
        val conflicts = ArrayList<String>()

        fun applyMetadata(meta: StreamMetadata) {
            val src = DetectionSource.METADATA
            val markerKinds = meta.codecMarkers.map { if (it.layout == StereoLayout.MVC) LayoutKind.MVC else LayoutKind.MV_HEVC }.toSet()
            if (markerKinds.size > 1) conflicts += "metadata: both MV-HEVC and MVC markers ${meta.codecMarkers}; using MV-HEVC"
            val modeKind = when (meta.stereoMode) {
                MetaStereoMode.LEFT_RIGHT, MetaStereoMode.RIGHT_LEFT -> LayoutKind.SBS
                MetaStereoMode.TOP_BOTTOM, MetaStereoMode.BOTTOM_TOP -> LayoutKind.TB
                MetaStereoMode.MULTIVIEW_LEFT_PRIMARY, MetaStereoMode.MULTIVIEW_RIGHT_PRIMARY -> LayoutKind.MV_HEVC
                else -> null
            }
            val markerKind = when {
                LayoutKind.MV_HEVC in markerKinds -> LayoutKind.MV_HEVC
                LayoutKind.MVC in markerKinds -> LayoutKind.MVC
                else -> null
            }
            val k = markerKind ?: modeKind
            if (markerKind != null && modeKind != null && modeKind != markerKind && modeKind != LayoutKind.MV_HEVC) {
                conflicts += "metadata: codec ${markerKind.name} vs stereo mode ${meta.stereoMode}; codec wins"
            }
            if (k != null) setKind(k, DetectionConfidence.HIGH, src)
            eye = when (meta.stereoMode) {
                MetaStereoMode.RIGHT_LEFT, MetaStereoMode.BOTTOM_TOP, MetaStereoMode.MULTIVIEW_RIGHT_PRIMARY -> EyeOrder.RIGHT_FIRST
                MetaStereoMode.LEFT_RIGHT, MetaStereoMode.TOP_BOTTOM, MetaStereoMode.MULTIVIEW_LEFT_PRIMARY -> EyeOrder.LEFT_FIRST
                else -> null
            }
            metadataMono = k == null && meta.stereoMode == MetaStereoMode.MONO

            val parsed = ProjectionDataParser.parse(meta.projectionData, meta.projectionType)
            if (parsed != null && parsed.projection != Projection.FLAT) {
                projection = parsed.projection
                projectionConfidence = DetectionConfidence.HIGH
                projectionSource = src
            }
        }

        fun applyName(name: NameHint) {
            val hits = NameTokens.scan(name.text)
            if (hits.isEmpty()) return
            val layoutHits = hits.filter { it.family != null }
            val projectionHits = hits.filter { it.projection != null || it.isEquirectWord }
            val has3d = hits.any { it.is3d }
            val hasVr = hits.any { it.isVr }

            // Projection from this name.
            val best = projectionHits.maxByOrNull { it.projectionRank }
            var nameProjection: Projection? = null
            var nameProjectionConfidence = DetectionConfidence.NONE
            if (best != null) {
                nameProjection = best.projection ?: if (projectionHits.any { it.projection == Projection.ERP_180 }) Projection.ERP_180 else Projection.ERP_360
                val strong = projectionHits.any { it.strong }
                val context = has3d || hasVr || layoutHits.isNotEmpty() || projectionHits.size > 1
                nameProjectionConfidence = when {
                    strong -> DetectionConfidence.HIGH
                    context || vrAspectFits(nameProjection) -> DetectionConfidence.MEDIUM
                    else -> DetectionConfidence.NONE
                }
                if (nameProjectionConfidence == DetectionConfidence.NONE) {
                    hints += "${best.label}? (${name.source})"
                    nameProjection = null
                }
            }
            if (nameProjection != null) {
                if (projection == null) {
                    projection = nameProjection
                    projectionConfidence = nameProjectionConfidence
                    projectionSource = name.source
                } else if (!sameProjection(projection!!, nameProjection)) {
                    conflicts += "projection: $projectionSource $projection vs ${name.source} $nameProjection; ${projectionSource} wins"
                }
            }
            val vrContext = (projection ?: nameProjection)?.isVr == true

            // Layout from this name.
            val strongLayout = layoutHits.firstOrNull { it.strong }
            val lead = strongLayout ?: layoutHits.firstOrNull()
            var nameKind: LayoutKind? = null
            var nameConfidence = DetectionConfidence.NONE
            if (lead != null) {
                val family = lead.family!!
                if (strongLayout != null) {
                    layoutHits.firstOrNull { it.strong && it.family != family }?.let {
                        conflicts += "${name.source}: ${lead.label} vs ${it.label}; first wins"
                    }
                }
                val context = has3d || hasVr || projectionHits.isNotEmpty() || layoutHits.size > 1
                nameConfidence = when {
                    strongLayout != null -> DetectionConfidence.HIGH
                    context || packedAspectFits(family, vrContext) -> DetectionConfidence.MEDIUM
                    else -> DetectionConfidence.NONE
                }
                if (nameConfidence == DetectionConfidence.NONE) {
                    hints += "${lead.label}? (${name.source})"
                } else {
                    nameKind = if (family == Family.SBS) LayoutKind.SBS else LayoutKind.TB
                }
            } else if (hits.any { it.isFrameSequential }) {
                hints += "FRAMESEQ (${name.source})"  // no layout within the frame; NativeFrameSequential goes by this
            } else if (has3d && !vrContext) {
                // Bare "3D": only a clearly double-width or double-height frame picks the packing.
                when {
                    aspect != null && aspect >= BARE_3D_SBS_MIN_ASPECT -> nameKind = LayoutKind.SBS
                    aspect != null && aspect <= BARE_3D_TB_MAX_ASPECT -> nameKind = LayoutKind.TB
                    else -> hints += "3D (${name.source})"
                }
                if (nameKind != null) nameConfidence = DetectionConfidence.MEDIUM
            }
            if (nameKind == null) return
            val sameFamilyHits = layoutHits.filter { it.family == (if (nameKind == LayoutKind.SBS) Family.SBS else Family.TB) }
            if (kind == null) {
                setKind(nameKind, nameConfidence, name.source)
                if (metadataMono) conflicts += "layout: METADATA mono vs ${name.source} ${nameKind.name}; name wins (mono metadata is not confident)"
            } else if (kind != nameKind) {
                conflicts += "layout: $kindSource ${kind!!.name} vs ${name.source} ${nameKind.name}; $kindSource wins"
                return
            }
            if (half == null) half = sameFamilyHits.firstNotNullOfOrNull { it.half }
            if (eye == null) eye = sameFamilyHits.firstNotNullOfOrNull { it.eye }
        }

        fun setKind(k: LayoutKind, c: DetectionConfidence, s: DetectionSource) {
            kind = k
            kindConfidence = c
            kindSource = s
        }

        /** A weak SBS/TB token is confirmed by a frame that is clearly full-packed (or fits a known VR projection). */
        fun packedAspectFits(family: Family, vrContext: Boolean): Boolean {
            val a = aspect ?: return false
            if (vrContext) return false
            return if (family == Family.SBS) a >= fullSbsThreshold() else a <= fullTbThreshold()
        }

        fun vrAspectFits(p: Projection): Boolean = vrLayoutFromAspect(p, VR_ASPECT_CONFIRM_TOLERANCE) != null

        /** Mono / SBS / TB from the frame aspect for a VR projection; null when the aspect fits none. */
        fun vrLayoutFromAspect(p: Projection, tolerance: Double = VR_ASPECT_TOLERANCE): Wrapped? {
            val a = aspect ?: return null
            val eyeAspect = eyeAspect(p) ?: return null
            val candidates = listOf<Pair<LayoutKind?, Double>>(null to eyeAspect, LayoutKind.SBS to eyeAspect * 2, LayoutKind.TB to eyeAspect / 2)
            val (k, target) = candidates.minByOrNull { abs(ln(a / it.second)) }!!
            return if (abs(ln(a / target)) <= ln(tolerance)) Wrapped(k) else null
        }

        fun finish(): DetectedFormat {
            var finalProjection = projection ?: Projection.FLAT
            // Packing of a VR video from its aspect when nothing named it (and metadata did not say mono).
            if (kind == null && !metadataMono && finalProjection.isVr) {
                val fit = vrLayoutFromAspect(finalProjection)
                val fitKind = fit?.kind
                if (fitKind != null) setKind(fitKind, projectionConfidence, projectionSource)
            }
            val k = kind
            val layout = when (k) {
                null -> StereoLayout.MONO
                LayoutKind.MV_HEVC -> StereoLayout.MV_HEVC
                LayoutKind.MVC -> StereoLayout.MVC
                LayoutKind.SBS -> if (isHalf(Family.SBS, finalProjection)) StereoLayout.SBS_HALF else StereoLayout.SBS_FULL
                LayoutKind.TB -> if (isHalf(Family.TB, finalProjection)) StereoLayout.TB_HALF else StereoLayout.TB_FULL
            }
            // Catalog vocabulary: 180-degree equirect is HEQ_180 for mono content, ERP_180 per eye for stereo.
            if (finalProjection == Projection.ERP_180 && layout == StereoLayout.MONO) finalProjection = Projection.HEQ_180
            if (finalProjection == Projection.HEQ_180 && layout.isStereo) finalProjection = Projection.ERP_180

            val layoutDecided = k != null || metadataMono
            val layoutSrc = when {
                k != null -> kindSource
                metadataMono -> DetectionSource.METADATA
                else -> DetectionSource.DEFAULT
            }
            val layoutConf = when {
                k != null -> kindConfidence
                metadataMono -> DetectionConfidence.MEDIUM
                else -> DetectionConfidence.NONE
            }
            val projDecided = projection != null
            val projSrc = if (projDecided) projectionSource else DetectionSource.DEFAULT
            val decided = listOfNotNull(
                if (layoutDecided) layoutSrc to layoutConf else null,
                if (projDecided) projSrc to projectionConfidence else null,
            )
            if (decided.isEmpty()) {
                return DetectedFormat(
                    StereoLayout.MONO, Projection.FLAT,
                    if (hints.isEmpty()) DetectionConfidence.NONE else DetectionConfidence.LOW,
                    DetectionSource.DEFAULT, hints = hints.distinct(), conflicts = conflicts,
                )
            }
            return DetectedFormat(
                layout = layout,
                projection = finalProjection,
                confidence = decided.minOf { it.second },
                source = decided.minOf { it.first },
                eyeOrder = eye ?: EyeOrder.LEFT_FIRST,
                layoutSource = layoutSrc,
                projectionSource = projSrc,
                hints = hints.distinct(),
                conflicts = conflicts,
            )
        }

        /** Explicit token first; VR is always full (each eye square or 2:1); else the frame aspect; unknown → half. */
        fun isHalf(family: Family, p: Projection): Boolean {
            half?.let { return it }
            if (p.isVr) return false
            val a = aspect ?: return true
            return if (family == Family.SBS) a < fullSbsThreshold() else a > fullTbThreshold()
        }
    }

    /** Wrapper so "fits mono" (kind null) differs from "fits nothing" (null). */
    private class Wrapped(val kind: LayoutKind?)

    /** SBS frame aspect above which full packing (eye = aspect / 2) is closer to 16:9 than half (eye = aspect). */
    private fun fullSbsThreshold() = CANONICAL_EYE_ASPECT * sqrt(2.0)

    /** TB frame aspect below which full packing (eye = aspect * 2) is closer to 16:9 than half (eye = aspect). */
    private fun fullTbThreshold() = CANONICAL_EYE_ASPECT / sqrt(2.0)

    private fun eyeAspect(p: Projection): Double? = when (p) {
        Projection.ERP_360 -> 2.0
        Projection.ERP_180, Projection.HEQ_180,
        Projection.FISHEYE_180, Projection.FISHEYE_190, Projection.FISHEYE_200, Projection.FISHEYE_220 -> 1.0
        Projection.CUBEMAP_3X2, Projection.EAC -> 1.5
        Projection.CUBEMAP_6X1 -> 6.0
        Projection.FLAT, Projection.MESH -> null
    }

    private fun sameProjection(a: Projection, b: Projection): Boolean {
        val norm = { p: Projection -> if (p == Projection.HEQ_180) Projection.ERP_180 else p }
        return norm(a) == norm(b)
    }
}
