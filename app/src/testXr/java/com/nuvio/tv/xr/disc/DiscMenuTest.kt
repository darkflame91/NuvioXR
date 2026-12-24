package com.nuvio.tv.xr.disc

import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.TestUdfImage
import com.nuvio.xr.bitstream.disc.UdfImage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class DiscMenuTest {
    private val hdmv = 1
    private val bdj = 2

    private fun u32(v: Int) = ByteArray(4) { (v shr (24 - 8 * it)).toByte() }

    private fun index(firstPlay: Int, topMenu: Int, vararg titles: Int, has3d: Boolean = false): ByteArray {
        fun playback(type: Int) = byteArrayOf((type shl 6).toByte()) + ByteArray(11)
        val body = playback(firstPlay) + playback(topMenu) + byteArrayOf(0, titles.size.toByte()) +
            titles.fold(ByteArray(0)) { all, type -> all + playback(type) }
        val appInfo = u32(34) + byteArrayOf(if (has3d) 0x20 else 0, 0x61) + ByteArray(32)
        return "INDX0200".toByteArray() + u32(40 + appInfo.size) + u32(0) + ByteArray(24) + appInfo + u32(body.size) + body
    }

    private fun clpi(vararg streamTypes: Int): ByteArray {
        val streams = streamTypes.foldIndexed(ByteArray(0)) { i, all, type -> all + byteArrayOf(0x14, i.toByte(), 5, type.toByte()) + "eng ".toByteArray() }
        val program = byteArrayOf(0, 1) + ByteArray(6) + byteArrayOf(streamTypes.size.toByte(), 0) + streams
        return "HDMV0200".toByteArray() + u32(0) + u32(40) + ByteArray(24) + u32(program.size) + program
    }

    private fun disc(index: ByteArray?, clip: ByteArray, bdjo: Int = 0, jars: Int = 0): TestUdfImage {
        val test = TestUdfImage().file("BDMV/CLIPINF/00000.clpi", clip)
        index?.let { test.file("BDMV/index.bdmv", it) }
        repeat(bdjo) { test.file("BDMV/BDJO/0000$it.bdjo", ByteArray(100)) }
        repeat(jars) { test.file("BDMV/JAR/0000$it.jar", ByteArray(100)) }
        return test
    }

    private fun describe(test: TestUdfImage): String? {
        val cache = BlockCache(test.build().opener())
        cache.readHead(1 shl 20) { true }
        val image = UdfImage.open(cache)
        image.list("BDMV/CLIPINF").orEmpty().forEach { image.readBytes(image.file(it), 1 shl 20) } // As opening a disc does.
        return DiscMenu.describe(image, cache)
    }

    @Test
    fun `HDMV with a menu`() = assertEquals(
        "menu=hdmv firstPlay=hdmv top=hdmv titles=2h/0j ig=yes bdjo=0 jar=0 3d=yes",
        describe(disc(index(hdmv, hdmv, hdmv, hdmv, has3d = true), clpi(0x1B, 0x91, 0x81)))
    )

    @Test
    fun `HDMV without a menu, as authoring tools write it`() = assertEquals(
        "menu=none firstPlay=hdmv top=hdmv titles=1h/0j ig=no bdjo=0 jar=0 3d=no",
        describe(disc(index(hdmv, hdmv, hdmv), clpi(0x1B, 0x81, 0x90)))
    )

    @Test
    fun `BD-J`() = assertEquals(
        "menu=bdj firstPlay=hdmv top=bdj titles=1h/2j ig=no bdjo=2 jar=1 3d=no",
        describe(disc(index(hdmv, bdj, bdj, hdmv, bdj), clpi(0x1B), bdjo = 2, jars = 1))
    )

    @Test
    fun `no index and no menu`() = assertEquals(
        "menu=none firstPlay=none top=none titles=0h/0j ig=no bdjo=0 jar=0 3d=no",
        describe(disc(index = null, clip = clpi(0x1B)))
    )

    @Test
    fun `a cut file says nothing`() {
        val whole = index(hdmv, hdmv, hdmv)
        for (length in listOf(0, 20, 44, 90, whole.size - 1)) assertNull(DiscIndex.parse(whole.copyOf(length)), "$length")
        assertNull(describe(disc(whole.copyOf(60), clpi(0x91))))
        val info = clpi(0x1B, 0x91)
        assertTrue(hasInteractiveGraphics(info))
        for (length in 0 until info.size - 8) assertFalse(hasInteractiveGraphics(info.copyOf(length)), "$length")
    }

    @Test
    fun `no more than one request, and unknown what was not at hand`() {
        // Behind the film, so nothing of the menu files comes with the opening.
        val test = TestUdfImage()
            .file("BDMV/STREAM/00000.m2ts", ByteArray(4 shl 20))
            .file("BDMV/index.bdmv", index(hdmv, hdmv))
            .file("BDMV/CLIPINF/00000.clpi", clpi(0x91))
            .build()
        val opener = test.opener()
        val cache = BlockCache(opener, missBlocks = 1)
        cache.readHead(1 shl 20) { true }
        val image = UdfImage.open(cache)
        image.list("BDMV/CLIPINF")
        val before = opener.requests.size
        val line = DiscMenu.describe(image, cache)
        assertTrue(opener.requests.size - before <= 1, opener.requests.toString())
        assertEquals("menu=none firstPlay=hdmv top=hdmv titles=0h/0j ig=? bdjo=0 jar=0 3d=no", line)
    }
}
