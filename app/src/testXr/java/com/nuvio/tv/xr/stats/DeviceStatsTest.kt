package com.nuvio.tv.xr.stats

import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.mvstereo.MvCodec
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.tv.xr.view.TheaterViewSettings
import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.tv.xr.view.XrViewResolver
import com.nuvio.tv.xr.view.XrViewSettings
import com.nuvio.xr.runtime.depth.DepthLiveStats
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class DeviceStatsTest {

    private fun text(line: List<StatText>) = line.joinToString("") { it.text }
    private fun line(s: DeviceStats, label: String) = StatFormat.lines(s).first { it.first().text.trim() == label }
    private fun level(s: DeviceStats, label: String, part: String) = line(s, label).first { part in it.text }.level

    @Test
    fun parsesKernelFiles() {
        val statm = "123456 2500 300 1 0 400 0\n".toByteArray()
        assertEquals(2500L * 4096, StatMath.residentBytes(statm, statm.size, 4096))
        assertEquals(DeviceStats.UNKNOWN, StatMath.residentBytes(statm, 0, 4096))
        assertEquals(DeviceStats.UNKNOWN, StatMath.residentBytes("garbage".toByteArray(), 7, 4096))
        val clock = "1478400\n0000".toByteArray()
        assertEquals(1478400L, StatMath.parseLong(clock, 0, 8), "stops at the newline")
        assertEquals(-1L, StatMath.parseLong(clock, 0, -1), "unreadable file")
        assertEquals(-1L, StatMath.parseLong("n/a".toByteArray(), 0, 3))
    }

    @Test
    fun percentages() {
        assertEquals(25f, StatMath.cpuPercent(2000, 1000, 8))
        assertEquals(100f, StatMath.cpuPercent(9000, 1000, 8), "rounding never shows more than all cores")
        assertTrue(StatMath.cpuPercent(10, 0, 8).isNaN())
        assertEquals(75f, StatMath.usedPercent(4000, 1000))
        assertTrue(StatMath.usedPercent(DeviceStats.UNKNOWN, 0).isNaN())
        assertTrue(StatMath.percentOf(10f, Float.NaN).isNaN())
    }

    @Test
    fun rates() {
        assertEquals(8_000_000f, StatMath.bitsPerSecond(1_000_000, 2_000_000, 1000))
        assertTrue(StatMath.bitsPerSecond(-1, 5, 1000).isNaN(), "counter unsupported")
        assertTrue(StatMath.bitsPerSecond(10, 5, 1000).isNaN(), "counter reset")
        assertEquals(40_000_000f, StatMath.fileBitrate(36_000_000_000, 7_200_000))
        assertTrue(StatMath.fileBitrate(null, 1000).isNaN())
        assertTrue(StatMath.fileBitrate(1000, -9_223_372_036_854_775_807L).isNaN(), "TIME_UNSET")
    }

    @Test
    fun batteryTrend() {
        val t = BatteryTrend()
        assertTrue(t.add(0, 3_000_000, 75, false).isNaN())
        assertTrue(t.add(30_000, 2_998_000, 75, false).isNaN(), "too early")
        // 20 mAh of 4000 mAh in two minutes.
        assertEquals(15f, t.add(120_000, 2_980_000, 75, false), 0.3f)
        assertTrue(t.add(125_000, 2_980_000, 75, true).isNaN(), "charger plugged in")
        assertTrue(t.add(245_000, 3_000_000, 75, true) < 0f)
        assertTrue(t.add(250_000, -1, 75, true).isNaN(), "no counter")
    }

    @Test
    fun framePacing() {
        val p = 13_888_889L
        fun samples(vararg slots: Int) = LongArray(slots.size * 6).also { a ->
            slots.forEachIndexed { i, slot ->
                a[i * 6] = 1_000_000_000L + slot * p
                a[i * 6 + 1] = p
            }
        }
        val w = FrameWindow()
        w.add(samples(0, 1, 2, 3))
        assertEquals(0, w.missed)
        assertEquals(72f, w.fps, 0.1f)
        w.add(samples(4, 6, 7))
        assertEquals(1, w.missed, "slot 5 got no frame; the first gap spans two calls")
        assertEquals(72f * 3 / 4, w.fps, 0.1f)
        w.add(samples(1000))
        assertTrue(w.fps.isNaN(), "a pause is not a row of missed frames")
        w.add(null)
        assertEquals(-1, w.missed)
    }

    @Test
    fun measuredNeed() {
        val n = NeededRate()
        assertTrue(n.add(5_000_000, 0).isNaN(), "the first call only sets the start")
        var rate = Float.NaN
        for (i in 1..20) rate = n.add(5_000_000, i * 1000L)
        assertEquals(40_000_000f, rate, 100f)
        assertTrue(n.add(5_000_000, 900_000).isNaN(), "a seek starts over")
    }

    @Test
    fun recentDrops() {
        val d = RecentDrops()
        assertEquals(0, d.add(7), "what was dropped before does not count")
        assertEquals(2, d.add(9))
        repeat(DeviceStats.DROP_WINDOW_S - 1) { assertEquals(2, d.add(9)) }
        assertEquals(0, d.add(9), "left the window")
        assertEquals(0, d.add(1), "a new player starts over")
        assertEquals(0, d.add(-1))
    }

    @Test
    fun unknownValuesAreNeverNumbers() {
        val lines = StatFormat.lines(DeviceStats()).map(::text)
        assertEquals(8, lines.size)
        assertEquals("CPU  device n/a  busiest core n/a  app n/a", lines[0])
        assertFalse(lines.any { it.any(Char::isDigit) && "3D" !in it }, lines.toString())
        assertTrue(StatFormat.lines(DeviceStats()).flatten().none { it.level == StatLevel.WARN || it.level == StatLevel.HOT })
    }

    @Test
    fun formatsAFullSample() {
        val s = sample()
        assertEquals(
            listOf(
                "CPU  device 43%  busiest core 72%  app 21%  1478 MHz",
                "GPU  device 59%  app 8.4 ms  compositor 3.1 ms",
                "RAM  device 4.5 of 6.1 GB (74%)  app 1.4 GB  BATT 85% -12%/h",
                "NET  41.2 Mbit/s  108% of video's 38  link 85.0",
                "TEMP battery 38°C  throttle none, heat 62%",
                "VIEW 72 of 72 fps  missed 0  compositor dropped 0",
                "PLAY buffer 28.4 s  decode 48/48 fps  dropped 3  stalls 0",
                "VID  HEVC 3840x2160 10-bit  lost 0  uneven 1%  3D rewrite 2.1 ms",
            ),
            StatFormat.lines(s).map(::text),
        )
        assertTrue(StatFormat.lines(s).flatten().none { it.level == StatLevel.HOT || it.level == StatLevel.WARN })
        assertEquals(StatFormat.lines(sample()), StatFormat.lines(s), "same values = nothing to redraw")
    }

    @Test
    fun marksTheBottleneck() {
        val s = sample()
        s.gpuPct = 94f
        s.cpuWorstPct = 98f
        s.bufferedMs = 1_500
        s.netBps = 20e6f
        s.linkBps = 25e6f
        s.thermalStatus = 2
        s.droppedRecent = 1
        s.decodedFps = 30f
        assertEquals(StatLevel.HOT, level(s, "GPU", "device"))
        assertEquals(StatLevel.HOT, level(s, "CPU", "busiest"))
        assertEquals(StatLevel.NORMAL, level(s, "CPU", "device"))
        assertEquals(StatLevel.HOT, level(s, "PLAY", "buffer"))
        assertEquals(StatLevel.HOT, level(s, "PLAY", "decode"))
        assertEquals(StatLevel.HOT, level(s, "PLAY", "dropped"))
        s.lostTotal = 7
        s.lostRecent = 2
        s.unevenPct = 40f
        assertEquals(StatLevel.HOT, level(s, "VID", "lost"))
        assertEquals(StatLevel.HOT, level(s, "VID", "uneven"))
        assertEquals(StatLevel.HOT, level(s, "NET", "of video"))
        assertEquals(StatLevel.HOT, level(s, "NET", "link"))
        assertEquals(StatLevel.HOT, level(s, "TEMP", "throttle"))
        s.playing = false
        assertEquals(StatLevel.NORMAL, level(s, "PLAY", "decode"), "a paused player decodes nothing")
        s.bufferedMs = 50_000
        s.netBps = 0f
        assertEquals(StatLevel.NORMAL, level(s, "NET", "of video"), "a full buffer downloads nothing")
    }

    @Test
    fun logLineKeepsPeaks() {
        val log = StatsLog()
        val s = sample()
        log.add(s)
        s.gpuPct = 95f
        s.bufferedMs = 900
        s.missedFrames = 4
        log.add(s)
        s.bufferedMs = 30_000
        assertEquals(2, log.samples)
        val f = log.take(s).toMap()
        assertEquals("77/95", f["gpu"])
        assertEquals(900L, f["bufMinMs"])
        assertEquals(4, f["missed"])
        assertEquals("n/a", f["cpuC"])
        assertEquals(0, log.samples)
        assertEquals("n/a", log.take(DeviceStats()).toMap()["gpu"])
    }

    @Test
    fun sitsInTheTopLeftCornerInShape() {
        val r = StatsPlacement.rect(16f / 9f)
        assertTrue(r.u0 in 0f..0.02f && r.v0 in 0f..0.02f)
        // BL36: on the 960 x 540 dp panel the view menu's title line starts about 110 dp down.
        val withMenu = r.v0 + r.height * StatsPainter.MENU_HEIGHT / StatsPainter.HEIGHT
        assertTrue(withMenu * 540f < 112f, "above the menu's title")
        assertEquals(StatsPainter.WIDTH.toFloat() / StatsPainter.HEIGHT, r.width * 16f / (r.height * 9f), 0.01f)
    }

    /** BL52: one more line while 2D to 3D runs, in the same space. */
    @Test
    fun depthLineOnlyWhile2dTo3dRuns() {
        val s = sample()
        assertEquals(8, StatFormat.lines(s).size)
        s.depth = DepthLiveStats.Snapshot("EdgePad int8", DepthLiveStats.State.RUNNING, 7.42f, 98.3f, 112.4f)
        assertEquals("2D3D EdgePad int8 on CPU  7.4 maps/s  model 98 ms  total 112 ms", text(line(s, "2D3D")))
        assertEquals(9, StatFormat.lines(s).size)
        s.depth = DepthLiveStats.Snapshot("ZipDepth", DepthLiveStats.State.RESTING, 0f, Float.NaN, Float.NaN)
        assertEquals("2D3D ZipDepth on CPU  0.0 maps/s  model n/a  total n/a  resting, fixed depth", text(line(s, "2D3D")))
        assertEquals(StatLevel.HOT, level(s, "2D3D", "resting"))
        s.depth = DepthLiveStats.Snapshot("EdgePad", DepthLiveStats.State.RUNNING, 9f, 60f, 70f, DepthRuntime.GPU)
        assertEquals("2D3D EdgePad on GPU  9.0 maps/s  model 60 ms  total 70 ms", text(line(s, "2D3D")))
        s.depth = DepthLiveStats.Snapshot("ZipDepth", DepthLiveStats.State.RUNNING, 6f, 90f, 99f, DepthRuntime.CPU, gpuFailed = true)
        assertEquals("2D3D ZipDepth on CPU  GPU failed  6.0 maps/s  model 90 ms  total 99 ms", text(line(s, "2D3D")))
        assertEquals(StatLevel.WARN, level(s, "2D3D", "GPU failed"))
        s.depth = DepthLiveStats.Snapshot("ZipDepth", DepthLiveStats.State.RESTING, 0f, Float.NaN, Float.NaN)
        assertEquals("ZipDepth/RESTING", StatsLog().also { it.add(s) }.take(s).toMap()["depth"])
        assertEquals(StatsPainter.LINE_PX, StatsPainter.linePx(8, menuOpen = true))
        assertTrue(9 * StatsPainter.linePx(9, menuOpen = true) + 2 * StatsPainter.PAD_Y <= StatsPainter.MENU_HEIGHT + 0.01f)
    }

    private fun view(settings: XrViewSettings = XrViewSettings.DEFAULT, stereo: StereoPacking? = null,
                     projection: VrProjection? = null, failed: Map<XrEnvironmentMode, EnvironmentProblem> = emptyMap()) =
        TheaterViewSettings.State(
            defaults = settings,
            environments = XrEnvironmentMode.entries,
            failedEnvironments = failed,
            effective = XrViewResolver.resolve(settings, detected = stereo?.let { StereoLayout(it) },
                detectedProjection = projection, unavailable = failed.keys),
        )

    private fun fx(state: TheaterViewSettings.State, picture: ActiveEffects.Picture = ActiveEffects.Picture(state.effective.stereo)) =
        StatFormat.lines(DeviceStats().apply { effects = ActiveEffects.of(state, picture) }).drop(8).map(::text)

    @Test
    fun noEffectsLineWhenNothingIsOn() {
        assertEquals(emptyList(), fx(view()))
        assertEquals(8, StatFormat.lines(sample()).size)
        assertEquals("none", StatsLog().take(sample()).toMap()["fx"])
    }

    @Test
    fun listsWhatIsOn() {
        val settings = XrViewSettings(environment = XrEnvironmentMode.HOME_THEATER, glow = XrGlowMode.PICTURE,
            glowBrightnessPct = 40, sharpness = 3, filmDepthStrength = 3)
        val state = view(settings, StereoPacking.FRAME_SEQUENTIAL).copy(discSubtitleDepth = true)
        val picture = ActiveEffects.Picture(state.effective.stereo, mvCodec = MvCodec.MVC, depthRange = true,
            depthRangeMs = 0.83f, dovi = true, doviMs = 4.2f, spatialAudio = true, spatialCorePct = 3.4f)
        assertEquals(
            listOf(
                "FX   MVC  home theater  glow picture 40%  sharp 3",
                "     3D depth +3 0.8 ms  DoVi to SDR 4.2 ms",
                "     subs at disc depth  spatial audio 3% core",
            ),
            fx(state, picture),
        )
        val s = sample().apply { effects = ActiveEffects.of(state, picture) }
        assertTrue((StatsLog().take(s).toMap()["fx"] as String).startsWith("MVC, home theater, glow picture 40%"))
    }

    @Test
    fun aSettingWithoutEffectIsNotListed() {
        val settings = XrViewSettings(glow = XrGlowMode.NEUTRAL, sharpness = 2, filmDepthStrength = -4)
        // A 2D film has no depth of its own, whatever the setting says.
        val flat = view(settings)
        assertEquals(listOf("FX   glow neutral 20%  sharp 2"),
            fx(flat, ActiveEffects.Picture(flat.effective.stereo, depthRange = true)))
        // Without compositor layers there is no glow, sharpness or depth strength.
        val threeD = view(settings, StereoPacking.SBS_HALF)
        assertEquals(listOf("FX   SBS half"),
            fx(threeD, ActiveEffects.Picture(threeD.effective.stereo, layers = false, depthRange = true)))
        // No glow around the small window of the recommendation page.
        assertEquals(listOf("FX   SBS half  sharp 2  3D depth -4"),
            fx(threeD, ActiveEffects.Picture(threeD.effective.stereo, filmWindow = true, depthRange = true, depthRangeMs = -1f)))
        // VR video has no surroundings, glow, sharpness or depth strength.
        val vr = view(settings.copy(environment = XrEnvironmentMode.CAMP), StereoPacking.SBS_HALF, VrProjection.ERP_180)
        assertEquals(listOf("FX   180 SBS half  camp off: VR video"), fx(vr))
        // A disc's subtitle depth without two views on the screen.
        assertEquals(emptyList(), fx(view().copy(discSubtitleDepth = true)))
        // No film yet.
        assertEquals(emptyList(), fx(threeD, ActiveEffects.Picture(threeD.effective.stereo, shown = false, dovi = true)))
    }

    @Test
    fun saysWhyTheSurroundingsAreNotShown() {
        val chosen = XrViewSettings(environment = XrEnvironmentMode.GRAND_THEATER)
        assertEquals(listOf("FX   grand theater"), fx(view(chosen)))
        val slow = view(chosen, failed = mapOf(XrEnvironmentMode.GRAND_THEATER to EnvironmentProblem.TOO_SLOW))
        assertEquals(listOf("FX   grand theater off: too slow"), fx(slow))
        assertEquals(listOf("FX   grand theater off: not available"), fx(view(chosen).let {
            it.copy(environments = listOf(XrEnvironmentMode.BLACK),
                effective = XrViewResolver.resolve(chosen, unavailable = setOf(XrEnvironmentMode.GRAND_THEATER)))
        }))
        val glow = view(XrViewSettings(glow = XrGlowMode.PICTURE))
        assertEquals(listOf("FX   glow off: too slow"),
            fx(glow.copy(glowTooSlow = true, effective = glow.effective.copy(glow = null))))
    }

    @Test
    fun theLongestEffectsStillFitThePanel() {
        val failed = mapOf(XrEnvironmentMode.GRAND_THEATER to EnvironmentProblem.TOO_SLOW)
        val settings = XrViewSettings(environment = XrEnvironmentMode.GRAND_THEATER, glow = XrGlowMode.NEUTRAL,
            glowBrightnessPct = 100, sharpness = 5, filmDepthStrength = -10)
        val state = view(settings, StereoPacking.FRAME_SEQUENTIAL, failed = failed).copy(discSubtitleDepth = true)
        val s = sample().apply {
            depth = DepthLiveStats.Snapshot("ZipDepth int8", DepthLiveStats.State.RESTING, 0f, 100f, 100f, gpuFailed = true)
            effects = ActiveEffects.of(state, ActiveEffects.Picture(state.effective.stereo, mvCodec = MvCodec.MV_HEVC,
                depthRange = true, depthRangeMs = 12.3f, dovi = true, doviMs = 14.2f, spatialAudio = true, spatialCorePct = 100f))
        }
        val lines = StatFormat.lines(s)
        val added = lines.drop(9).map(::text)
        assertEquals(3, added.size, added.toString())
        assertTrue(added.all { it.length <= StatFormat.LINE_CHARS }, added.toString())
        assertEquals(StatsPainter.LINE_PX, StatsPainter.linePx(lines.size), "full size without the menu")
        assertTrue(lines.size * StatsPainter.linePx(lines.size) + 2 * StatsPainter.PAD_Y <= StatsPainter.HEIGHT + 0.01f)
    }

    /** The overlay belongs to every build: nothing of it may depend on the build type or on the debug sources. */
    @Test
    fun theOverlayIsInReleaseBuildsToo() {
        val sources = java.io.File("src/xr/java/com/nuvio/tv/xr/stats").listFiles()!!.filter { it.extension == "kt" }
        assertTrue(sources.size >= 4)
        for (f in sources) assertFalse(f.readText().let { "BuildConfig" in it || "tv.xr.debug" in it }, f.name)
    }

    private fun sample() = DeviceStats().apply {
        cpuAvgPct = 43f; cpuWorstPct = 72f; appCpuPct = 21f; cpuMhz = 1478f
        gpuPct = 59f; appGpuMs = 8.43f; compositorGpuMs = 3.08f
        ramTotalBytes = 6_115_000_000; ramAvailBytes = 1_600_000_000; appRssBytes = 1_420_000_000
        netBps = 41.2e6f; neededBps = 38e6f; linkBps = 85e6f
        batteryTempC = 38.1f; thermalStatus = 0; thermalHeadroom = 0.62f; batteryPct = 85; batteryDrainPctPerHour = 12f
        fps = 72f; refreshHz = 72f; missedFrames = 0; compositorDropped = 0
        playing = true; bufferedMs = 28_400; decodedFps = 48f; neededFps = 48f; droppedTotal = 3; stalls = 0
        lostTotal = 0; unevenPct = 1f
        video = "HEVC 3840x2160 10-bit"; rewriteMs = 2.1f
    }
}
