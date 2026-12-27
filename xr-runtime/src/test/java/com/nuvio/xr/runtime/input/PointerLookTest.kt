package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PointerLookTest {

    private val look = PointerLook()
    private var timeNs = 1_000_000_000L
    private val hand = Vec3(0.2f, -0.3f, -0.25f)
    private val head = Pose.IDENTITY
    private val right = Vec3(1f, 0f, 0f)
    private val hit = Pose(Vec3(0.5f, 0.2f, -5f))

    private fun frame(
        cursor: Pose? = hit, dim: Boolean = false, beam: Boolean = true, pressed: Boolean = false, clickable: Boolean = false,
        controls: Boolean = false, shift: Float = 0f, eyes: Float = 0.064f, head: Pose = this.head, end: Vec3 = hit.position,
        panelShift: Float = 0f,
    ) {
        timeNs += 13_888_889
        look.updateBeam(timeNs, if (beam) hand else null, if (beam) end else null, dim, head.position)
        look.updateCursor(cursor, pressed, clickable, controls, shift, right, head, eyes, panelShift)
    }

    private fun repeat(times: Int = 40, block: () -> Unit) = repeat(times) { _ -> block() }
    private fun cursorAt() = Vec3(look.cursor.pose[0], look.cursor.pose[1], look.cursor.pose[2])

    @Test
    fun `over the controls the cursor stands where a nearer panel is seen`() {
        repeat { frame(clickable = true, controls = true, shift = 0.03f, panelShift = 0.02f) }
        assertEquals(5f * 0.064f / (0.064f + 0.04f), -cursorAt().z, 0.05f)
        repeat { frame(clickable = true, controls = true, shift = 0.03f) }
        assertEquals(5f, -cursorAt().z, 0.01f)
    }

    @Test
    fun `beam starts off the hand and ends long before a far target`() {
        repeat { frame() }
        assertEquals(1f, look.beam.alpha)
        assertEquals(PointerLook.BEAM_MAX_M - PointerLook.BEAM_START_M, look.beam.height, 1e-3f)
        val direction = (hit.position - hand).normalized()
        val middle = hand + direction * ((PointerLook.BEAM_START_M + PointerLook.BEAM_MAX_M) / 2f)
        assertEquals(0f, (Vec3(look.beam.pose[0], look.beam.pose[1], look.beam.pose[2]) - middle).length(), 1e-3f)
    }

    @Test
    fun `beam to a near panel stops at a share of the way, the stub is fainter`() {
        val near = hand + Vec3(0f, 0f, -1f)
        repeat { frame(end = near, cursor = Pose(near)) }
        assertEquals(PointerLook.BEAM_SHARE - PointerLook.BEAM_START_M, look.beam.height, 1e-3f)
        repeat { frame(cursor = null, dim = true, end = hand + Vec3(0f, 0.3f, 0f)) }
        assertEquals(0.3f - PointerLook.BEAM_START_M, look.beam.height, 1e-3f)
        assertEquals(PointerLook.BEAM_DIM, look.beam.alpha, 0.07f)
    }

    @Test
    fun `cursor has the same angular size at every distance`() {
        for (z in listOf(-1.2f, -2.4f, -7f, -11f)) {
            repeat { frame(cursor = Pose(Vec3(0f, 0f, z))) }
            assertEquals(PointerLook.CURSOR_DEG, Math.toDegrees(2.0 * atan(look.cursor.width / 2 / -z)).toFloat(), 0.01f)
        }
    }

    @Test
    fun `fades in and out where it was, then hides`() {
        frame(cursor = null, beam = false)
        assertFalse(look.cursor.visible)
        frame()
        val first = look.cursor.alpha
        assertTrue(first in 0.01f..0.5f, "$first")
        repeat { frame() }
        assertEquals(1f, look.cursor.alpha)
        val last = cursorAt()
        frame(cursor = null, beam = false)
        frame(cursor = null, beam = false)
        assertTrue(look.cursor.alpha in 0.1f..0.99f)
        assertTrue(look.beam.visible)
        assertEquals(last, cursorAt())
        repeat { frame(cursor = null, beam = false) }
        assertFalse(look.cursor.visible)
        assertFalse(look.beam.visible)
    }

    @Test
    fun `clickable and pressed ease in and are redrawn a few times only`() {
        repeat { frame() }
        val looks = HashSet<Triple<Float, Float, Float>>()
        fun note() = looks.add(Triple(look.cursor.alpha, look.cursor.active, look.cursor.pressed))
        note()
        repeat(60) { frame(clickable = true); note() }
        assertEquals(1f, look.cursor.active)
        repeat(60) { frame(clickable = true, pressed = true); note() }
        assertEquals(1f, look.cursor.pressed)
        assertTrue(looks.size in 6..24, "${looks.size} pictures for two changes")
    }

    private fun color() = listOf(look.cursor.red, look.cursor.green, look.cursor.blue)
    private val white = listOf(PointerLook.RED, PointerLook.GREEN, PointerLook.BLUE)

    private fun pressedColor(argb: Int): List<Float> {
        look.setPressedColor(argb)
        repeat { frame(pressed = true) }
        return color()
    }

    private fun luminance(rgb: List<Float>): Double {
        val linear = rgb.map { if (it <= 0.04045f) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
        return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]
    }

    private fun assertColor(argb: Int, actual: List<Float>) =
        listOf(16, 8, 0).forEachIndexed { i, shift -> assertEquals((argb shr shift and 0xFF) / 255f, actual[i], 1e-3f) }

    @Test
    fun `the cursor takes the accent colour while pressed only`() {
        val accent = 0xFF1E88E5.toInt()
        look.setPressedColor(accent)
        repeat { frame() }
        assertEquals(white, color())
        assertColor(accent, pressedColor(accent))
        assertEquals(white, listOf(look.beam.red, look.beam.green, look.beam.blue))
        repeat { frame() }
        assertEquals(white, color())
    }

    @Test
    fun `a new accent applies at once, white stays white, black is lightened`() {
        assertColor(0xFFE53935.toInt(), pressedColor(0xFFE53935.toInt()))
        assertColor(0xFFFFFFFF.toInt(), pressedColor(0xFFFFFFFF.toInt()))
        for (dark in listOf(0xFF000000, 0xFF101040, 0xFF400000)) {
            assertEquals(PointerLook.MIN_PRESSED_LUMINANCE.toDouble(), luminance(pressedColor(dark.toInt())), 2e-3)
        }
        val navy = pressedColor(0xFF101040.toInt())
        assertTrue(navy[2] > navy[0] && navy[2] > navy[1], "the hue stays: $navy")
    }

    @Test
    fun `over the film the cursor stands where both eyes see the moved pictures`() {
        val shift = 0.042f
        for (eyes in listOf(0.058f, 0.064f, 0.070f)) for (yaw in listOf(0f, 0.4f, -0.5f)) for (x in listOf(-3.5f, 0f, 2f)) {
            val point = Pose(Vec3(x, 0.3f, -9f))
            val turned = Pose(Vec3(0.1f, 0f, 0f), Quat.fromAxisAngle(Vec3(0f, 1f, 0f), yaw))
            repeat { frame(cursor = point, shift = shift, eyes = eyes, head = turned) }
            val half = turned.orientation.rotate(Vec3(eyes / 2f, 0f, 0f))
            val seen = cursorAt()
            for (side in listOf(-1f, 1f)) {
                val eye = turned.position + half * side
                val film = point.position - right * (shift * side)
                fun bearing(p: Vec3) = (p - eye).let { atan2(it.x, -it.z) }
                val off = Math.toDegrees((bearing(seen) - bearing(film)).toDouble())
                assertTrue(abs(off) < 0.03, "eyes $eyes yaw $yaw x $x: $off degrees")  // about half an eye pixel
            }
        }
    }

    @Test
    fun `over the controls it lies on the panel`() {
        repeat { frame(shift = 0.042f) }
        assertTrue(cursorAt().length() < hit.position.length() * 0.6f)
        repeat { frame(shift = 0.042f, controls = true, clickable = true) }
        assertEquals(0f, (cursorAt() - hit.position).length(), 1e-3f)
        // Between two buttons it stays there, then it goes back to the film.
        repeat(20) { frame(shift = 0.042f, controls = true) }
        assertEquals(0f, (cursorAt() - hit.position).length(), 1e-3f)
        repeat(80) { frame(shift = 0.042f, controls = true) }
        assertTrue(cursorAt().length() < hit.position.length() * 0.6f)
    }

    @Test
    fun `makes no objects per frame`() {
        // The JVM's counter is not in the Android class path the tests compile against.
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val counter = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.java)
        fun allocated() = counter.invoke(bean, Thread.currentThread().id) as Long
        fun run(frames: Int) {
            for (i in 0 until frames) {
                timeNs += 13_888_889
                look.updateBeam(timeNs, hand, hit.position, false, head.position)
                look.updateCursor(hit, i % 200 < 20, i % 90 < 45, true, 0.03f, right, head, 0.064f)
            }
        }
        run(20_000)
        val before = allocated()
        run(10_000)
        val perFrame = (allocated() - before) / 10_000.0
        assertTrue(perFrame < 1.0, "$perFrame bytes per frame")
    }
}
