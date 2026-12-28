package com.nuvio.tv.xr.disc

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Against a server that behaves like an addon with a debrid account: every address lookup counts, links expire. */
class ImageRequestsTest {
    private val image = ByteArray(300_000) { (it * 31 + it / 251).toByte() }
    private val notice = ByteArray(5_000) { 7 }

    private inner class Provider : Dispatcher() {
        var lookups = 0
        var direct = 0
        var maxLookups = Int.MAX_VALUE
        var usesPerLink = Int.MAX_VALUE
        var closedRangeStatus = 206
        var ranges = true
        var busy = 0
        val agents = HashSet<String?>()
        private var link = 0
        private var used = 0

        fun expire() { link++ }

        override fun dispatch(request: RecordedRequest): MockResponse {
            agents += request.getHeader("User-Agent")
            val path = request.path.orEmpty()
            if (path.startsWith("/resolve/")) {
                if (busy > 0) return MockResponse().setResponseCode(429).setHeader("Retry-After", "3").also { busy-- }
                if (request.method != "GET" || ++lookups > maxLookups) return redirect("/videos/limits_exceeded_v2.mp4")
                if (usesPerLink != Int.MAX_VALUE) expire()
                used = 0
                return redirect("/dl/$link/film.iso")
            }
            if (path.startsWith("/videos/")) return file(notice, request, "video/mp4")
            direct++
            if (path != "/dl/$link/film.iso" || ++used > usesPerLink) return MockResponse().setResponseCode(410)
            return file(image, request, "application/octet-stream")
        }

        private fun redirect(to: String) = MockResponse().setResponseCode(302).setHeader("Location", to)

        private fun file(data: ByteArray, request: RecordedRequest, type: String): MockResponse {
            val range = Regex("bytes=(\\d+)-(\\d*)").matchEntire(request.getHeader("Range").orEmpty())
            val response = MockResponse().setHeader("Content-Type", type)
            if (range == null || !ranges) return response.setBody(Buffer().write(data))
            val (from, to) = range.destructured
            if (to.isNotEmpty() && closedRangeStatus != 206) return MockResponse().setResponseCode(closedRangeStatus)
            val end = minOf(to.toIntOrNull() ?: Int.MAX_VALUE, data.size - 1)
            if (from.toInt() > end) return MockResponse().setResponseCode(416)
            return response.setResponseCode(206).setHeader("Content-Range", "bytes $from-$end/${data.size}")
                .setBody(Buffer().write(data, from.toInt(), end - from.toInt() + 1))
        }
    }

    private val server = MockWebServer()
    private val provider = Provider()
    private val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
    private val pauses = ArrayList<Long>()
    private val log = ArrayList<String>()
    private lateinit var address: ImageAddress

    private val transport = RangeTransport { url, offset, length ->
        val range = "bytes=$offset-${if (length < 0) "" else offset + length - 1}"
        val response = client.newCall(Request.Builder().url(url).header("Range", range).header("User-Agent", "player").build()).execute()
        if (!response.isSuccessful) throw HttpStatusException(response.code, response.header("Retry-After")).also { response.close() }
        RangeAnswer(
            response.request.url.toString(), response.code, response.header("Content-Range"), response.header("Content-Type"),
            response.header("Content-Length")!!.toLong(), response.body!!.byteStream()
        )
    }

    @Before
    fun start() {
        server.dispatcher = provider
        server.start()
        address = ImageAddress(server.url("/resolve/account/film.iso").toString())
    }

    @After
    fun stop() = server.shutdown()

    private fun read(offset: Int, length: Int, address: ImageAddress = this.address) {
        val bytes = ImageRequests(address, transport, log::add, pauses::add).open(offset.toLong(), length.toLong()).use { it.readBytes() }
        assertContentEquals(image.copyOfRange(offset, offset + length), bytes)
    }

    private val offsets = listOf(0, 100_000, 5_000, 250_000, 60_000, 299_000)

