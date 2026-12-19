package com.nuvio.tv.xr.detect

/**
 * Reads the projection out of Media3 `Format.projectionData` (P3.2).
 * - MP4: Media3 passes the whole `proj` box from `sv3d` (`prhd` + one of `equi` / `cbmp` / `mshp`).
 * - Matroska: the forked `dvmkv/MatroskaExtractor` passes the raw `ProjectionPrivate` payload, without `ProjectionType`.
 *   Its layout follows the MP4 boxes' bodies: `equi` body (20 bytes: version/flags + 4 bounds), `cbmp` body
 *   (12 bytes: version/flags + layout + padding) or an `mshp` body. Without the type the size decides.
 * Unknown or malformed data returns null (the caller falls back to names / default).
 */
object ProjectionDataParser {

    data class Parsed(val type: MetaProjectionType, val projection: Projection, val horizontalFovDegrees: Int? = null)

    fun parse(data: ByteArray?, mkvType: MetaProjectionType? = null): Parsed? {
        if (mkvType == MetaProjectionType.RECTANGULAR) return Parsed(MetaProjectionType.RECTANGULAR, Projection.FLAT)
        if (data == null || data.isEmpty()) {
            return when (mkvType) {
                MetaProjectionType.EQUIRECTANGULAR -> Parsed(mkvType, Projection.ERP_360, 360)
                MetaProjectionType.CUBEMAP -> Parsed(mkvType, Projection.CUBEMAP_3X2)
                MetaProjectionType.MESH -> Parsed(mkvType, Projection.MESH)
                else -> null
            }
        }
        if (data.size >= 8 && fourCc(data, 4) == "proj") return parseProjBox(data)
        if (data.size >= 8 && fourCc(data, 4) == "mshp") return Parsed(MetaProjectionType.MESH, Projection.MESH)
        if (data.size >= 8 && fourCc(data, 4) == "equi") return parseEquiBody(data, 8, data.size)
        if (data.size >= 8 && fourCc(data, 4) == "cbmp") return parseCbmpBody()
        // Raw Matroska ProjectionPrivate.
        return when (mkvType ?: inferMkvType(data)) {
            MetaProjectionType.EQUIRECTANGULAR -> parseEquiBody(data, 0, data.size)
            MetaProjectionType.CUBEMAP -> parseCbmpBody()
            MetaProjectionType.MESH -> Parsed(MetaProjectionType.MESH, Projection.MESH)
            else -> null
        }
    }

    private fun inferMkvType(data: ByteArray): MetaProjectionType? = when (data.size) {
        20 -> MetaProjectionType.EQUIRECTANGULAR
        12 -> MetaProjectionType.CUBEMAP
        else -> null
    }

    private fun parseProjBox(data: ByteArray): Parsed? {
        val end = minOf(data.size, u32(data, 0).toInt().takeIf { it in 8..data.size } ?: data.size)
        var pos = 8
        while (pos + 8 <= end) {
            val size = u32(data, pos).toInt()
            if (size < 8 || pos + size > end) return null
            when (fourCc(data, pos + 4)) {
                "equi" -> return parseEquiBody(data, pos + 8, pos + size)
                "cbmp" -> return parseCbmpBody()
                "mshp" -> return Parsed(MetaProjectionType.MESH, Projection.MESH)
            }
            pos += size
        }
        return null
    }

    /** `equi` full-box body: version/flags, then top/bottom/left/right bounds as 0.32 fixed-point fractions. */
    private fun parseEquiBody(data: ByteArray, start: Int, end: Int): Parsed {
        if (end - start < 20) return Parsed(MetaProjectionType.EQUIRECTANGULAR, Projection.ERP_360, 360)
        val left = u32(data, start + 12)
        val right = u32(data, start + 16)
        val covered = 1.0 - (left + right).toDouble() / 4294967296.0
        val fov = (360.0 * covered).let { if (it.isFinite() && it > 0) it else 360.0 }.toInt()
        val projection = if (fov > 270) Projection.ERP_360 else Projection.ERP_180
        return Parsed(MetaProjectionType.EQUIRECTANGULAR, projection, fov)
    }

    /** `cbmp` full-box body: version/flags, layout (0 = the only defined layout, 3x2), padding. */
    private fun parseCbmpBody(): Parsed =
        Parsed(MetaProjectionType.CUBEMAP, Projection.CUBEMAP_3X2)

    private fun u32(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0xff) shl 24) or ((b[at + 1].toLong() and 0xff) shl 16) or
            ((b[at + 2].toLong() and 0xff) shl 8) or (b[at + 3].toLong() and 0xff)

    private fun fourCc(b: ByteArray, at: Int): String = String(CharArray(4) { (b[at + it].toInt() and 0xff).toChar() })
}
