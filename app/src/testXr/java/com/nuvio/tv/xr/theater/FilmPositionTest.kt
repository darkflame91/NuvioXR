package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.env.EnvironmentSpec
import com.nuvio.tv.xr.view.TheaterViewSettings
import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.tv.xr.view.XrTitleOverride
import com.nuvio.tv.xr.view.XrViewMenuModel
import com.nuvio.tv.xr.view.XrViewResolver
import com.nuvio.tv.xr.view.XrViewSettings
import com.nuvio.tv.xr.view.XrViewSettingsCodec
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.UvRect
import com.nuvio.xr.runtime.math.VrProjection
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** P7.8: a 3D film on a wide screen moves nearer, so that its background does not turn the eyes outwards. */
class FilmPositionTest {
    private val sbs = StereoLayout(StereoPacking.SBS_FULL)
    private val own = ScreenRigSettings(distanceM = 5.25f, widthM = 6.641405f, curvature = 1f)

    /**
     * How far the eyes turn outwards (degrees, negative = inwards) for a point [at] (-0.5 to 0.5 of the width) whose two
     * pictures lie [parallax] of the width apart, on the film's quads as they are submitted.
     */
    private fun outwardDeg(screen: ScreenRigSettings, widthM: Float, shiftM: Float, parallax: Float, at: Float = 0f): Double {
        val film = ScreenRig(screen).surface(UvRect.FULL)
        val quad = XrQuad(1, Pose.IDENTITY, 1f, 1f, eyeShiftM = shiftM).onSurface(film)
        fun direction(eye: Int): Double {
            val side = if (eye == 0) -1 else 1
            val arc = widthM * (at + side * parallax / 2)
            val r = film.radius
            val x = if (r > 0f) r * sin(arc / r) else arc
            val z = if (r > 0f) r * (1 - cos(arc / r)) else 0f
            val pose = quad.eyePose(eye).position
            return Math.toDegrees(atan2((pose.x + x - side * SubtitleDepth.EYE_DISTANCE_M / 2).toDouble(), -(pose.z + z).toDouble()))
        }
        return direction(1) - direction(0)
    }

    private fun shift(widthM: Float, extra: Int = 0) = FilmPosition.eyeShiftM(true, widthM, extra)

    @Test
    fun `films stay as they were on the screens of everyday`() {
        assertEquals(0f, shift(ScreenRigSettings.DEFAULT_WIDTH_M))
        assertEquals(0f, shift(own.widthM))
        assertEquals(0f, shift(EnvironmentSpec.of(XrEnvironmentMode.HOME_THEATER)!!.maxWidthM))
        assertTrue(shift(EnvironmentSpec.of(XrEnvironmentMode.CAMP)!!.maxWidthM) in 0f..0.005f)
        for (bad in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) assertEquals(0f, shift(bad, 100))
    }

    @Test
    fun `a background of 1 percent is parallel at most, everywhere on every screen`() {
        for (aspect in listOf(4f / 3, 16f / 9, 2.39f)) for (mode in XrEnvironmentMode.entries) {
            val spec = EnvironmentSpec.of(mode) ?: continue
            val rig = spec.rig(0f)
            val width = spec.filmRect(aspect).width * rig.widthM
            for (at in listOf(-0.5f, -0.25f, 0f, 0.25f, 0.5f)) {
                val turned = outwardDeg(rig, width, shift(width), FilmPosition.BACKGROUND, at)
                // On a curved screen the edges are turned towards the viewer: a little is left there.
                assertTrue(turned < if (abs(at) == 0.5f) 0.1 else 0.05, "$mode $aspect at $at: $turned degrees")
            }
        }
        for (width in 1..40) {
            val screen = ScreenRigSettings(distanceM = 9f, widthM = width.toFloat()).clamped()
            val turned = outwardDeg(screen, screen.widthM, shift(screen.widthM), FilmPosition.BACKGROUND)
            assertTrue(turned < 0.05, "$width m: $turned degrees")
        }
    }

    @Test
    fun `the grand theater needs it, and a deep film gets better there too`() {
        val spec = EnvironmentSpec.of(XrEnvironmentMode.GRAND_THEATER)!!
        val rig = spec.rig(0f)
        val width = spec.filmRect(16f / 9).width * rig.widthM
        assertTrue(outwardDeg(rig, width, 0f, 0.01f) > 0.3)
        val before = outwardDeg(rig, width, 0f, 0.02f)
        val after = outwardDeg(rig, width, shift(width), 0.02f)
        assertTrue(after < before - 0.3, "$before to $after")
        assertTrue(outwardDeg(rig, width, shift(width, FilmPosition.MAX_EXTRA), 0.02f) < 0, "the menu's end")
    }

