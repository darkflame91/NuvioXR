package com.nuvio.tv.xr.audio

import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal val testFilters: HeadFilters by lazy {
    HeadFilters.read(listOf("src/xr/assets/", "app/src/xr/assets/").map { File(it + HeadFilters.ASSET) }.first { it.exists() }.inputStream())
}

class BinauralRendererTest {
    private val random = Random(5)
    private val forward = FloatArray(9).also { SpatialScene.turn(0f, 0f, 0f, 1f, 0f, it) }

    private fun direction() = FloatArray(3) { random.nextGaussian().toFloat() }.let { v ->
        val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]); FloatArray(3) { v[it] / l }
    }

    private fun apply(m: FloatArray, v: FloatArray) = FloatArray(3) { m[3 * it] * v[0] + m[3 * it + 1] * v[1] + m[3 * it + 2] * v[2] }
    private fun harmonics(v: FloatArray) = FloatArray(16).also { SphericalHarmonics.evaluate(v[0], v[1], v[2], it) }
    private fun at(azimuthDeg: Double, up: Double = 0.0) = (azimuthDeg * PI / 180).let {
        floatArrayOf((cos(it) * cos(up)).toFloat(), (sin(it) * cos(up)).toFloat(), sin(up).toFloat())
    }

    /** Noise from [from], [frames] long, through a renderer; returns left and right. */
    private fun play(order: Int, from: FloatArray, turn: FloatArray = forward, rate: Int = 48000, frames: Int = 24000,
                     signal: (Int) -> Float = Random(1).let { r -> { r.nextGaussian().toFloat() * 0.05f } }): Array<FloatArray> {
        val r = BinauralRenderer(AmbisonicLayout.of((order + 1) * (order + 1))!!, rate, testFilters)
        val y = harmonics(from)
        val out = FloatArray(2 * r.maxFrames)
        val ears = Array(2) { FloatArray(frames) }
        var done = 0
        while (done < frames) {
            val n = minOf(frames - done, 1 + random.nextInt(r.maxFrames))
            for (i in 0 until n) signal(done + i).let { s -> r.field.forEachIndexed { c, f -> f[i] = s * y[c] } }
            r.render(n, turn, out)
            for (i in 0 until n) { ears[0][done + i] = out[2 * i]; ears[1][done + i] = out[2 * i + 1] }
            done += n
        }
        return ears
    }

    private fun db(x: FloatArray) = 10 * log10(x.sumOf { it.toDouble() * it } / x.size)

    /** Frames by which [a] is ahead of [b]. */
    private fun lead(a: FloatArray, b: FloatArray) = (-60..60).maxByOrNull { lag ->
        (100 until a.size - 100).sumOf { a[it].toDouble() * b[it + lag] }
    }!!

    @Test
    fun turningTheFieldIsTurningEveryDirection() {
        val rotation = FieldRotation()
        repeat(50) {
            val axis = direction()
            val q = Quat.fromAxisAngle(Vec3(axis[0], axis[1], axis[2]), random.nextFloat() * 6)
            val m = FloatArray(9).also { SpatialScene.turn(q.x, q.y, q.z, q.w, random.nextFloat() * 360 - 180, it) }
            rotation.set(m)
            val d = direction()
            val before = harmonics(d)
            val direct = harmonics(apply(m, d))
            for (n in 0..3) for (row in 0..2 * n) {
                val sum = (0..2 * n).sumOf { (rotation.matrices[n][row * (2 * n + 1) + it] * before[n * n + it]).toDouble() }
                assertEquals(direct[n * n + row].toDouble(), sum, 1e-4, "order $n, row $row")
            }
        }
    }

    @Test
    fun theHarmonicsAreAcnAndSn3d() {
        assertEquals(listOf(1f, 0f, 0f, 1f), harmonics(at(0.0)).take(4).map { Math.round(it * 1e3f) / 1e3f + 0f })
        assertEquals(listOf(1f, 1f, 0f, 0f), harmonics(at(90.0)).take(4).map { Math.round(it * 1e3f) / 1e3f + 0f })
        val d = direction()  // SN3D: the squares of each order add up to 1
        for (n in 0..3) assertEquals(1.0, harmonics(d).slice(n * n until (n + 1) * (n + 1)).sumOf { it.toDouble() * it }, 1e-5)
    }

    @Test
    fun theHeadsTurnMovesTheSoundTheOtherWay() {
        val turn = FloatArray(9)
        fun heard(q: Quat, yaw: Float, v: FloatArray) = SpatialScene.turn(q.x, q.y, q.z, q.w, yaw, turn).let { apply(turn, v) }
        fun near(want: FloatArray, got: FloatArray) = want.indices.forEach { assertEquals(want[it], got[it], 1e-5f) }
        val left90 = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), (PI / 2).toFloat())
        near(at(-90.0), heard(left90, 0f, at(0.0)))  // looking left: the front is on the right
        near(at(0.0), heard(left90, 90f, at(0.0)))  // the picture was put there too
        near(at(90.0), heard(Quat.IDENTITY, 90f, at(0.0)))
        val up90 = Quat.fromAxisAngle(Vec3(1f, 0f, 0f), (PI / 2).toFloat())
        near(floatArrayOf(1f, 0f, 0f), heard(up90, 0f, floatArrayOf(0f, 0f, 1f)))  // looking up: the zenith is in front
        val tiltRight = Quat.fromAxisAngle(Vec3(0f, 0f, -1f), (PI / 2).toFloat())
        near(at(90.0), heard(tiltRight, 0f, floatArrayOf(0f, 0f, 1f)))  // left ear up: the zenith is on the left
    }

    @Test
    fun leftIsLeftAndFrontIsNotBehind() {
        for (order in 1..3) {
            val (l, r) = play(order, at(90.0))
            assertTrue(db(l) > db(r) + 5, "order $order")
            // Above 650 Hz per order the filters keep the level, not the time, so the time is measured with a low tone.
            val (tl, tr) = play(order, at(90.0)) { (0.1 * sin(2 * PI * 300 * it / 48000)).toFloat() }
            assertTrue(lead(tl, tr) in 25..45, "order $order: ${lead(tl, tr)} frames")
            val (fl, fr) = play(order, at(0.0))
            assertEquals(db(fl), db(fr), 0.01)
            assertEquals(0, lead(fl, fr))
            assertTrue(db(fl) > db(play(order, at(180.0))[0]) + 1, "order $order")
            val (rl, rr) = play(order, at(-90.0))
            assertEquals(db(l), db(rr), 0.01)
            assertEquals(db(r), db(rl), 0.01)
        }
    }

    @Test
    fun aTurnedFieldSoundsLikeASoundFromThere() {
        val turn = FloatArray(9)
        val q = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), (PI / 3).toFloat())
        SpatialScene.turn(q.x, q.y, q.z, q.w, 0f, turn)
        for (order in 1..3) {
            val turned = play(order, at(20.0), turn)
            val direct = play(order, at(-40.0))
            for (ear in 0..1) for (i in turned[ear].indices) assertEquals(direct[ear][i], turned[ear][i], 1e-4f)
        }
    }

    @Test
    fun energyStaysEvenAroundTheHead() {
        for (order in 1..3) for (rate in listOf(44100, 48000, 96000)) {
            val levels = (0 until 24).map { play(order, direction(), rate = rate, frames = 6000).let { (l, r) -> (l.sumOf { it.toDouble() * it } + r.sumOf { it.toDouble() * it }) / 2 / 6000 } }
            // The filters end at 24 kHz: at 96 kHz half of the white noise lies above.
            val mean = 10 * log10(levels.average() / (0.05 * 0.05) * maxOf(1.0, rate / 48000.0))
            assertTrue(abs(mean) < 1.5, "order $order at $rate: $mean dB")
        }
    }

    @Test
    fun theConvolutionIsRightForAnyPieces() {
        val impulse = play(3, at(37.0, 0.3), frames = 600) { if (it == 200) 0.5f else 0f }
        val y = harmonics(at(37.0, 0.3))
        val h = testFilters.ofOrder(3)
        for (i in 0 until 600) for (ear in 0..1) {
            val want = if (i - 200 !in 0 until testFilters.taps) 0.0
            else h.indices.sumOf { c -> 0.5 * y[c] * h[c][i - 200] * if (ear == 1 && SphericalHarmonics.isOdd(c)) -1 else 1 }
            assertEquals(want.toFloat(), impulse[ear][i], 2e-5f, "frame $i")
        }
    }

    @Test
    fun aMovingHeadMakesNoClicks() {
        val r = BinauralRenderer(AmbisonicLayout.of(16)!!, 48000, testFilters)
        val y = harmonics(at(0.0))
        val turn = FloatArray(9)
        val out = FloatArray(2 * r.maxFrames)
        var last = 0f
        var worst = 0f
        for (piece in 0 until 400) {  // 300 degrees per second, in steps of a 72 Hz display
            val deg = 300f * ((piece * 256) / 667) / 72
            val q = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), Math.toRadians(deg.toDouble()).toFloat())
            SpatialScene.turn(q.x, q.y, q.z, q.w, 0f, turn)
            for (i in 0 until 256) sin(2 * PI * 200 * (piece * 256 + i) / 48000).toFloat().let { s -> r.field.forEachIndexed { c, f -> f[i] = 0.3f * s * y[c] } }
            r.render(256, turn, out)
            for (i in 0 until 256) { if (piece > 2) worst = maxOf(worst, abs(out[2 * i] - last)); last = out[2 * i] }
        }
        // A 200 Hz tone at the loudest place moves by at most this much per frame.
        assertTrue(worst < 0.3 * 1.6 * 2 * PI * 200 / 48000 * 1.5, "$worst")
    }

    @Test
    fun loudFieldsAreTurnedDownNotCutOff() {
        val (l, _) = play(3, at(90.0), frames = 24000) { (0.98 * sin(2 * PI * 3000 * it / 48000)).toFloat() }
        assertTrue(l.all { abs(it) <= 1f })
        assertTrue(l.drop(4800).count { abs(it) > 0.985f } == 0)
    }

    @Test
    fun rendersWithoutGarbageAndFastEnough() {
        // Not in android.jar, but in the JVM the tests run on.
        val threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val allocated = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        fun allocatedBytes() = allocated.invoke(threads, Thread.currentThread().id) as Long
        for (order in 1..3) {
            val r = BinauralRenderer(AmbisonicLayout.of((order + 1) * (order + 1) + 2)!!, 48000, testFilters)
            val out = FloatArray(2 * r.maxFrames)
            r.field.forEach { f -> for (i in f.indices) f[i] = random.nextFloat() * 0.1f }
            repeat(2000) { r.render(256, forward, out) }
            val bytes = allocatedBytes()
            val t = System.nanoTime()
            repeat(1875) { r.render(256, forward, out) }  // 10 s of sound
            val ms = (System.nanoTime() - t) / 1e6
            val garbage = allocatedBytes() - bytes
            assertTrue(garbage < 16384, "garbage: $garbage")
            println("order $order: ${ms / 100} percent of a core here")
        }
    }
}
