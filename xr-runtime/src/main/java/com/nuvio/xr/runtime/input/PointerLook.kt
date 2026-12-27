package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * P2.12: how the pointer looks (ARCHITECTURE-input.md §5.9.3). What it hits and which hand holds it is decided elsewhere.
 * - [beam]: starts [BEAM_START_M] off the hand and fades out on the way, long before the target, so no line crosses the film.
 * - [cursor]: a dot with a ring, always [CURSOR_DEG] wide for the viewer, lying on what it points at. The ring opens over
 *   something clickable and closes while pressed, and turns to the app's accent colour ([setPressedColor]).
 * - Both fade in and out where they were last, and every other change is eased. The eased values go in [STEPS] steps: the
 *   renderer draws a picture again only when one of them changes, and nothing at rest.
 *
 * Pure (JVM-tested), one instance, render thread; makes no objects per frame.
 */
class PointerLook {
    /** One layer: [pose] = px, py, pz, qx, qy, qz, qw. */
    class Sprite {
        val pose = FloatArray(7)
        var width = 0f
            internal set
        var height = 0f
            internal set
        /** 0..1; 0 = hidden. */
        var alpha = 0f
            internal set
        /** 0..1: over something clickable. */
        var active = 0f
            internal set
        /** 0..1 */
        var pressed = 0f
            internal set
        /** sRGB: what the layer is drawn in. */
        var red = RED
            internal set
        var green = GREEN
            internal set
        var blue = BLUE
            internal set
        val visible: Boolean get() = alpha > 0f
    }

    val beam = Sprite().apply { width = BEAM_WIDTH_M }
    val cursor = Sprite()

    private var lastNs = Long.MIN_VALUE
    private var step = 0f
    private var beamShown = 0f
    private var beamStrength = 0f
    private var beamEnd = 0f
    private var cursorShown = 0f
    private var active = 0f
    private var pressed = 0f
    private var shiftM = 0f
    private var lastClickableNs = Long.MIN_VALUE
    private var accent = 0
    private var accentSet = false
    private var accentRed = RED
    private var accentGreen = GREEN
    private var accentBlue = BLUE

    /**
     * The cursor's colour while pressed, ARGB (alpha ignored); until the first call it stays white. A dark colour is
     * lightened to [MIN_PRESSED_LUMINANCE], so it shows against its own dark surround and on a dark picture.
     */
    fun setPressedColor(argb: Int) {
        if (accentSet && argb == accent) return
        accentSet = true
        accent = argb
        var r = linear((argb shr 16 and 0xFF) / 255f)
        var g = linear((argb shr 8 and 0xFF) / 255f)
        var b = linear((argb and 0xFF) / 255f)
        var luminance = 0.2126f * r + 0.7152f * g + 0.0722f * b
        if (luminance < MIN_PRESSED_LUMINANCE) {
            // In linear light: brighter in its own hue as far as that goes, then towards white up to exactly the floor.
            if (luminance > 0f) {
                val gain = min(MIN_PRESSED_LUMINANCE / luminance, 1f / maxOf(r, g, b))
                r *= gain
                g *= gain
                b *= gain
                luminance *= gain
            }
            val share = (MIN_PRESSED_LUMINANCE - luminance) / (1f - luminance)
            r += (1f - r) * share
            g += (1f - g) * share
            b += (1f - b) * share
        }
        accentRed = encoded(r)
        accentGreen = encoded(g)
        accentBlue = encoded(b)
    }

