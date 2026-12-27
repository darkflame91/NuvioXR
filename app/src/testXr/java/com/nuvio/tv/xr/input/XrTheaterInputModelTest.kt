package com.nuvio.tv.xr.input

import android.view.KeyEvent
import com.nuvio.xr.runtime.input.ActiveHand.Hand
import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.HandInput
import com.nuvio.xr.runtime.input.PanelPointer.Action
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.PI
import kotlin.math.atan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrTheaterInputModelTest {
    private val surface = RigSurface(Pose(Vec3(0f, 0f, -2f)), 2f, 1.125f, 0f)
    private val scene = XrTheaterInputModel.Scene(surface, 960, 540, panelSubmitted = true)
    private val hiddenScene = scene.copy(panelSubmitted = false)
    private val ms = 1_000_000L

    /** Aims at the panel centre from the origin. */
    private val atPanel = Pose(Vec3(0f, 0f, 0f))
    /** Aims sideways (parallel to the panel): a miss. */
    private val away = Pose(Vec3(0f, 0f, 0f), Quat.fromAxisAngle(Vec3(0f, 1f, 0f), (PI / 2).toFloat()))

    private fun hand(
        aim: Pose = atPanel,
        trigger: Float = 0f,
        primary: Boolean = false,
        secondary: Boolean = false,
        stickX: Float = 0f,
        tracked: Boolean = true,
    ) = HandInput(active = true, poseValid = tracked, aim = aim, trigger = trigger, primary = primary,
        secondary = secondary, stickX = stickX)

    private val idle = HandInput.NONE

    private fun frame(left: HandInput = idle, right: HandInput = idle) = ControllerFrame(left, right)

    private fun XrTheaterInputModel.Output.actions() = events.map { it.action }

    @Test
    fun `trigger tap on the panel is DOWN and UP at the latched point`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        assertEquals(listOf(Action.HOVER_MOVE), m.step(frame(right = hand()), true, scene, 0).actions())
        assertEquals(Hand.RIGHT, m.hand)
        m.step(frame(right = hand(trigger = 0.3f)), true, scene, 11 * ms)
        val down = m.step(frame(right = hand(trigger = 1f)), true, scene, 22 * ms)
        assertEquals(listOf(Action.DOWN), down.actions())
        assertEquals(480f, down.events.single().x, 1f)
        assertEquals(270f, down.events.single().y, 1f)
        assertTrue(assertNotNull(down.cursor).pressed)
        assertEquals(listOf(Action.UP), m.step(frame(right = hand(trigger = 0f)), true, scene, 33 * ms).actions())
    }

    @Test
    fun `a press on the other hand switches the pointer without clicking`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(left = hand(), right = hand()), true, scene, 0)
        assertEquals(Hand.RIGHT, m.hand)
        val switch = m.step(frame(left = hand(trigger = 1f), right = hand()), true, scene, 11 * ms)
        assertEquals(Hand.LEFT, m.hand)
        assertEquals(Action.HOVER_EXIT, switch.actions().first(), "the old hand's hover ends")
        assertTrue(Action.DOWN !in switch.actions(), "the switching press does not click")
        val held = m.step(frame(left = hand(trigger = 1f), right = hand()), true, scene, 22 * ms)
        assertTrue(Action.DOWN !in held.actions(), "the switching press waits for its release")
        m.step(frame(left = hand(trigger = 0f), right = hand()), true, scene, 33 * ms)
        m.step(frame(left = hand(trigger = 0.3f), right = hand()), true, scene, 44 * ms)
        assertEquals(listOf(Action.DOWN), m.step(frame(left = hand(trigger = 1f), right = hand()), true, scene, 55 * ms).actions())
    }

    @Test
    fun `losing focus cancels the press and held keys, and a still-held trigger does not press again`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        m.step(frame(right = hand(trigger = 1f)), true, scene, 11 * ms)
        m.step(frame(left = hand(stickX = 1f), right = hand(trigger = 1f)), true, scene, 22 * ms)
        val lost = m.step(frame(left = hand(stickX = 1f), right = hand(trigger = 1f)), false, scene, 33 * ms)
        assertEquals(listOf(Action.CANCEL), lost.actions())
        val up = lost.keys.single()
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, up.keyCode)
        assertEquals(KeyEvent.FLAG_CANCELED, up.flags)
        assertNull(lost.laser)
        assertEquals(XrTheaterInputModel.Output.NONE, m.step(frame(right = hand(trigger = 1f)), false, scene, 44 * ms))
        val back = m.step(frame(right = hand(trigger = 1f)), true, scene, 55 * ms)
        assertTrue(Action.DOWN !in back.actions())
    }

    @Test
    fun `no scene cancels like losing focus`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        assertEquals(listOf(Action.HOVER_EXIT), m.step(frame(right = hand()), true, null, 11 * ms).actions())
    }

    @Test
    fun `D103 A on the panel is OK while only the skip button shows, the trigger still points`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        val skip = scene.copy(primaryIsOk = true)
        m.step(frame(right = hand()), true, skip, 0)
        val press = m.step(frame(right = hand(primary = true)), true, skip, 11 * ms)
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, press.keys.single().keyCode)
        assertTrue(Action.DOWN !in press.actions())
        // The controls come up during the press: its release still belongs to the key.
        val release = m.step(frame(right = hand()), true, scene, 22 * ms)
        assertEquals(KeyEvent.ACTION_UP, release.keys.single().action)
        m.step(frame(right = hand(trigger = 0.3f)), true, skip, 33 * ms)
        assertEquals(listOf(Action.DOWN), m.step(frame(right = hand(trigger = 1f)), true, skip, 44 * ms).actions())
    }

    @Test
    fun `A on the panel presses the pointer, off the panel it is DPAD_CENTER`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        val press = m.step(frame(right = hand(primary = true)), true, scene, 11 * ms)
        assertEquals(listOf(Action.DOWN), press.actions())
        assertTrue(press.keys.isEmpty())
        assertEquals(listOf(Action.UP), m.step(frame(right = hand()), true, scene, 22 * ms).actions())

        val off = m.step(frame(right = hand(aim = away, primary = true)), true, scene, 33 * ms)
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, off.keys.single().keyCode)
        assertTrue(Action.DOWN !in off.actions())
    }

    @Test
    fun `B or Y sends the panel nothing and the stick is a held D-pad key`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        assertTrue(m.step(frame(left = hand(secondary = true)), true, scene, 0).keys.isEmpty())
        val stick = m.step(frame(left = hand(stickX = 1f)), true, scene, 11 * ms).keys
        assertEquals(listOf(KeyEvent.ACTION_DOWN to KeyEvent.KEYCODE_DPAD_RIGHT), stick.map { it.action to it.keyCode })
        assertEquals(Hand.LEFT, m.hand, "B/Y and the stick never switch hands (only the left is tracked here)")
    }

    @Test
    fun `laser goes to the hit, a dim stub on a miss only while the controls show`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        val hit = assertNotNull(m.step(frame(right = hand()), true, scene, 0).laser)
        assertEquals(-2f, hit.end.z, 1e-3f)
        assertEquals(false, hit.dim)
        val stub = assertNotNull(m.step(frame(right = hand(aim = away)), true, scene, 11 * ms).laser)
        assertTrue(stub.dim)
        assertEquals(XrTheaterInputModel.STUB_M, (stub.end - stub.origin).length(), 1e-3f)
        assertNull(m.step(frame(right = hand(aim = away)), true, hiddenScene, 22 * ms).laser)
        assertNull(m.step(frame(right = hand(aim = away)), true, hiddenScene, 22 * ms).cursor)
        assertNull(m.step(frame(right = hand(tracked = false)), true, scene, 33 * ms).laser)
    }

    @Test
    fun `cancel ends the gesture so a held trigger never clicks`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        m.step(frame(right = hand(trigger = 1f)), true, scene, 11 * ms)
        assertEquals(listOf(Action.CANCEL), m.cancel(22 * ms).actions())
        assertTrue(m.step(frame(right = hand(trigger = 0f)), true, scene, 33 * ms).actions().none { it == Action.UP })
    }

    @Test
    fun `P5_2 with VR video only the bar is hit, and a press beside it is reported once`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        val bar = scene.copy(hitTop = 0.6f, offPanelTaps = true)
        val first = m.step(frame(right = hand()), true, bar, 0)  // aims at v = 0.5
        assertTrue(first.events.isEmpty())
        assertNull(first.cursor)
        assertTrue(assertNotNull(first.laser).dim)
        val press = m.step(frame(right = hand(trigger = 1f)), true, bar, 11 * ms)
        assertTrue(press.offPanelTap)
        assertTrue(press.events.isEmpty())
        assertTrue(!m.step(frame(right = hand(trigger = 1f)), true, bar, 22 * ms).offPanelTap, "held")
        m.step(frame(right = hand()), true, bar, 33 * ms)
        assertTrue(m.step(frame(right = hand(aim = away, trigger = 1f)), true, bar, 44 * ms).offPanelTap, "any direction")
    }

    @Test
    fun `P5_2 a drag that began on the bar goes on above it`() {
        val m = XrTheaterInputModel(pressSlopPx = 5f)
        val bar = scene.copy(hitTop = 0.6f, offPanelTaps = true)
        fun low(deg: Float) = Pose(Vec3(0f, 0f, 0f), Quat.fromAxisAngle(Vec3(1f, 0f, 0f), Math.toRadians(deg.toDouble()).toFloat()))
        m.step(frame(right = hand(aim = low(-10f))), true, bar, 0)
        val down = m.step(frame(right = hand(aim = low(-10f), trigger = 1f)), true, bar, 11 * ms)
        assertEquals(listOf(Action.DOWN), down.actions())
        assertTrue(!down.offPanelTap)
        val drag = m.step(frame(right = hand(aim = low(5f), trigger = 1f)), true, bar, 22 * ms)
        assertEquals(listOf(Action.MOVE), drag.actions())
        assertNotNull(drag.cursor)
        assertEquals(listOf(Action.UP), m.step(frame(right = hand(aim = low(5f))), true, bar, 33 * ms).actions())
    }

    /** P6.8c: such a press closes an open menu, so one that began on the menu must never count. */
    @Test
    fun `a slider dragged off the panel is no press beside it`() {
        val m = XrTheaterInputModel(pressSlopPx = 5f)
        val flat = scene.copy(offPanelTaps = true)
        m.step(frame(right = hand()), true, flat, 0)
        assertTrue(!m.step(frame(right = hand(trigger = 1f)), true, flat, 11 * ms).offPanelTap)
        for (i in 2..60) assertTrue(!m.step(frame(right = hand(aim = away, trigger = 1f)), true, flat, i * 11 * ms).offPanelTap, "$i")
        assertTrue(!m.step(frame(right = hand(aim = away)), true, flat, 61 * 11 * ms).offPanelTap, "let go")
        assertTrue(m.step(frame(right = hand(aim = away, trigger = 1f)), true, flat, 62 * 11 * ms).offPanelTap, "a new press")
    }

    /** Aims at [u], [v] of the panel (2 m x 1.125 m, 2 m away). */
    private fun at(u: Float, v: Float): Pose {
        val yaw = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), -atan((u - 0.5f) * 2f / 2f))
        return Pose(Vec3(0f, (0.5f - v) * 1.125f, 0f), yaw)
    }

    @Test
    fun `P6_8c a press just off the edge closes nothing, one clearly beside it does`() {
        val flat = scene.copy(offPanelTaps = true)
        fun press(scene: XrTheaterInputModel.Scene, aim: Pose): Boolean {
            val m = XrTheaterInputModel(pressSlopPx = 30f)
            m.step(frame(right = hand(aim = aim)), true, scene, 0)
            return m.step(frame(right = hand(aim = aim, trigger = 1f)), true, scene, 11 * ms).offPanelTap
        }
        for ((u, v) in listOf(0.98f to 0.5f, 1.03f to 0.5f, -0.03f to 0.5f, 0.8f to 1.03f, 0.8f to -0.03f)) {
            assertTrue(!press(flat, at(u, v)), "$u, $v")
        }
        for ((u, v) in listOf(1.06f to 0.5f, -0.06f to 0.5f, 0.8f to 1.06f, 0.8f to -0.06f)) assertTrue(press(flat, at(u, v)), "$u, $v")
        // VR video: beside the bar; with nothing to point at, the panel's own edge is nowhere.
        assertTrue(!press(flat.copy(hitTop = 0.6f), at(0.5f, 0.57f)))
        assertTrue(press(flat.copy(hitTop = 0.6f), at(1.02f, 0.3f)))
        assertTrue(press(flat.copy(hitTop = 2f), at(1.02f, 0.5f)))
    }

    @Test
    fun `P6_8c a pinch that began on the panel and dips off it closes nothing`() {
        val flat = scene.copy(offPanelTaps = true)
        fun pull(slowMs: Long): Boolean {
            val m = XrTheaterInputModel(pressSlopPx = 30f)
            m.step(frame(right = hand(aim = at(0.9f, 0.95f))), true, flat, 0)
            m.step(frame(right = hand(aim = at(0.9f, 0.97f), trigger = 0.3f)), true, flat, 11 * ms)
            return m.step(frame(right = hand(aim = at(0.9f, 1.1f), trigger = 1f)), true, flat, (11 + slowMs) * ms).offPanelTap
        }
        assertTrue(!pull(40))
        assertTrue(pull(400), "a finger resting on the trigger while aiming beside the panel")
    }

    @Test
    fun `without offPanelTaps a press beside the panel is nothing`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand(aim = away)), true, scene, 0)
        assertTrue(!m.step(frame(right = hand(aim = away, trigger = 1f)), true, scene, 11 * ms).offPanelTap)
    }

    /** OH3: a hand leaves the cameras' sight, or a controller is put down, in the middle of a press. */
    @Test
    fun `a hand that is gone cancels its press, and holds nothing on its return`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        assertEquals(listOf(Action.DOWN), m.step(frame(right = hand(trigger = 1f)), true, scene, 11 * ms).actions())
        val gone = m.step(frame(), true, scene, 22 * ms)
        assertEquals(listOf(Action.CANCEL), gone.actions(), "no click")
        assertNull(gone.laser)
        assertNull(gone.cursor)
        assertEquals(emptyList(), m.step(frame(), true, scene, 33 * ms).actions())
        // Back within a moment, the fingers still together: the same press, which is over.
        assertTrue(Action.DOWN !in m.step(frame(right = hand(trigger = 1f)), true, scene, 44 * ms).actions())
        assertTrue(Action.DOWN !in m.step(frame(right = hand(trigger = 1f)), true, scene, 55 * ms).actions())
        m.step(frame(right = hand()), true, scene, 66 * ms)
        assertEquals(listOf(Action.DOWN), m.step(frame(right = hand(trigger = 1f)), true, scene, 77 * ms).actions())
    }

    @Test
    fun `the other hand takes over half a second after the first is gone`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        m.step(frame(right = hand(trigger = 1f)), true, scene, 11 * ms)
        m.step(frame(left = hand()), true, scene, 22 * ms)
        val taken = m.step(frame(left = hand()), true, scene, 600 * ms)
        assertEquals(Hand.LEFT, taken.hand)
        assertNotNull(taken.laser)
        assertEquals(listOf(Action.DOWN), m.step(frame(left = hand(trigger = 1f)), true, scene, 620 * ms).actions())
    }

    @Test
    fun `VR video, a pinch interrupted off the panel is one tap, not two`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        val vr = scene.copy(offPanelTaps = true)
        m.step(frame(right = hand(aim = away)), true, vr, 0)
        assertTrue(m.step(frame(right = hand(aim = away, trigger = 1f)), true, vr, 11 * ms).offPanelTap)
        m.step(frame(), true, vr, 22 * ms)
        assertTrue(!m.step(frame(right = hand(aim = away, trigger = 1f)), true, vr, 33 * ms).offPanelTap)
    }

    @Test
    fun `a controller that is gone cancels its OK and stick keys`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand(aim = away)), true, scene, 0)
        assertEquals(KeyEvent.ACTION_DOWN, m.step(frame(right = hand(aim = away, primary = true)), true, scene, 11 * ms).keys.single().action)
        val up = m.step(frame(), true, scene, 22 * ms).keys.single()
        assertEquals(KeyEvent.ACTION_UP to KeyEvent.FLAG_CANCELED, up.action to up.flags)
        assertEquals(emptyList(), m.step(frame(right = hand(aim = away, primary = true)), true, scene, 33 * ms).keys, "still the old press")
    }

    @Test
    fun `the press that wakes a sleeping controller counts`() {
        val m = XrTheaterInputModel(pressSlopPx = 30f)
        m.step(frame(right = hand()), true, scene, 0)
        m.step(frame(), true, scene, 11 * ms)
        assertEquals(listOf(Action.DOWN), m.step(frame(right = hand(trigger = 1f)), true, scene, 22 * ms).actions())
    }
}
