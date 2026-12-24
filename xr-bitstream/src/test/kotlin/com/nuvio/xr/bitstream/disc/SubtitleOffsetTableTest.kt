package com.nuvio.xr.bitstream.disc

import com.nuvio.xr.bitstream.disc.TestClip.Subtitle
import com.nuvio.xr.bitstream.h264.OffsetTimeline.PgOffset
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleOffsetTableTest {
    private val items = listOf("00001" to 45_000L, "00003" to 90_000L)
    private val subtitles = listOf(Subtitle(0x1200, 0), Subtitle(0x1201, 5, flags = 4), Subtitle(0x1202, 0xFF, flags = 3), Subtitle(0x1203, 2))
    private val expected = mapOf(0x1200 to PgOffset(0), 0x1201 to PgOffset(5, stereoPair = true), 0x1202 to PgOffset(0xFF), 0x1203 to PgOffset(2))

    @Test
    fun `sequence of each stream in every play item`() {
        val data = TestClip.mpls(items, mapOf(0 to "00002", 1 to "00004"), subtitles = subtitles)
        assertEquals(mapOf(0 to expected, 1 to expected), SubtitleOffsetTable.parse(data))
        // The second views are found next to the table as before.
        assertEquals(mapOf(0 to "00002", 1 to "00004"), StereoPlaylist.parse(data).dependentClips)
    }

    @Test
    fun `angles lie before the streams`() =
        assertEquals(expected, SubtitleOffsetTable.parse(TestClip.mpls(items, mapOf(0 to "00002"), subtitles = subtitles, angles = 3))[1])

    @Test
    fun `no table`() {
        assertEquals(emptyMap(), SubtitleOffsetTable.parse(TestClip.mpls(items)))
        assertEquals(emptyMap(), SubtitleOffsetTable.parse(ByteArray(0)))
    }

    @Test
    fun `damage never throws and never invents a stream`() {
        val data = TestClip.mpls(items, mapOf(0 to "00002"), subtitles = subtitles)
        for (length in data.indices) for (item in SubtitleOffsetTable.parse(data.copyOf(length)).values) assertEquals(expected, item)
        for (at in data.indices) for (value in listOf(0, 0x7F, 0xFF)) SubtitleOffsetTable.parse(data.copyOf().also { it[at] = value.toByte() })
    }
}
