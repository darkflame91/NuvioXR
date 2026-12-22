package com.nuvio.tv.xr.disc

import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.TestUdfImage
import com.nuvio.xr.bitstream.disc.UdfFileStream
import com.nuvio.xr.bitstream.disc.UdfImage
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test

class IsoTitleTest {
    private val minute = 45_000L * 60

    private fun mpls(vararg items: Pair<String, Long>): ByteArray {
        fun u32(v: Long) = ByteArray(4) { (v shr (24 - 8 * it)).toByte() }
        val body = items.fold(ByteArray(0)) { all, (clip, ticks) -> all + byteArrayOf(0, 20) + "${clip}M2TS".toByteArray() + byteArrayOf(0, 1, 0) + u32(0) + u32(ticks) }
        return "MPLS0200".toByteArray() + u32(40) + ByteArray(28) + u32(6L + body.size) + byteArrayOf(0, 0, 0, items.size.toByte(), 0, 0) + body
    }

    /** 192-byte packets with their sync bytes, or as AACS leaves them. */
    private fun clip(length: Long, encrypted: Boolean = false) = TestUdfImage.Data(length) { at, into ->
        for (i in into.indices) {
            val p = at + i
            val readable = !encrypted || p % 6144 < 16
            into[i] = if (readable && p % 192 == 4L) 0x47 else TestUdfImage.byteAt(p).let { if (it == 0x47.toByte()) 0 else it }
        }
    }

    private fun disc(encrypted: Boolean = false) = TestUdfImage()
        .file("BDMV/PLAYLIST/00000.mpls", mpls(*Array(40) { "00009" to 10 * minute })) // A menu loop.
        .file("BDMV/PLAYLIST/00001.mpls", mpls("00001" to 100 * minute, "00002" to 20 * minute))
        .file("BDMV/PLAYLIST/00002.mpls", mpls("00001" to 100 * minute, "00777" to 200 * minute)) // A decoy.
        .file("BDMV/PLAYLIST/00003.mpls", ByteArray(500) { -1 })
        .file("BDMV/PLAYLIST/00004.mpls", mpls("00001" to 1).also { "MPLS0200".toByteArray().copyInto(it); it[8] = 0x7F; for (i in 9..11) it[i] = -1 })
        .file("BDMV/CLIPINF/00001.clpi", ByteArray(5000))
        .file("BDMV/CLIPINF/00002.clpi", ByteArray(5000))
        .file("BDMV/STREAM/00001.m2ts", clip(20L shl 30, encrypted), extentBlocks = 300_000, gapBlocks = 1)
        .file("BDMV/STREAM/00002.m2ts", clip(3L shl 30, encrypted))
        .file("BDMV/STREAM/00009.m2ts", clip(10_000_000))

    private fun find(test: TestUdfImage, opener: TestUdfImage.Opener = test.build().opener(), cache: BlockCache = BlockCache(opener)): IsoTitle {
        cache.readHead(1 shl 20) { true }
        return IsoTitleFinder.find(UdfImage.open(cache), cache, opener)
    }

    @Test
    fun `the main title is the longest playlist the disc has all clips of`() {
        val title = find(disc())
        assertEquals("00001.mpls", title.playlist)
        assertEquals(listOf("00001.m2ts", "00002.m2ts"), title.clips.map { it.fileName })
        assertEquals(listOf(100 * 60_000L, 20 * 60_000L), title.clips.map { it.durationMs })
    }

    @Test
    fun `opening a disc takes three requests, and the first clip then starts without one`() {
        val test = disc().build()
        val opener = test.opener()
        val cache = BlockCache(opener)
        find(test, opener, cache)
        assertEquals(3, opener.requests.size, opener.requests.toString()) // Head, small files, start of the first clip.

        val image = UdfImage.open(cache)
        val head = ByteArray(500_000)
        UdfFileStream(image.file("BDMV/STREAM/00001.m2ts")!!, cache, opener, 0, Long.MAX_VALUE).use { it.read(head, 0, head.size) }
        for (clip in listOf("00001", "00002")) image.readBytes(image.file("BDMV/CLIPINF/$clip.clpi")!!, 1 shl 20)
        assertEquals(3, opener.requests.size)
    }