    @Test
    fun `asking the addon for every range gets a notice, keeping the link does not`() {
        provider.maxLookups = 3
        // Without a shared address each request starts at the addon's address.
        offsets.take(3).forEach { read(it, 1000, ImageAddress(address.original)) }
        val known = ImageAddress(address.original).apply { imageSize = image.size.toLong() }
        assertFailsWith<ImageReplacedException> { read(offsets[3], 1000, known) } // Past the end of the notice.
        assertFailsWith<ImageReplacedException> { read(0, 1000, known) }

        provider.lookups = 0
        provider.direct = 0
        offsets.forEach { read(it, 1000) }
        assertEquals(1, provider.lookups)
        assertEquals(offsets.size, provider.direct)
        assertEquals(image.size.toLong(), address.imageSize)
        assertEquals(setOf<String?>("player"), provider.agents)
    }

    @Test
    fun `an expired link is looked up again once`() {
        read(0, 1000)
        read(1000, 1000)
        provider.expire()
        read(2000, 1000)
        read(3000, 1000)
        assertEquals(2, provider.lookups)
    }

    @Test
    fun `links that work once are not kept`() {
        provider.usesPerLink = 1
        offsets.forEach { read(it, 1000) }
        assertEquals(offsets.size, provider.lookups)
        assertEquals(offsets.size + 1, provider.direct) // The one attempt to use a link again.
    }

    @Test
    fun `a seek that interrupts a request keeps the link, a timeout does not`() {
        read(0, 1000)
        fun failWith(cause: IOException) {
            // Media3 wraps what went wrong.
            assertFailsWith<IOException> { ImageRequests(address, { _, _, _ -> throw IOException(cause) }).open(1000, 1000) }
        }
        failWith(java.io.InterruptedIOException())
        read(1000, 1000)
        assertEquals(1, provider.lookups)
        failWith(java.net.SocketTimeoutException())
        read(2000, 1000)
        assertEquals(2, provider.lookups)
    }

    @Test
    fun `a notice in the middle of the film is not taken for the film`() {
        read(0, 1000)
        provider.maxLookups = 1
        provider.expire()
        for (at in listOf(1000, 200_000)) assertFailsWith<ImageReplacedException> { read(at, 1000) }
        assertTrue(address.supportsRanges)
        provider.maxLookups = 10
        read(1000, 1000)
    }

    @Test
    fun `waits as the server asks, but not forever`() {
        provider.busy = 2
        read(0, 1000)
        assertEquals(listOf(3000L, 3000L), pauses)
        provider.busy = 3
        assertEquals(429, assertFailsWith<HttpStatusException> { read(0, 1000, ImageAddress(address.original)) }.status)
        assertEquals(2_000L to 5_000L, ImageRequests.waitMs(null, 0) to ImageRequests.waitMs("soon", 1))
        assertEquals(15_000L, ImageRequests.waitMs("3600", 0))
    }

    @Test
    fun `asks without an end when the server refuses one`() {
        provider.closedRangeStatus = 400
        offsets.forEach { read(it, 1000) }
        assertTrue(address.openEnded)
        assertEquals(1, provider.lookups - 1) // The refused request, and the one that follows it.
    }

    @Test
    fun `a server without ranges is found out by the first request`() {
        provider.ranges = false
        ImageRequests(address, transport).open(0, 1000).close()
        assertFalse(address.supportsRanges)
        val before = provider.direct
        assertFailsWith<IOException> { read(1000, 1000) }
        assertEquals(before, provider.direct)
    }