    /** Beam from the hand at [origin] to [end], or no beam (null). [dim]: it points at nothing. Call before [updateCursor]. */
    fun updateBeam(timeNs: Long, origin: Vec3?, end: Vec3?, dim: Boolean, head: Vec3?) {
        val dt = if (lastNs == Long.MIN_VALUE) 0f else ((timeNs - lastNs) * 1e-9f).coerceIn(0f, MAX_STEP_S)
        lastNs = timeNs
        step = dt
        val show = origin != null && end != null
        if (origin != null && end != null) {
            val dx = end.x - origin.x
            val dy = end.y - origin.y
            val dz = end.z - origin.z
            val distance = sqrt(dx * dx + dy * dy + dz * dz)
            val length = if (dim) distance else min(distance * BEAM_SHARE, BEAM_MAX_M)
            val strength = if (dim) BEAM_DIM else 1f
            if (beamShown == 0f) {
                beamEnd = length
                beamStrength = strength
            } else {
                beamEnd += (length - beamEnd) * (1f - exp(-dt / LENGTH_S))
                beamStrength = towards(beamStrength, strength, dt / CHANGE_S)
            }
            val to = min(beamEnd, distance)
            if (to > BEAM_START_M && LaserGeometry.beam(origin, end, BEAM_START_M, to, head, beam.pose)) {
                beam.height = to - BEAM_START_M
            } else {
                beam.height = 0f
            }
        }
        beamShown = towards(beamShown, if (show) 1f else 0f, dt / if (show) FADE_IN_S else FADE_OUT_S)
        beam.alpha = if (beam.height > 0f) stepped(beamShown) * stepped(beamStrength) else 0f
    }

    /**
     * Cursor at [pose] on the panel, or no cursor (null). [clickable]: something under it takes a click. [controlsShown]: the
     * panel is visible. [filmShiftM]: how far each eye's picture of the film is moved inwards ([com.nuvio.xr.runtime.XrQuad.eyeShiftM],
     * D107) along [right], the screen's right side: over the film the cursor then stands where the film is seen, nearer
     * than the panel, and over the controls on the panel, itself moved by [panelShiftM] (D123). [eyeDistanceM]: 0 = unknown.
     */
    fun updateCursor(
        pose: Pose?,
        isPressed: Boolean,
        clickable: Boolean,
        controlsShown: Boolean,
        filmShiftM: Float,
        right: Vec3?,
        head: Pose?,
        eyeDistanceM: Float,
        panelShiftM: Float = 0f,
    ) {
        val dt = step
        if (clickable) lastClickableNs = lastNs
        val onControls = controlsShown && lastClickableNs != Long.MIN_VALUE && lastNs - lastClickableNs < CONTROLS_HOLD_NS
        val wantedShift = if (right == null) 0f else if (onControls) panelShiftM else filmShiftM
        val wantedActive = if (clickable && pose != null) 1f else 0f
        val wantedPressed = if (isPressed && pose != null) 1f else 0f
        if (cursorShown == 0f) {
            active = wantedActive
            pressed = wantedPressed
            shiftM = wantedShift
        } else {
            active = towards(active, wantedActive, dt / CHANGE_S)
            pressed = towards(pressed, wantedPressed, dt / if (wantedPressed > 0f) PRESS_S else CHANGE_S)
            shiftM += (wantedShift - shiftM) * (1f - exp(-dt / LENGTH_S))
            if (abs(shiftM - wantedShift) < 1e-4f) shiftM = wantedShift
        }
        if (pose != null) {
            val p = pose.position
            val eye = head?.position ?: Vec3.ZERO
            val dx = p.x - eye.x
            val dy = p.y - eye.y
            val dz = p.z - eye.z
            val share = nearer(dx, dy, dz, right, head, eyeDistanceM)
            cursor.pose[0] = eye.x + dx * share
            cursor.pose[1] = eye.y + dy * share
            cursor.pose[2] = eye.z + dz * share
            cursor.pose[3] = pose.orientation.x
            cursor.pose[4] = pose.orientation.y
            cursor.pose[5] = pose.orientation.z
            cursor.pose[6] = pose.orientation.w
            cursor.width = sqrt(dx * dx + dy * dy + dz * dz) * share * CURSOR_WIDTH_PER_M
            cursor.height = cursor.width
        }
        cursorShown = towards(cursorShown, if (pose != null) 1f else 0f, dt / if (pose != null) FADE_IN_S else FADE_OUT_S)
        cursor.alpha = if (cursor.width > 0f) stepped(cursorShown) else 0f
        cursor.active = stepped(active)
        cursor.pressed = stepped(pressed)
        cursor.red = RED + (accentRed - RED) * cursor.pressed
        cursor.green = GREEN + (accentGreen - GREEN) * cursor.pressed
        cursor.blue = BLUE + (accentBlue - BLUE) * cursor.pressed
    }

