package com.nuvio.xr.runtime.depth

import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** P6.7c scene cuts, on drawn pictures: a scene is a grid of flat coloured blocks, [shift]ed to pan. */
class SceneCutTest {
    private val width = 384
    private val height = 224

    /**
     * [seed] picks the layout; [hue] the colour family; [gain] / [lift] change brightness (flash, fade, dark scene);
     * [noise] is per-pixel grain; [bars] rows at top and bottom stay black.
     */
    private fun picture(
        seed: Int,
        hue: IntArray = WARM,
        shift: Int = 0,
        gain: Float = 1f,
        lift: Int = 0,
        noise: Int = 0,
        noiseSeed: Int = 0,
        bars: Int = 0,
    ): ByteArray {
        val random = Random(seed)
        val blocks = IntArray(16 * 8) { random.nextInt(30, 230) }
        val grain = Random(noiseSeed)
        val out = ByteArray(width * height * 4)
        for (y in bars until height - bars) {
            for (x in 0 until width) {
                val value = blocks[(y / 32) * 16 + ((x + shift) / 48) % 16]
                val n = if (noise > 0) grain.nextInt(-noise, noise + 1) else 0
                for (c in 0 until 3) {
                    out[(y * width + x) * 4 + c] = (value * hue[c] / 100 * gain + lift + n).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    /** [from] stretched to [toWidth] x [toHeight], bilinear as the capture. */
    private fun stretched(from: ByteArray, toWidth: Int, toHeight: Int): ByteArray = ByteArray(toWidth * toHeight * 4) { i ->
        val sx = ((i / 4 % toWidth + 0.5f) * width / toWidth - 0.5f).coerceIn(0f, width - 1f)
        val sy = ((i / 4 / toWidth + 0.5f) * height / toHeight - 0.5f).coerceIn(0f, height - 1f)
        val x = sx.toInt()
        val y = sy.toInt()
        fun at(px: Int, py: Int) = (from[(minOf(py, height - 1) * width + minOf(px, width - 1)) * 4 + i % 4].toInt() and 0xFF).toFloat()
        val top = at(x, y) + (at(x + 1, y) - at(x, y)) * (sx - x)
        val bottom = at(x, y + 1) + (at(x + 1, y + 1) - at(x, y + 1)) * (sx - x)
        (top + (bottom - top) * (sy - y) + 0.5f).toInt().toByte()
    }

    private fun detector() = SceneCutDetector(width, height)

    /** The answers for a sequence of pictures. */
    private fun cuts(vararg pictures: ByteArray): List<Boolean> = detector().let { d -> pictures.map { d.isCut(it) } }

    @Test
    fun aNewShotIsACutOnceAndTheFirstPictureNever() {
        val a = picture(1)
        val b = picture(2, COOL)
        assertEquals(listOf(false, false, true, false, true), cuts(a, a, b, b, a))
    }

    /** BL52: the widescreen model's captures are larger; the answers stay the same. */
    @Test
    fun largerPicturesGiveTheSameAnswers() {
        val shots = listOf(picture(1), picture(1, shift = 20), picture(2, COOL), picture(2, COOL, gain = 0.5f), picture(1, noise = 12))
        val large = SceneCutDetector(512, 288)
        val answers = shots.map { large.isCut(stretched(it, 512, 288)) }
        assertEquals(cuts(*shots.toTypedArray()), answers)
        assertEquals(listOf(false, false, true, false, true), answers)
    }

    @Test
    fun identicalFramesAreNotACut() {
        val a = picture(3)
        assertEquals(List(4) { false }, cuts(a, a, a, a))
    }

    @Test
    fun aPanIsNotACut() {
        // Slow, then fast (more than half a block between two maps).
        val pictures = listOf(0, 6, 12, 40, 70, 100, 130).map { picture(4, shift = it) }.toTypedArray()
        assertFalse(cuts(*pictures).any { it })
    }

    @Test
    fun aFlashAndAFadeAreNotCuts() {
        val a = picture(5)
        assertFalse(cuts(a, a, picture(5, gain = 1.3f, lift = 120), a, a).any { it })
        val fade = listOf(1f, 0.7f, 0.45f, 0.25f, 0.1f, 0f, 0.1f, 0.4f, 1f).map { picture(5, gain = it) }.toTypedArray()
        assertFalse(cuts(*fade).any { it })
    }

    @Test
    fun darkNoiseIsNotACutButACutInTheDarkIs() {
        val noisy = Array(5) { picture(6, gain = 0.1f, noise = 4, noiseSeed = it) }
        assertFalse(cuts(*noisy).any { it })
        val black = Array(5) { picture(6, gain = 0f, noise = 3, noiseSeed = it) }
        assertFalse(cuts(*black).any { it })
        val dark = cuts(
            picture(7, gain = 0.2f, noise = 2, noiseSeed = 1),
            picture(7, gain = 0.2f, noise = 2, noiseSeed = 2),
            picture(8, COOL, gain = 0.2f, noise = 2, noiseSeed = 3),
        )
        assertEquals(listOf(false, false, true), dark)
    }

    @Test
    fun letterboxBarsDoNotHideOrMakeACut() {
        val a = picture(9, bars = 28)
        val panned = picture(9, shift = 8, bars = 28)
        val b = picture(10, COOL, bars = 28)
        assertEquals(listOf(false, false, true), cuts(a, panned, b))
    }

    @Test
    fun resetForgetsThePreviousPicture() {
        val d = detector()
        d.isCut(picture(1))
        d.reset()
        assertFalse(d.isCut(picture(2, COOL)))
    }

    @Test
    fun aCutRestartsTheSmoothingAndTheHeldMapIsFlatter() {
        val w = 8
        val h = 4
        val smoothing = DepthPostProcess(alpha = 0.5f, cutThreshold = 1f, blurRadius = 0, growX = 0, growY = 0)
        val ramp = FloatArray(w * h) { (it % w).toFloat() }
        val first = smoothing.process(ramp, w, h)
        val inverted = FloatArray(w * h) { (w - 1 - it % w).toFloat() }
        val second = smoothing.process(inverted, w, h, cut = true)
        assertEquals(1f, second.nearness(0, 0))
        val held = second.weakened(0.25f)
        assertTrue(held.nearness(0, 0) in 0.62f..0.63f && held.nearness(w - 1, 0) in 0.37f..0.38f)
        assertContentEquals(first.bytes, first.weakened(1f).bytes)
        assertTrue(first.weakened(0f).bytes.all { it == 128.toByte() })
    }

    private companion object {
        val WARM = intArrayOf(100, 75, 45)
        val COOL = intArrayOf(45, 70, 100)
    }
}