    @Test
    fun `the log names no address`() {
        provider.expire()
        offsets.forEach { read(it, 1000) }
        assertEquals(offsets.size, log.size)
        assertTrue(log.none { "resolve" in it || "film" in it || server.hostName in it || "://" in it }, log.first())
        assertEquals(hostTag("https://Host.example:80/a?b"), hostTag("http://user@host.example:80"))
        assertEquals("none", hostTag(null))
        // A guessed host cannot be confirmed: the tag is not the plain hash of the name.
        val plain = MessageDigest.getInstance("SHA-256").digest("host.example".toByteArray())
        assertNotEquals(plain.take(3).joinToString("") { "%02x".format(it) }, hostTag("https://host.example/a"))
    }

    // --- Notice videos ---

    private val asked = "https://addon.example/resolve/service/key/hash/Film.2018.1080p.BluRay.REMUX/undefined/Film.2018.1080p.BluRay.REMUX"
    private val mb = 1L shl 20

    private fun noticeFor(answered: String, size: Long, type: String? = "video/mp4", promised: Long? = null, asked: String = this.asked) =
        ProviderNotice.of(asked, answered, size, type, promised)

    @Test
    fun `notice videos are recognized by name and size`() {
        val names = mapOf(
            "failed_opening_v3" to ProviderNotice.FAILED, "failed_unexpected_v3" to ProviderNotice.FAILED, "failed_rar_v3" to ProviderNotice.FAILED,
            "download_failed_v3" to ProviderNotice.FAILED, "failed_unavailable_v1" to ProviderNotice.FAILED,
            "downloading_v3" to ProviderNotice.PREPARING, "limits_exceeded_v2" to ProviderNotice.REFUSED,
            "blocked_access_v2" to ProviderNotice.REFUSED, "failed_access_v3" to ProviderNotice.REFUSED
        )
        for ((name, kind) in names) assertEquals(kind, noticeFor("https://addon.example/videos/$name.mp4", 174_313), name)
        assertEquals(ProviderNotice.FAILED, noticeFor("https://x/any.mp4", 3 * mb, promised = 30_000 * mb))
    }

    @Test
    fun `ordinary streams are left alone`() {
        assertNull(noticeFor("https://cdn/dl/Failed.State.2020.1080p.mkv", 5 * mb))
        assertNull(noticeFor("https://cdn/dl/failed_state.mkv", 4_000 * mb))
        assertNull(noticeFor("https://cdn/dl/film.mkv", 9_000 * mb, promised = 9_000 * mb))
        assertNull(noticeFor("https://cdn/dl/clip.mp4", 3 * mb)) // Short, but nobody said otherwise.
        assertNull(noticeFor("https://cdn/dl/clip.mp4", 3 * mb, promised = 3 * mb))
        assertNull(noticeFor("https://cdn/dl/list", 20_000, type = "application/vnd.apple.mpegurl", promised = 9_000 * mb))
        assertNull(noticeFor("https://cdn/dl/list", 20_000, type = "video/mpegurl", promised = 9_000 * mb))
        assertNull(noticeFor("https://cdn/dl/x", -1, promised = 9_000 * mb))
        assertNull(noticeFor("https://home/videos/error_test.mp4", 1 * mb, asked = "https://home/videos/error_test.mp4"))
        assertNull(ProviderNotice.of(asked, null, 1, null, null))
    }

    @Test
    fun `a small video instead of a named image`() {
        val mp4 = byteArrayOf(0, 0, 0, 32) + "ftypisom".toByteArray() + ByteArray(100)
        assertEquals(ProviderNotice.FAILED, ProviderNotice.insteadOfImage("https://x/a.mp4", mp4, 174_313))
        assertEquals(ProviderNotice.PREPARING, ProviderNotice.insteadOfImage("https://x/videos/downloading_v3.mp4", mp4, 118_743))
        assertNull(ProviderNotice.insteadOfImage("https://x/film.iso", mp4, 9_000 * mb)) // A film under a wrong name plays.
        assertNull(ProviderNotice.insteadOfImage("https://x/film.iso", "<html>".toByteArray() + ByteArray(50), 5_000))
        assertNull(ProviderNotice.insteadOfImage("https://x/film.iso", ByteArray(0), 5_000))
    }
}
