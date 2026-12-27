package com.nuvio.tv.xr.debug

import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.xr.player.XrStartMode
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrTestLaunchTest {

    private fun valid(vararg extras: Pair<String, Any?>): XrLaunchParseResult.Valid =
        assertIs<XrLaunchParseResult.Valid>(parseXrLaunchExtras(mapOf(*extras)))

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    @Test
    fun `url is required`() {
        assertIs<XrLaunchParseResult.Invalid>(parseXrLaunchExtras(emptyMap()))
        assertIs<XrLaunchParseResult.Invalid>(parseXrLaunchExtras(mapOf("url" to "   ")))
        assertIs<XrLaunchParseResult.Invalid>(parseXrLaunchExtras(mapOf("url" to "no-scheme/file.mp4")))
    }

    @Test
    fun `defaults give a launch in the player last chosen, titled after the file`() {
        val r = valid("url" to "http://127.0.0.1:8765/2d/ref_1080p_h264_sdr_30fps.mp4").request
        assertNull(r.mode)
        assertNull(r.startMode)
        assertEquals("ref_1080p_h264_sdr_30fps.mp4", r.title)
        assertNull(r.engine)
        assertNull(r.startMs)
        assertTrue(r.headers.isEmpty())
    }

    @Test
    fun `all extras are parsed`() {
        val v = valid(
            "url" to "http://127.0.0.1:8765/3d/x.mkv",
            "title" to "HSBS",
            "mode" to "immersive",
            "engine" to "MPV",
            "layout" to "SBS_HALF",
            "projection" to "FLAT",
            "headers" to "Authorization: Bearer a:b|X-Test: 1",
            "startMs" to 5000 // Int extra (am start --ei)
        )
        assertTrue(v.warnings.isEmpty())
        assertEquals(
            XrLaunchRequest(
                url = "http://127.0.0.1:8765/3d/x.mkv",
                title = "HSBS",
                mode = XrLaunchMode.IMMERSIVE,
                engine = XrLaunchEngine.MPV,
                layout = "SBS_HALF",
                projection = "FLAT",
                headers = mapOf("Authorization" to "Bearer a:b", "X-Test" to "1"),
                startMs = 5000L
            ),
            v.request
        )
    }

    @Test
    fun `an explicit mode decides where the film opens`() {
        assertEquals(XrStartMode.Mode.WINDOW, valid("url" to "http://h/x.mp4", "mode" to "2d").request.startMode)
        assertEquals(XrStartMode.Mode.THEATER, valid("url" to "http://h/x.mp4", "mode" to "immersive").request.startMode)
    }

    @Test
    fun `unknown mode engine and startMs produce warnings and safe fallbacks`() {
        val v = valid("url" to "http://h/x.mp4", "mode" to "vr", "engine" to "vlc", "startMs" to "soon")
        assertEquals(3, v.warnings.size)
        assertNull(v.request.mode)
        assertNull(v.request.engine)
        assertNull(v.request.startMs)
    }

    @Test
    fun `file name ignores query fragment and trailing slash`() {
        assertEquals("a.mkv", fileNameOf("http://h/p/a.mkv?token=1#t=5"))
        assertEquals("dir", fileNameOf("http://h/dir/"))
        assertEquals("http://h", fileNameOf("http://h"))
    }

    @Test
    fun `headers skip malformed pairs`() {
        assertEquals(mapOf("A" to "b"), parseHeaders("A: b|junk|: x"))
        assertTrue(parseHeaders(null).isEmpty())
    }

    @Test
    fun `plan opens the player route with the raw url and no resume`() {
        val url = "http://127.0.0.1:8765/2d/ref 1080p.mp4"
        val plan = valid("url" to url, "title" to "Ref 1080p").request.toPlan(launchStartedAtMs = 42L)
        assertTrue(plan.route.startsWith("player/${enc(url)}/${enc("Ref 1080p")}?"), plan.route)
        assertTrue("startFromBeginning=true" in plan.route)
        assertTrue("launchStartedAtMs=42" in plan.route)
        assertTrue("filename=${enc("ref 1080p.mp4")}" in plan.route)
        assertTrue("headers=&" in plan.route)
        assertNull(plan.engine)
        assertTrue(plan.notes.isEmpty())
    }

    @Test
    fun `engine maps to the player setting`() {
        fun engineOf(e: String) = valid("url" to "http://h/x.mp4", "engine" to e).request.toPlan(1L).engine
        assertEquals(InternalPlayerEngine.EXOPLAYER, engineOf("exo"))
        assertEquals(InternalPlayerEngine.MVP_PLAYER, engineOf("mpv"))
        assertEquals(InternalPlayerEngine.AUTO, engineOf("auto"))
    }

    @Test
    fun `overrides are passed through as notes only (immersive is acted on by the launcher)`() {
        val plan = valid(
            "url" to "http://h/x.mp4", "mode" to "immersive", "layout" to "SBS_HALF", "projection" to "ERP_180", "startMs" to "10"
        ).request.toPlan(1L)
        assertEquals(3, plan.notes.size)
        assertTrue(plan.route.startsWith("player/"))
    }

    @Test
    fun `manifest parsing resolves urls and flags missing items`() {
        val json = """{"version":1,"missing":1,"items":[
            {"id":"a","title":"A","path":"2d/a.mp4","group":"2d","url":"/2d/a.mp4","size":10,
             "expect":{"layout":"MONO","projection":"FLAT","hdr":"SDR","audio":"STEREO","source":"default"}},
            {"id":"b","title":"B","path":"3d/b.mkv","group":"3d","missing":true,
             "expect":{"layout":"MONO","projection":"FLAT","hdr":"HDR10","source":"default"},"truth":{"layout":"SBS_HALF","stereo":"LR"}}]}"""
        val m = parseTestManifest(json, "http://127.0.0.1:8765/")
        assertEquals(listOf("2d", "3d"), m.groups.map { it.first })
        val a = m.items[0]
        assertEquals("http://127.0.0.1:8765/2d/a.mp4", a.url)
        assertEquals("MONO / FLAT (default)", a.format)
        val b = m.items[1]
        assertTrue(b.missing)
        assertEquals("MONO / FLAT / HDR10 (default)", b.format)
        assertEquals("SBS_HALF, LR", b.truth)
    }

    // HF19: which window a test launch goes to.
    private val isWindow: (String) -> Boolean = { it.startsWith("window.") }

    @Test
    fun `the library's own task comes first and gives its root window`() {
        val tasks = listOf(
            XrAppTask(taskId = 3, baseActivity = "window.Old", topActivity = "window.Old"),
            XrAppTask(taskId = 7, baseActivity = "window.Icon", topActivity = "TestLibrary")
        )
        assertEquals("window.Icon", pickRunningWindow(tasks, 7, isWindow))
    }

    @Test
    fun `a library in a task of its own finds the window of another task`() {
        val tasks = listOf(
            XrAppTask(taskId = 9, baseActivity = "TestLibrary", topActivity = "TestLibrary"),
            XrAppTask(taskId = 5, baseActivity = "Theater", topActivity = "Theater"),
            XrAppTask(taskId = 4, baseActivity = "window.Icon", topActivity = "window.Icon")
        )
        assertEquals("window.Icon", pickRunningWindow(tasks, 9, isWindow))
        assertEquals("window.Icon", pickRunningWindow(tasks, null, isWindow))
    }

    @Test
    fun `a window above a non-window root is used, and no window gives null`() {
        assertEquals("window.Main", pickRunningWindow(listOf(XrAppTask(1, "TestLibrary", "window.Main")), 1, isWindow))
        assertNull(pickRunningWindow(listOf(XrAppTask(1, "TestLibrary", "TestLibrary"), XrAppTask(2, null, null)), 1, isWindow))
    }
}