    /**
     * Where the eyes see a point of the film whose pictures are moved inwards by [shiftM] each, as a share of the way
     * (dx, dy, dz) from between the eyes to the unmoved point: e / (e + 2 s) when the viewer faces the screen. In general the
     * parts of both that lie across the line of sight count, so it is the same for both eyes wherever the head turns.
     */
    private fun nearer(dx: Float, dy: Float, dz: Float, right: Vec3?, head: Pose?, eyeDistanceM: Float): Float {
        if (shiftM <= 0f || right == null) return 1f
        val d2 = dx * dx + dy * dy + dz * dz
        if (d2 < 1e-6f) return 1f
        // The head's right side.
        val q = head?.orientation
        val hx = if (q != null) 1f - 2f * (q.y * q.y + q.z * q.z) else right.x
        val hy = if (q != null) 2f * (q.x * q.y + q.z * q.w) else right.y
        val hz = if (q != null) 2f * (q.x * q.z - q.y * q.w) else right.z
        val rightAlong = right.x * dx + right.y * dy + right.z * dz
        val headAlong = hx * dx + hy * dy + hz * dz
        val headAcross = 1f - headAlong * headAlong / d2
        if (headAcross < 0.1f) return 1f
        val both = right.x * hx + right.y * hy + right.z * hz - rightAlong * headAlong / d2
        val eyes = if (eyeDistanceM in 0.04f..0.09f) eyeDistanceM else EYE_DISTANCE_M
        return 1f / (1f + (2f * shiftM / eyes * both / headAcross).coerceIn(0f, 9f))
    }

    companion object {
        const val STEPS = 16
        /** The pointer's own colour (sRGB). */
        const val RED = 0.96f
        const val GREEN = 0.97f
        const val BLUE = 1f
        /** Relative luminance (linear) the pressed colour has at least. */
        const val MIN_PRESSED_LUMINANCE = 0.18f
        const val BEAM_START_M = 0.03f
        /** The beam ends at this share of the way to the target, and at [BEAM_MAX_M] at the latest. */
        const val BEAM_SHARE = 0.7f
        const val BEAM_MAX_M = 1.1f
        const val BEAM_WIDTH_M = 0.010f
        const val BEAM_DIM = 0.5f
        /** The cursor's quad; the ring takes about half of it. */
        const val CURSOR_DEG = 1.3f
        const val EYE_DISTANCE_M = 0.063f
        private const val CURSOR_WIDTH_PER_M = CURSOR_DEG * 0.0174533f
        private const val FADE_IN_S = 0.12f
        private const val FADE_OUT_S = 0.18f
        private const val CHANGE_S = 0.14f
        private const val PRESS_S = 0.08f
        private const val LENGTH_S = 0.06f
        private const val MAX_STEP_S = 0.05f
        /** Between two buttons the cursor stays on the controls. */
        private const val CONTROLS_HOLD_NS = 600_000_000L

        private fun towards(value: Float, target: Float, by: Float): Float =
            if (value < target) min(value + by, target) else (value - by).coerceAtLeast(target)

        private fun linear(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

        private fun encoded(c: Float): Float = if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f

        /** Eased and rounded to [STEPS] steps; 0 and 1 exactly at the ends. */
        internal fun stepped(value: Float): Float {
            val v = value.coerceIn(0f, 1f)
            return (v * v * (3f - 2f * v) * STEPS).roundToInt() / STEPS.toFloat()
        }
    }
}