    @Test
    fun `encrypted discs and discs without films are refused`() {
        assertEquals(IsoRefusal.ENCRYPTED, assertFailsWith<IsoRefusedException> { find(disc(encrypted = true)) }.refusal)
        val dvd = TestUdfImage(metadataPartition = false).file("VIDEO_TS/VTS_01_1.VOB", ByteArray(5000))
        assertEquals(IsoRefusal.NOT_BLURAY, assertFailsWith<IsoRefusedException> { find(dvd) }.refusal)
        val menu = TestUdfImage().file("BDMV/PLAYLIST/00000.mpls", mpls(*Array(9) { "00009" to minute })).file("BDMV/STREAM/00009.m2ts", clip(100_000))
        assertEquals(IsoRefusal.NOT_BLURAY, assertFailsWith<IsoRefusedException> { find(menu) }.refusal)
        val junk = TestUdfImage().file("BDMV/PLAYLIST/00000.mpls", mpls("00001" to minute)).file("BDMV/STREAM/00001.m2ts", ByteArray(100_000))
        assertEquals(IsoRefusal.UNREADABLE, assertFailsWith<IsoRefusedException> { find(junk) }.refusal)
    }

    @Test
    fun `names of disc images`() {
        for (name in listOf("Film.iso", "https://host/d/abc/Film%202010.ISO?token=1", "https://host/get?file=Film.iso&x=1", "attachment; filename=\"Film.iso\"", "http://h/Film.iso/")) assertTrue(isDiscImageName(name), name)
        for (name in listOf("Film.mkv", "https://host/iso/film.mp4", "Film.iso.mkv", "film.isolated", "https://x.isover.com/a", "")) assertFalse(isDiscImageName(name), name)
    }

    @Test
    fun `content ranges`() {
        assertEquals(1000L to 5000L, ContentRange.parse("bytes 1000-1999/5000")!!.let { it.start to it.total })
        assertEquals(-1L, ContentRange.parse("bytes 0-1/*")!!.total)
        for (bad in listOf(null, "", "bytes */5000", "bytes 0-1", "bytes 99999999999999999999-1/2")) assertNull(ContentRange.parse(bad))
    }

    // --- Hooks ---

    private class Images : XrDiscHooks.DiscImages {
        val probed = ArrayList<String>()
        val title = RemoteLayout.Playlist("t", listOf("nuvioiso://d1/a"))
        override fun isImageName(name: String) = isDiscImageName(name)
        override suspend fun probe(url: String, headers: Map<String, String>) = title.also { probed += url }
        override fun belongsTo(layout: RemoteLayout, url: String) = if (layout === title) url == "http://h/1" else null
        override fun wrap(upstream: androidx.media3.datasource.DataSource.Factory) = upstream
    }

    @After
    fun reset() { XrDiscHooks.images = null }

    @Test
    fun `only named images are read before a start`() = runBlocking {
        val images = Images().also { XrDiscHooks.images = it }
        suspend fun start(url: String, name: String? = null, headers: Map<String, String> = emptyMap(), current: RemoteLayout? = null) =
            XrDiscHooks.beforeStart(url, emptyMap(), name, headers, current)
        assertNull(start("http://h/1", "Film.mkv"))
        assertEquals(RemoteLayout.BdavClip, start("http://h/film.iso", current = RemoteLayout.BdavClip))
        assertEquals(images.title, start("http://h/1", current = images.title))
        assertTrue(images.probed.isEmpty())
        assertEquals(images.title, start("http://h/1", "Film.iso"))
        assertEquals(images.title, start("http://h/1", headers = mapOf("content-disposition" to "attachment; filename=Film.iso")))
        // The link was refreshed: the title of the old address is read again from the new one.
        assertEquals(images.title, start("http://h/2", current = images.title))
        assertEquals(listOf("http://h/1", "http://h/1", "http://h/2"), images.probed)
    }
}
