package com.nuvio.xr.runtime.color

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ColorMathTest {

    private val hdr10 = XrVideoColor(XrVideoColor.Transfer.PQ, XrVideoColor.Primaries.BT2020, bitDepth = 10, maxCllNits = 1000)
    private val hlg = XrVideoColor(XrVideoColor.Transfer.HLG, XrVideoColor.Primaries.BT2020, bitDepth = 10)

    private fun near(expected: Double, actual: Double, tolerance: Double, message: String = "") =
        assertTrue(abs(expected - actual) <= tolerance, "$message expected $expected ± $tolerance, got $actual")

    @Test
    fun pqMatchesSt2084ReferencePoints() {
        // ST 2084 / BT.2100 reference: 100 nits -> 0.5081, 203 nits (BT.2408 reference white) -> 0.5807,
        // 1000 nits -> 0.7518, 10000 nits -> 1.0; PQ 0.5 -> 92.25 nits.
        near(0.50808, ColorMath.nitsToPq(100.0), 1e-4)
        near(0.58069, ColorMath.nitsToPq(203.0), 1e-4)
        near(0.75183, ColorMath.nitsToPq(1000.0), 1e-4)
        near(1.0, ColorMath.nitsToPq(10000.0), 1e-9)
        near(92.25, ColorMath.pqToNits(0.5), 0.05)
        near(0.0, ColorMath.pqToNits(0.0), 1e-9)
        for (nits in listOf(0.1, 1.0, 48.0, 203.0, 1000.0, 4000.0)) {
            near(nits, ColorMath.pqToNits(ColorMath.nitsToPq(nits)), nits * 1e-6, "round trip")
        }
    }

    @Test
    fun hlgMatchesBt2100AndBt2408() {
        // Inverse OETF is continuous at 0.5 (scene 1/12); BT.2408: 75 % HLG = 203 nits on a 1000-nit display; peak 1000.
        val half = ColorMath.hlgToNits(doubleArrayOf(0.5, 0.5, 0.5))
        near(1000.0 * (1.0 / 12.0).let { Math.pow(it, 1.2) }, half[0], 1e-3)
        near(203.0, ColorMath.hlgToNits(doubleArrayOf(0.75, 0.75, 0.75))[1], 1.0)
        near(1000.0, ColorMath.hlgToNits(doubleArrayOf(1.0, 1.0, 1.0))[2], 0.01)
        near(0.0, ColorMath.hlgToNits(doubleArrayOf(0.0, 0.0, 0.0))[0], 1e-12)
    }

    @Test
    fun hlgOotfUsesTheLumaOfTheStreamsPrimaries() {
        val signal = doubleArrayOf(0.9, 0.3, 0.1)  // saturated: the two luma weightings differ clearly
        val scene = DoubleArray(3) { val e = signal[it]; if (e >= 0.5) (Math.exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0 else e * e / 3.0 }
        for ((bt2020, luma) in listOf(true to ColorMath.LUMA_2020, false to ColorMath.LUMA_709)) {
            val nits = ColorMath.hlgToNits(signal, bt2020)
            val gain = 1000.0 * Math.pow(ColorMath.dot(luma, scene), 0.2)
            for (i in 0..2) near(gain * scene[i], nits[i], 1e-9, "bt2020=$bt2020 [$i]")
        }
        assertTrue(ColorMath.hlgToNits(signal, true)[0] != ColorMath.hlgToNits(signal, false)[0], "weightings differ")
        // hdrToSdr follows the uniform flag (u[10]: BT.2020 stream or not).
        val u709 = ColorMath.uniforms(hlg.copy(primaries = XrVideoColor.Primaries.BT709), XrToneMapping.DEFAULT)
        assertEquals(0f, u709[10])
        assertTrue(ColorMath.hdrToSdr(signal, u709).any { it > 0.0 })
    }

    @Test
    fun yuvTargetIsNeverRequestedForNonVideoTextures() {
        val ext = XrToneMapping(yuv = XrToneMapping.YuvSampling.YUV_TARGET)
        assertEquals(1f, ColorMath.uniforms(XrVideoColor.SDR_DEFAULT, ext, videoSource = true)[3])
        assertEquals(1f, ColorMath.uniforms(XrVideoColor.SDR_DEFAULT, ext, videoSource = true)[11])
        val panel = ColorMath.uniforms(XrVideoColor.SDR_DEFAULT, ext, videoSource = false)
        assertEquals(0f, panel[3], "yuv=ext must not reach panels")
        assertEquals(0f, panel[11])
        assertEquals(0f, ColorMath.uniforms(hdr10, XrToneMapping.DEFAULT, videoSource = false)[3])
    }

    @Test
    fun bt2390EetfKeepsLowLevelsAndLandsPeakOnTarget() {
        val u = ColorMath.uniforms(hdr10, XrToneMapping.DEFAULT)
        assertEquals(1000f, u[4])
        assertEquals(203f, u[5])
        val ks = u[8].toDouble()
        near(1.5 * ColorMath.nitsToPq(203.0) / ColorMath.nitsToPq(1000.0) - 0.5, ks, 1e-5, "knee start")
        // Below the knee (~95 nits): unchanged; the source peak lands on the target; monotonic in between.
        near(10.0, ColorMath.toneMapNits(10.0, 2, u), 1e-9)
        near(80.0, ColorMath.toneMapNits(80.0, 2, u), 1e-9)
        near(203.0, ColorMath.toneMapNits(1000.0, 2, u), 0.05)
        near(203.0, ColorMath.toneMapNits(4000.0, 2, u), 0.05, "above the stated peak")
        var previous = 0.0
        for (nits in 1..1000) {
            val out = ColorMath.toneMapNits(nits.toDouble(), 2, u)
            assertTrue(out >= previous - 1e-9 && out <= 203.0 + 1e-6, "monotonic and bounded at $nits")
            previous = out
        }
        // Source fits the target: identity up to the target, then clip.
        val fits = ColorMath.uniforms(hdr10.copy(maxCllNits = 150), XrToneMapping(targetPeakNits = 203f))
        assertTrue(fits[8] >= 1f)
        near(140.0, ColorMath.toneMapNits(140.0, 2, fits), 1e-9)
    }

    @Test
    fun hableAndClipAreBounded() {
        val u = ColorMath.uniforms(hdr10, XrToneMapping(XrToneMapping.Operator.HABLE))
        near(0.0, ColorMath.toneMapNits(0.0, 3, u), 1e-9)
        near(203.0, ColorMath.toneMapNits(1000.0, 3, u), 1e-3, "white = source peak")
        assertTrue(ColorMath.toneMapNits(100.0, 3, u) in 50.0..203.0)
        near(203.0, ColorMath.toneMapNits(500.0, 1, u), 1e-9)
        near(50.0, ColorMath.toneMapNits(50.0, 1, u), 1e-9)
    }

    @Test
    fun sourcePeakUsesMaxCllThenMasteringThenDefault() {
        assertEquals(1000.0, ColorMath.sourcePeakNits(hdr10))
        assertEquals(4000.0, ColorMath.sourcePeakNits(hdr10.copy(maxCllNits = 0, masteringMaxNits = 4000)))
        assertEquals(1000.0, ColorMath.sourcePeakNits(hdr10.copy(maxCllNits = 0)))
        assertEquals(100.0, ColorMath.sourcePeakNits(hdr10.copy(maxCllNits = 20)))
        assertEquals(1000.0, ColorMath.sourcePeakNits(hlg.copy(maxCllNits = 4000)))
    }

    @Test
    fun gamutMatrixKeepsWhiteAndLuminance() {
        val white = ColorMath.mat3(ColorMath.BT2020_TO_BT709, doubleArrayOf(1.0, 1.0, 1.0))
        white.forEach { near(1.0, it, 1e-5) }
        val red2020 = doubleArrayOf(0.5, 0.0, 0.0)
        val red709 = ColorMath.mat3(ColorMath.BT2020_TO_BT709, red2020)
        near(ColorMath.dot(ColorMath.LUMA_2020, red2020), ColorMath.dot(ColorMath.LUMA_709, red709), 2e-4, "luminance")
        near(0.8302455, red709[0], 1e-6)
        assertTrue(red709[1] < 0 && red709[2] < 0, "pure BT.2020 red is outside BT.709")
    }

    @Test
    fun softGamutMappingFitsAndKeepsInGamutColours() {
        val inside = doubleArrayOf(0.4, 0.3, 0.2)
        ColorMath.gamutMap(inside, 1).forEachIndexed { i, v -> near(inside[i], v, 1e-12, "well inside: untouched") }
        for (mode in 1..2) {
            val out = ColorMath.gamutMap(doubleArrayOf(0.8302455, -0.0622750, -0.0090755), mode)
            out.forEach { assertTrue(it in -1e-9..1.0 + 1e-9, "mode $mode in range: ${out.toList()}") }
            near(ColorMath.dot(ColorMath.LUMA_709, doubleArrayOf(0.8302455, -0.0622750, -0.0090755)),
                ColorMath.dot(ColorMath.LUMA_709, out), 1e-9, "luminance kept")
            assertTrue(out[0] > out[1] && out[0] > out[2], "still red")
        }
        // Soft starts compressing before the edge (r > 0.9), hard does not.
        val nearEdge = doubleArrayOf(0.95, 0.2, 0.2)
        ColorMath.gamutMap(nearEdge, 2).forEachIndexed { i, v -> near(nearEdge[i], v, 1e-12) }
        assertTrue(ColorMath.gamutMap(nearEdge, 1)[0] < 0.95)
    }

    @Test
    fun hdrToSdrEndToEnd() {
        val u = ColorMath.uniforms(hdr10, XrToneMapping.DEFAULT)
        // PQ black -> 0; 1000-nit white -> display white; 50-nit grey -> 50/203 linear (below the knee).
        ColorMath.hdrToSdr(doubleArrayOf(0.0, 0.0, 0.0), u).forEach { near(0.0, it, 1e-9) }
        ColorMath.hdrToSdr(DoubleArray(3) { ColorMath.nitsToPq(1000.0) }, u).forEach { near(1.0, it, 1e-4) }
        ColorMath.hdrToSdr(DoubleArray(3) { ColorMath.nitsToPq(50.0) }, u).forEach { near(50.0 / 203.0, it, 1e-5) }
        // HLG reference white (75 %) -> 203 nits before roll-off, compressed a little by the knee at ~95 nits.
        val hlgU = ColorMath.uniforms(hlg, XrToneMapping.DEFAULT)
        val hlgWhite = ColorMath.hdrToSdr(doubleArrayOf(0.75, 0.75, 0.75), hlgU)
        assertTrue(hlgWhite[0] in 0.7..0.95, "HLG reference white ${hlgWhite[0]}")
        // Every output is inside [0, 1] for saturated inputs.
        for (r in listOf(0.0, 0.5, 1.0)) for (g in listOf(0.0, 0.5, 1.0)) for (b in listOf(0.0, 0.5, 1.0)) {
            ColorMath.hdrToSdr(doubleArrayOf(r, g, b), u).forEach { assertTrue(it in 0.0..1.0) }
        }
    }

    @Test
    fun sdrAndOffKeepThePlainSrgbDecode() {
        val sdr = ColorMath.uniforms(XrVideoColor.SDR_DEFAULT, XrToneMapping.DEFAULT)
        assertEquals(0f, sdr[0])
        assertEquals(0f, sdr[3], "AUTO keeps the implicit conversion for SDR")
        near(0.21404, ColorMath.shade(doubleArrayOf(0.5, 0.5, 0.5), sdr)[0], 1e-5)
        val off = ColorMath.uniforms(hdr10, XrToneMapping(XrToneMapping.Operator.OFF))
        near(0.21404, ColorMath.shade(doubleArrayOf(0.5, 0.5, 0.5), off.also { it[3] = 0f })[1], 1e-5)
        near(0.5, ColorMath.linearToSrgb(ColorMath.srgbToLinear(0.5)), 1e-12)
        assertEquals(1f, ColorMath.uniforms(hdr10, XrToneMapping.DEFAULT)[3], "AUTO uses GL_EXT_YUV_target for HDR")
    }

    @Test
    fun yuvMatricesMatchTheStandards() {
        fun rgb(color: XrVideoColor, y: Int, cb: Int, cr: Int): DoubleArray {
            val max = (1 shl color.bitDepth) - 1.0
            return ColorMath.yuvToRgb(doubleArrayOf(y / max, cb / max, cr / max), ColorMath.uniforms(color, XrToneMapping.DEFAULT))
        }
        val bt709 = XrVideoColor()
        rgb(bt709, 235, 128, 128).forEach { near(1.0, it, 1e-5) }
        rgb(bt709, 16, 128, 128).forEach { near(0.0, it, 1e-5) }
        // BT.709 100 % red: Y'CbCr (63, 102, 240).
        val red = rgb(bt709, 63, 102, 240)
        near(1.0, red[0], 0.01); near(0.0, red[1], 0.01); near(0.0, red[2], 0.01)
        val bt2020 = XrVideoColor(primaries = XrVideoColor.Primaries.BT2020, bitDepth = 10)
        rgb(bt2020, 940, 512, 512).forEach { near(1.0, it, 1e-5) }
        rgb(bt2020, 64, 512, 512).forEach { near(0.0, it, 1e-5) }
        // Full range: Media3's BT.2020 full-range matrix (Cr -> R 1.4746, Cb -> B 1.8814).
        val (_, m) = ColorMath.yuvTransform(XrVideoColor.Primaries.BT2020, XrVideoColor.Range.FULL, 10)
        near(1.4746, m[6], 1e-4); near(1.8814, m[5], 1e-4); near(-0.16455, m[4], 1e-4); near(-0.57135, m[7], 1e-4)
    }
}