    @Test
    fun `both eyes move alike, towards the nose`() {
        val quad = XrQuad(1, Pose.IDENTITY, 1f, 1f, eyeShiftM = shift(14f)).onSurface(ScreenRig(own).surface(UvRect.FULL))
        val left = quad.eyePose(0).position - quad.pose.position
        val right = quad.eyePose(1).position - quad.pose.position
        assertTrue(left.x > 0)
        assertEquals(left.x, -right.x, 1e-6f)
        assertEquals(0f, abs(left.y) + abs(right.y) + abs(left.z) + abs(right.z), 1e-6f)
    }

    @Test
    fun `never away from the viewer, and inside the part of a scene that is not drawn`() {
        for (mode in XrEnvironmentMode.entries) {
            val width = EnvironmentSpec.of(mode)?.maxWidthM ?: continue
            for (extra in FilmPosition.MIN_EXTRA..FilmPosition.MAX_EXTRA step FilmPosition.STEP) {
                // xr_environment.cpp kMaskInset: 3 % of the film's width on each side.
                assertTrue(shift(width, extra) / width in 0f..0.025f, "$mode $extra")
            }
        }
    }

    @Test
    fun `subtitles keep their distance to the film`() {
        val spec = EnvironmentSpec.of(XrEnvironmentMode.GRAND_THEATER)!!
        val rig = spec.rig(0f)
        val width = rig.widthM
        val film = shift(width)
        val disc = SubtitleDepth.shiftForOffset(10, 1920, width)
        for (own in listOf(0f, SubtitleDepth.shiftForDepth(1f, rig.distanceM), disc)) {
            val unmoved = outwardDeg(rig, width, own, 0f) - outwardDeg(rig, width, 0f, 0f)
            val moved = outwardDeg(rig, width, own + film, 0f) - outwardDeg(rig, width, film, 0f)
            assertEquals(unmoved, moved, 0.002)
        }
        // The disc's 10 pixels are where the film shows an object 10 pixels (per eye) in front.
        assertEquals(outwardDeg(rig, width, film, -20f / 1920), outwardDeg(rig, width, disc + film, 0f), 0.002)
    }

    @Test
    fun `only a film with its own two views on a screen`() {
        fun view(stereo: StereoLayout, vr: VrProjection? = null, depth3d: Boolean = false) =
            XrViewResolver.resolve(XrViewSettings(depth3d = depth3d), XrTitleOverride(filmPosition = 50), stereo, detectedProjection = vr)
        for (p in StereoPacking.entries) assertEquals(p != StereoPacking.MONO, view(StereoLayout(p)).real3d, "$p")
        assertFalse(view(StereoLayout.MONO, depth3d = true).real3d, "2D to 3D")
        assertFalse(view(sbs, VrProjection.ERP_180).real3d)
        assertEquals(50, view(sbs).filmPosition)
        assertEquals(0f, FilmPosition.eyeShiftM(false, 14f, 100))
    }

    @Test
    fun `the row steps from what it shows and never without effect`() {
        val step = FilmPosition.STEP
        assertFalse(FilmPosition.canStep(2.4f, 0, up = false), "on the screen already")
        assertEquals(step, FilmPosition.stepped(2.4f, 0, up = true))
        var extra = 0
        while (FilmPosition.canStep(14.8f, extra, up = false)) {
            val next = FilmPosition.stepped(14.8f, extra, up = false)
            assertTrue(shift(14.8f, next) < shift(14.8f, extra))
            extra = next
        }
        assertEquals(0f, shift(14.8f, extra))
        // The same title at home: its value says less than nothing there, and one step up is one step up.
        assertEquals(0, FilmPosition.shown(2.4f, extra))
        assertEquals(step, FilmPosition.stepped(2.4f, extra, up = true))
        assertEquals(FilmPosition.MAX_EXTRA, FilmPosition.stepped(5f, FilmPosition.MAX_EXTRA, up = true))
        assertNull(FilmPosition.format(0))
        assertEquals("+0.25 %", FilmPosition.format(25))
        assertEquals("-0.75 %", FilmPosition.format(-75))
    }

    @Test
    fun `the menu has the row only for real 3D, and stores it with the title`() {
        val state = TheaterViewSettings.State(titleKey = "t")
        assertNull(XrViewMenuModel.filmPositionRow(state))
        val film = state.copy(effective = state.effective.copy(stereo = sbs))
        assertEquals(XrViewMenuModel.FilmPositionRow(null, canDec = false, canInc = true), assertNotNull(XrViewMenuModel.filmPositionRow(film)))
        assertFalse(XrViewMenuModel.filmPositionRow(film.copy(titleKey = null))!!.canInc)

        val prefs = mutablePreferencesOf()
        XrViewSettingsCodec.writeTitleOverride(prefs, "t", XrTitleOverride(filmPosition = -50), 1)
        assertEquals(XrTitleOverride(filmPosition = -50), XrViewSettingsCodec.readTitleOverride(prefs, "t"))
    }
}
