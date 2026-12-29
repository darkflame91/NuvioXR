package com.nuvio.tv.xr.view

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class XrViewSettingsTest {

    @Test
    fun defaultsEqualTodaysTheater() {
        val d = XrViewSettings.DEFAULT
        assertEquals(ScreenRigSettings.DEFAULT, d.toRig(), "default rig = the screen rig's default")
        assertEquals(XrStereoMode.AUTO, d.stereoMode)
        assertEquals(false, d.swapEyes)
        assertEquals(0f, d.subtitleDepthM, "on the screen")
        assertEquals(XrEnvironmentMode.BLACK, d.environment)
        assertEquals(d, d.clamped())
        val e = XrViewResolver.resolve(d)
        assertEquals(StereoLayout.MONO, e.stereo)
        assertEquals(XrStereoSource.NONE, e.stereoSource)
        assertEquals(ScreenRigSettings.DEFAULT, e.rig)
    }

    @Test
    fun clampsRangesAndNonFiniteValues() {
        val c = XrViewSettings(screenWidthM = 100f, distanceM = 0.1f, curvature = 3f, tiltDeg = -200f, heightM = 9f,
            subtitleDepthM = 5f).clamped()
        assertEquals(ScreenRigSettings.MAX_WIDTH_M, c.screenWidthM)
        assertEquals(ScreenRigSettings.MIN_DISTANCE_M, c.distanceM)
        assertEquals(1f, c.curvature)
        assertEquals(-ScreenRigSettings.MAX_TILT_DEG, c.tiltDeg)
        assertEquals(ScreenRigSettings.MAX_HEIGHT_M, c.heightM)
        assertEquals(0.25f, c.subtitleDepthM, "at most half the distance")
        val n = XrViewSettings(screenWidthM = Float.NaN, distanceM = Float.POSITIVE_INFINITY, subtitleDepthM = Float.NaN).clamped()
        assertEquals(ScreenRigSettings.DEFAULT_WIDTH_M, n.screenWidthM)
        assertEquals(ScreenRigSettings.DEFAULT_DISTANCE_M, n.distanceM)
        assertEquals(XrViewSettings.DEFAULT_SUBTITLE_DEPTH_M, n.subtitleDepthM)
        assertEquals(0f, XrViewSettings(subtitleDepthM = -1f).clamped().subtitleDepthM)
        assertEquals(XrViewSettings.MAX_SUBTITLE_DEPTH_M, XrViewSettings(distanceM = 10f, subtitleDepthM = 9f).clamped().subtitleDepthM)
    }

    @Test
    fun diagonalSetsTheWidth() {
        val s = XrViewSettings.DEFAULT.withDiagonal(3f)
        assertEquals(3f, s.diagonalM, 1e-4f)
        assertTrue(s.screenWidthM > XrViewSettings.DEFAULT.screenWidthM)
    }

    @Test
    fun yawOnlyFromRecenter() {
        val e = XrViewResolver.resolve(XrViewSettings.DEFAULT, yawDeg = 30f)
        assertEquals(30f, e.rig.yawDeg)
        assertEquals(190f - 360f, XrViewSettings.DEFAULT.toRig(190f).yawDeg, "wrapped like the rig")
    }

    // --- resolution order ---

    private val sbs = StereoLayout(StereoPacking.SBS_HALF)
    private val tbRl = StereoLayout(StereoPacking.TB_HALF, swapEyes = true)

    @Test
    fun autoFollowsDetection() {
        val e = XrViewResolver.resolve(XrViewSettings.DEFAULT, detected = tbRl)
        assertEquals(tbRl, e.stereo)
        assertEquals(XrStereoSource.DETECTION, e.stereoSource)
    }

    @Test
    fun profileDefaultBeatsDetection() {
        val e = XrViewResolver.resolve(XrViewSettings(stereoMode = XrStereoMode.MONO), detected = sbs)
        assertEquals(StereoLayout.MONO, e.stereo)
        assertEquals(XrStereoSource.PROFILE, e.stereoSource)
    }

    @Test
    fun titleOverrideBeatsProfileAndDetection() {
        val e = XrViewResolver.resolve(XrViewSettings(stereoMode = XrStereoMode.MONO),
            XrTitleOverride(stereoMode = XrStereoMode.TB_FULL), detected = sbs)
        assertEquals(StereoLayout(StereoPacking.TB_FULL), e.stereo)
        assertEquals(XrStereoSource.TITLE, e.stereoSource)
        val auto = XrViewResolver.resolve(XrViewSettings(stereoMode = XrStereoMode.MONO),
            XrTitleOverride(stereoMode = XrStereoMode.AUTO), detected = sbs)
        assertEquals(sbs, auto.stereo, "a title can go back to AUTO over a forced profile default")
        assertEquals(XrStereoSource.DETECTION, auto.stereoSource)
    }

    @Test
    fun debugOverrideWinsOverEverything() {
        val debug = StereoLayout(StereoPacking.SBS_FULL)
        val e = XrViewResolver.resolve(XrViewSettings(stereoMode = XrStereoMode.MONO, swapEyes = true),
            XrTitleOverride(XrStereoMode.TB_HALF, swapEyes = true), detected = sbs, debug = debug)
        assertEquals(debug, e.stereo, "its own eye order, no swap flip")
        assertEquals(XrStereoSource.DEBUG, e.stereoSource)
    }

    @Test
    fun swapEyesFlipsTheResolvedOrder() {
        assertEquals(StereoLayout(StereoPacking.TB_HALF), XrViewResolver.resolve(XrViewSettings(swapEyes = true), detected = tbRl).stereo)
        assertEquals(sbs.copy(swapEyes = true), XrViewResolver.resolve(XrViewSettings.DEFAULT, XrTitleOverride(swapEyes = true), detected = sbs).stereo)
        assertEquals(sbs, XrViewResolver.resolve(XrViewSettings(swapEyes = true), XrTitleOverride(swapEyes = false), detected = sbs).stereo,
            "title swap beats the profile swap")
        assertEquals(StereoLayout.MONO, XrViewResolver.resolve(XrViewSettings(swapEyes = true)).stereo, "no swap on MONO")
        assertEquals(StereoLayout(StereoPacking.SBS_FULL, true),
            XrViewResolver.resolve(XrViewSettings(stereoMode = XrStereoMode.SBS_FULL, swapEyes = true)).stereo)
    }

    @Test
    fun framesInTurnCanBeChosenForAnyFlatVideo() {
        val chosen = XrTitleOverride(XrStereoMode.FRAME_SEQUENTIAL)
        val fs = StereoLayout(StereoPacking.FRAME_SEQUENTIAL)
        val e = XrViewResolver.resolve(XrViewSettings.DEFAULT, chosen, detected = StereoLayout.MONO)
        assertEquals(fs, e.stereo)
        assertEquals(XrStereoSource.TITLE, e.stereoSource)
        assertEquals(fs.copy(swapEyes = true),
            XrViewResolver.resolve(XrViewSettings.DEFAULT, chosen.copy(swapEyes = true), detected = StereoLayout.MONO).stereo)
        // MV-HEVC / MVC: only detection knows whether there are two views to show.
        assertEquals(StereoLayout.MONO, XrViewResolver.resolve(XrViewSettings.DEFAULT, chosen, detected = StereoLayout.MONO, multiview = true).stereo)
        assertEquals(XrStereoSource.DETECTION, XrViewResolver.resolve(XrViewSettings.DEFAULT, chosen, detected = fs, multiview = true).stereoSource)
    }

    // --- title key ---

    @Test
    fun titleKeyIsPerRelease() {
        val a = XrTitleKey.of("tt1", "tt1:1:2", "Movie.HSBS.mkv", "https://h/x/Movie.HSBS.mkv?token=1")
        assertNotNull(a)
        assertEquals(a, XrTitleKey.of("tt1", "tt1:1:2", " movie.hsbs.MKV ", "https://other/y?token=2"), "filename wins, case-insensitive")
        assertNotEquals(a, XrTitleKey.of("tt1", "tt1:1:2", "Movie.2D.mkv", null), "another release of the same title")
        assertEquals(a, XrTitleKey.of("tt1", "tt1:1:2", null, "https://h/x/Movie.HSBS.mkv?token=1"),
            "no filename passed = the filename from the URL path, same key as with the filename")
        assertEquals(a, XrTitleKey.of("tt1", "tt1:1:2", null, "https://cdn2/other/path/movie.hsbs.mkv"))
        assertNotEquals(XrTitleKey.of("tt1", null, null, "https://h/a/play?id=1"), XrTitleKey.of("tt1", null, null, "https://h/b/play?id=1"),
            "no filename in the path: the URL without query")
        assertEquals("Movie.mkv", XrTitleKey.filenameFromUrl("https://h/x/Movie.mkv?t=1"))
        assertEquals(null, XrTitleKey.filenameFromUrl("https://h/x/play"))
        assertNotEquals(a, XrTitleKey.of("tt1", "tt1:1:3", "Movie.HSBS.mkv", null), "another episode")
        assertEquals(24, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun titleKeyFallsBackToTheUrlWithoutQuery() {
        val a = XrTitleKey.of(null, null, null, "https://h/stream/index.m3u8?sig=1#t=3")
        assertEquals(a, XrTitleKey.of(null, null, "", "https://h/stream/index.m3u8?sig=2"))
        assertEquals("https://h/a", XrTitleKey.urlWithoutQuery(" https://h/a?b=c#d "))
        assertNull(XrTitleKey.of(null, null, null, null))
        assertNull(XrTitleKey.of(" ", null, " ", ""))
        assertNotNull(XrTitleKey.of("tt9", null, null, null))
        assertEquals(XrTitleKey.of("tt9", "tt9", "f", null), XrTitleKey.of("tt9", null, "f", null), "movie video id = meta id")
    }

    // --- recenter ---

    @Test
    fun recenterYawFollowsTheHead() {
        assertEquals(0f, XrRecenter.yawDegFor(Pose.IDENTITY)!!, 1e-4f)
        val left30 = Pose(Vec3(0.1f, 1.6f, 0f), Quat.fromAxisAngle(Vec3(0f, 1f, 0f), Math.toRadians(30.0).toFloat()))
        assertEquals(30f, XrRecenter.yawDegFor(left30)!!, 1e-3f)
        val right100 = Pose(orientation = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), Math.toRadians(-100.0).toFloat()))
        assertEquals(-100f, XrRecenter.yawDegFor(right100)!!, 1e-3f)
        val up = Pose(orientation = Quat.fromAxisAngle(Vec3(1f, 0f, 0f), Math.toRadians(90.0).toFloat()))
        assertNull(XrRecenter.yawDegFor(up), "looking straight up has no heading")
    }
}
