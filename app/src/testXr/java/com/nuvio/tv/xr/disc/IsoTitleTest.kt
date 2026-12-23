package com.nuvio.tv.xr.disc

import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.TestClip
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

    private fun h264(type: Int, pid: Int, mb: Int) = TestClip.m2ts(pid, type, List(4) { TestClip.Unit(it * 3753L, ByteArray(50_000)) }).let { head ->
        val junk = clip(mb * 1_920_000L)
        TestUdfImage.Data(junk.length) { at, into -> junk.read(at, into); for (i in into.indices) if (at + i < head.size) into[i] = head[(at + i).toInt()] }
    }

    @Test
    fun `a 3D playlist is preferred when it is the film, and names the second views`() {
        val views = TestUdfImage()
            .file("BDMV/PLAYLIST/00001.mpls", mpls("00001" to 100 * minute, "00003" to 21 * minute))
            .file("BDMV/PLAYLIST/00002.mpls", TestClip.mpls(listOf("00001" to 100 * minute, "00003" to 20 * minute), mapOf(0 to "00002", 1 to "00004"), baseIsRight = true))
        for (id in 1..4) views.file("BDMV/STREAM/0000$id.m2ts", h264(if (id % 2 == 1) 0x1B else 0x20, 0x1010 + 2 - id % 2, 20))
        val title = find(views)
        assertEquals("00002.mpls", title.playlist)
        assertEquals(listOf("00002.m2ts", "00004.m2ts"), title.clips.map { it.dependent })
        assertTrue(title.baseIsRight)

        val extra = TestUdfImage()
            .file("BDMV/PLAYLIST/00001.mpls", mpls("00001" to 100 * minute))
            .file("BDMV/PLAYLIST/00002.mpls", TestClip.mpls(listOf("00003" to 5 * minute), mapOf(0 to "00004")))
        for (id in listOf(1, 3, 4)) extra.file("BDMV/STREAM/0000$id.m2ts", h264(if (id % 2 == 1) 0x1B else 0x20, 0x1010 + 2 - id % 2, 20))
        assertEquals(listOf<String?>(null), find(extra).also { assertEquals("00001.mpls", it.playlist) }.clips.map { it.dependent })
    }

    @Test
    fun `finds the second view of a disc whose playlist does not name it`() {
        fun disc(secondType: Int, secondMb: Int, listed: Boolean) = TestUdfImage(metadataPartition = false, revision = 0x0201)
            .file("BDMV/STREAM/00001.m2ts", h264(secondType, 0x1012, secondMb))
            .file("BDMV/STREAM/00000.m2ts", h264(0x1B, 0x1011, 20))
            .file("BDMV/PLAYLIST/00000.mpls", if (listed) mpls("00000" to 90 * minute, "00001" to minute) else mpls("00000" to 90 * minute))
        assertEquals("00001.m2ts", find(disc(0x20, 12, false)).clips.single().dependent)
        assertNull(find(disc(0x1B, 12, false)).clips.single().dependent) // An extra.
        assertNull(find(disc(0x20, 21, false)).clips.single().dependent)
        assertTrue(find(disc(0x20, 12, true)).clips.all { it.dependent == null })
    }

    /** No CLIPINF, index.bdmv or BACKUP, one playlist, the film first on the disc and in pieces. */
    @Test
    fun `a minimal disc from an authoring tool plays`() {
        val test = TestUdfImage(metadataPartition = false, revision = 0x0102, bridge = true)
            .file("BDMV/STREAM/00000.m2ts", clip(8L shl 30), extentBlocks = 1000, gapBlocks = 3)
            .file("BDMV/PLAYLIST/00000.mpls", mpls("00000" to 90 * minute))
        val title = find(test)
        assertEquals("00000.m2ts", title.clips.single().fileName)
        assertNull(title.clips.single().dependent)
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
        override suspend fun probe(url: String, headers: Map<String, String>, named: Boolean) = title.also { probed += url }
        override fun watch(upstream: androidx.media3.datasource.DataSource.Factory, url: String, promisedSize: Long?) = upstream
        override fun belongsTo(layout: RemoteLayout, url: String) = if (layout === title) url == "http://h/1" else null
        override fun wrap(upstream: androidx.media3.datasource.DataSource.Factory) = upstream
        override fun clipStereo(uri: android.net.Uri, sources: androidx.media3.datasource.DataSource.Factory) = error("not here")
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

    @Test
    fun `an image is picked from a release without a video file`() {
        fun pick(vararg files: Pair<String, Long>, names: List<String?> = emptyList(), episode: Boolean = false) =
            XrDiscHooks.pickImage(files.toList(), names, episode, { it.first }, { it.second })?.first
        assertNull(pick("Film.iso" to 1L)) // Without the xr hooks.
        XrDiscHooks.images = Images()
        assertEquals("Film/Film.ISO", pick("Film/readme.txt" to 9L, "Film/Film.ISO" to 1L, names = listOf("Other name")))
        assertEquals("a/Two.iso", pick("a/One.iso" to 9L, "a/Two.iso" to 1L, names = listOf(null, "Two")))
        assertEquals("One.iso", pick("One.iso" to 9L, "Two.iso" to 1L))
        assertNull(pick("One.iso" to 9L, "Two.iso" to 1L, episode = true))
        assertNull(pick("Film.isolated.txt" to 9L, "iso" to 9L))
    }
}
