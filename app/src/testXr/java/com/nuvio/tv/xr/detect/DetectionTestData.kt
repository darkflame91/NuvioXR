package com.nuvio.tv.xr.detect

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Builders for projection payloads as Media3 hands them over (MP4 `proj` box, raw Matroska `ProjectionPrivate`). */
object DetectionTestData {
    val LR = MetaStereoMode.LEFT_RIGHT
    val TB = MetaStereoMode.TOP_BOTTOM

    /** Left/right equirect bound of a VR180 file (0.25 of the width cropped on each side). */
    const val VR180_BOUND = 0x40000000L

    private fun bytes(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()

    private fun DataOutputStream.u32(v: Long) = writeInt(v.toInt())

    private fun box(type: String, body: ByteArray): ByteArray = bytes {
        u32(8L + body.size)
        writeBytes(type)
        write(body)
    }

    /** `equi` body: version/flags, top, bottom, left, right. Also the Matroska ProjectionPrivate for equirect. */
    fun equiBody(left: Long, right: Long = left, top: Long = 0, bottom: Long = 0) = bytes {
        u32(0); u32(top); u32(bottom); u32(left); u32(right)
    }

    fun mkvEqui(bound: Long): ByteArray = equiBody(bound)

    /** Matroska ProjectionPrivate for cubemap: version/flags, layout 0, padding 0. */
    fun mkvCubemap(): ByteArray = ByteArray(12)

    private fun prhd() = box("prhd", ByteArray(16))

    fun mp4Proj(child: ByteArray): ByteArray = box("proj", prhd() + child)

    fun mp4ProjEqui(bound: Long): ByteArray = mp4Proj(box("equi", equiBody(bound)))

    fun mp4ProjCubemap(): ByteArray = mp4Proj(box("cbmp", ByteArray(12)))

    fun mp4ProjMesh(): ByteArray = mp4Proj(box("mshp", ByteArray(12)))
}
