package com.nuvio.tv.xr.disc

import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import com.nuvio.tv.ui.screens.player.PlayerChapter
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.TestUdfImage
import com.nuvio.xr.bitstream.disc.UdfImage
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.After
import org.junit.Test

class PlaylistChaptersTest {
    private val second = 45_000L

    private class Item(val clip: String, val inTime: Long, val outTime: Long, val codec: String = "M2TS")

    private class Entry(val item: Int, val time: Long, val type: Int = 1)

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = ByteArray(4) { (v shr (24 - 8 * it)).toByte() }

    private fun mpls(items: List<Item>, marks: List<Entry>): ByteArray {
        val playItems = items.fold(ByteArray(0)) { all, it -> all + u16(20) + "${it.clip}${it.codec}".toByteArray() + byteArrayOf(0, 1, 0) + u32(it.inTime) + u32(it.outTime) }
        val list = u32(6L + playItems.size) + u16(0) + u16(items.size) + u16(0) + playItems
        val entries = marks.fold(ByteArray(0)) { all, m -> all + byteArrayOf(0, m.type.toByte()) + u16(m.item) + u32(m.time) + u16(0xFFFF) + u32(0) }
        val block = u32(2L + entries.size) + u16(marks.size) + entries
        return "MPLS0200".toByteArray() + u32(40) + u32(40L + list.size) + ByteArray(24) + list + block
    }

    private fun starts(data: ByteArray, durationsMs: List<Long>, present: (Int) -> Boolean = { true }) =
        PlaylistChapters.startsMs(PlaylistChapters.parse(data), durationsMs, present)

    @Test
    fun `marks of one play item count from its IN time`() {
        val base = 600 * second
        val data = mpls(listOf(Item("00001", base, base + 100 * second)), listOf(Entry(0, base), Entry(0, base + 30 * second), Entry(0, base + 90 * second)))
        assertEquals(listOf(0L, 30_000L, 90_000L), starts(data, listOf(100_000L)))
    }

    @Test
    fun `marks of later items follow the items before them, sorted and once each`() {
        val items = listOf(Item("00001", 10 * second, 70 * second), Item("00002", 500 * second, 520 * second), Item("00003", 0, 40 * second))
        val marks = listOf(Entry(2, 5 * second), Entry(0, 10 * second), Entry(1, 500 * second), Entry(2, 0), Entry(1, 500 * second), Entry(1, 510 * second))
        val data = mpls(items, marks)
        val durations = listOf(60_000L, 20_000L, 40_000L)
        assertEquals(listOf(0L, 60_000L, 70_000L, 80_000L, 85_000L), starts(data, durations))
        // A clip the disc lacks is not played: its marks go, and the later ones move up.
        assertEquals(listOf(0L, 60_000L, 65_000L), starts(data, durations) { it != 1 })
    }

    @Test
    fun `an item upstream's parser skips is not counted`() {
        val items = listOf(Item("00001", 0, 60 * second, codec = "FMTS"), Item("00002", 0, 60 * second))
        val data = mpls(items, listOf(Entry(0, second), Entry(1, 2 * second)))
        assertEquals(listOf(PlaylistChapters.Mark(0, 2 * second)), PlaylistChapters.parse(data))
    }

    @Test
    fun `link points and marks outside their item are left out`() {
        val data = mpls(
            listOf(Item("00001", 10 * second, 70 * second)),
            listOf(Entry(0, 10 * second), Entry(0, 20 * second, type = 2), Entry(0, 9 * second), Entry(0, 70 * second), Entry(3, 30 * second), Entry(0, 40 * second))
        )
        assertEquals(listOf(0L, 30_000L), starts(data, listOf(60_000L)))
    }

    @Test
    fun `no marks, a cut off block and junk give what is whole`() {
        val items = listOf(Item("00001", 0, 100 * second))
        assertEquals(emptyList(), starts(mpls(items, emptyList()), listOf(100_000L)))
        val data = mpls(items, listOf(Entry(0, 0), Entry(0, 10 * second), Entry(0, 20 * second)))
        assertEquals(listOf(0L, 10_000L), starts(data.copyOf(data.size - 5), listOf(100_000L)))
        assertEquals(listOf(0L), starts(data.copyOf(data.size - 20), listOf(100_000L)))
        val marksAt = data.size - 6 - 3 * 14
        assertEquals(emptyList(), PlaylistChapters.parse(data.copyOf(marksAt + 3)))
        assertEquals(emptyList(), PlaylistChapters.parse(data.copyOf().also { u32(0).copyInto(it, 12) }))
        assertEquals(emptyList(), PlaylistChapters.parse(data.copyOf().also { u32(0xFFFFFFFFL).copyInto(it, 12) }))
        assertEquals(emptyList(), PlaylistChapters.parse(ByteArray(100) { -1 }))
        assertEquals(emptyList(), PlaylistChapters.parse(ByteArray(0)))
    }

    @Test
    fun `each title of a disc has its own chapters`() {
        val minute = 60 * second
        val film = mpls(
            listOf(Item("00001", 0, 60 * minute), Item("00002", 0, 40 * minute)),
            listOf(Entry(0, 0), Entry(0, 20 * minute), Entry(1, 0), Entry(1, 20 * minute))
        )
        val extra = mpls(listOf(Item("00003", 0, 5 * minute)), listOf(Entry(0, 0), Entry(0, 2 * minute)))
        val disc = TestUdfImage().file("BDMV/PLAYLIST/00001.mpls", film).file("BDMV/PLAYLIST/00002.mpls", extra)
        for (id in 1..3) {
            disc.file("BDMV/STREAM/0000$id.m2ts", TestUdfImage.Data(2_000_000L * (4 - id)) { at, into ->
                for (i in into.indices) into[i] = if ((at + i) % 192 == 4L) 0x47 else 0
            })
        }
        val opener = disc.build().opener()
        val cache = BlockCache(opener)
        cache.readHead(1 shl 20) { true }
        val title = IsoTitleFinder.find(UdfImage.open(cache), cache, opener)
        assertEquals(listOf(0L, 20 * 60_000L, 60 * 60_000L, 80 * 60_000L), title.chapterStartsMs)
        assertEquals(
            listOf("00001.mpls" to title.chapterStartsMs, "00002.mpls" to listOf(0L, 120_000L)),
            title.titles.map { it.playlist to it.chapterStartsMs }
        )
    }

    @After
    fun reset() {
        XrDiscHooks.images = null
    }

    @Test
    fun `the player's chapters follow the title, with none for a lone mark or another stream`() {
        val byTitle = mapOf("film" to listOf(0L, 5_000L), "extra" to listOf(0L), "other" to listOf(0L, 7_000L))
        XrDiscHooks.images = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XrDiscHooks.DiscImages::class.java)) { _, method, args ->
            check(method.name == "chapterStartsMs")
            byTitle[(args[0] as RemoteLayout.Playlist).name]
        } as XrDiscHooks.DiscImages

        fun chapters(name: String) = XrDiscHooks.chapters(RemoteLayout.Playlist(name, listOf("x")))
        fun list(vararg starts: Long) = starts.map { PlayerChapter(it, null) }
        assertEquals(list(0, 5_000), chapters("film"))
        assertEquals(emptyList(), chapters("extra"))
        assertEquals(list(0, 7_000), chapters("other"))
        assertNull(chapters("not of a disc"))
        assertNull(XrDiscHooks.chapters(RemoteLayout.BdavClip))
        assertNull(XrDiscHooks.chapters(null))
    }
}
