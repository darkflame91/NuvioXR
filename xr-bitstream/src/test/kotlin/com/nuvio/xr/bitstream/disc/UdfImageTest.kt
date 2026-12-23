package com.nuvio.xr.bitstream.disc

import com.nuvio.xr.bitstream.disc.TestUdfImage.Companion.byteAt
import com.nuvio.xr.bitstream.disc.TestUdfImage.Companion.pattern
import java.io.IOException
import java.util.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class UdfImageTest {
    private fun disc(udf250: Boolean = true, pieces: Int? = null) = TestUdfImage(udf250, pieces)
        .file("BDMV/index.bdmv", ByteArray(100) { it.toByte() })
        .file("BDMV/PLAYLIST/00800.mpls", ByteArray(5000) { (it * 3).toByte() })
        .file("BDMV/STREAM/00800.m2ts", pattern(3_000_000))
        .file("BDMV/STREAM/SSIF/00800.ssif", pattern(1000, seed = 5))

    private fun UdfImage.bytes(path: String) = readBytes(assertNotNull(file(path)), 1 shl 24)
    private fun expected(length: Int, seed: Int = 0, from: Long = 0) = ByteArray(length) { byteAt(from + it, seed) }

    @Test
    fun `reads a UDF 2_50 disc through its metadata partition`() = check(UdfImage.open(disc().build().reader()))

    @Test
    fun `reads a metadata file in several pieces`() = check(UdfImage.open(disc(pieces = 11).build().reader()))

    @Test
    fun `reads a UDF 1_02 image without a metadata partition`() = check(UdfImage.open(disc(udf250 = false).build().reader()))

    /** What authoring tools make: any revision, with a metadata partition from 2.50 on or without one, behind ISO 9660. */
    @Test
    fun `reads the volumes that authoring tools write`() {
        fun fill(test: TestUdfImage) = test
            .file("BDMV/index.bdmv", ByteArray(100) { it.toByte() }, inline = true)
            .file("BDMV/STREAM/00800.m2ts", pattern(3_000_000), longDescriptors = false)
            .file("BDMV/STREAM/SSIF/00800.ssif", pattern(1000, seed = 5))
            .file("BDMV/PLAYLIST/00800.mpls", ByteArray(5000) { (it * 3).toByte() })
            .build()
        for (bridge in listOf(false, true)) {
            for (revision in listOf(0x0102, 0x0150, 0x0200, 0x0201, 0x0250, 0x0260)) {
                check(UdfImage.open(fill(TestUdfImage(metadataPartition = false, revision = revision, bridge = bridge)).reader()))
            }
            for (revision in listOf(0x0250, 0x0260)) for (mirror in listOf(true, false)) {
                val test = fill2(TestUdfImage(revision = revision, metadataMirror = mirror, bridge = bridge))
                check(UdfImage.open(test.reader()))
                assertEquals(UdfImage.Kind.UDF, UdfImage.recognize(ByteArray(65536).also { test.read(0, it) }))
                // Damage without a second copy is an error, not a crash.
                if (!mirror) assertFailsWith<IOException> { UdfImage.open(test.apply { patch(metadataFileBlock) { it.fill(0) } }.reader()) }
            }
        }
    }

    private fun fill2(test: TestUdfImage) = test
        .file("BDMV/STREAM/00800.m2ts", pattern(3_000_000), extentBlocks = 1465)
        .file("BDMV/STREAM/SSIF/00800.ssif", pattern(1000, seed = 5))
        .file("BDMV/PLAYLIST/00800.mpls", ByteArray(5000) { (it * 3).toByte() })
        .file("BDMV/index.bdmv", ByteArray(100) { it.toByte() })
        .build()

    @Test
    fun `opens a volume that only has its last anchor`() {
        val test = disc().build().apply { patch(256) { it.fill(0) }; patch(blockCount - 257) { it.fill(0) } }
        check(UdfImage.open(test.reader()))
    }

    @Test
    fun `the interleaved file of a 3D clip is made of its two stream files`() {
        val test = TestUdfImage().interleaved("BDMV/STREAM/1.m2ts", pattern(10 * 2048L * 30), 30, "BDMV/STREAM/2.m2ts", pattern(10 * 2048L * 20, 9), 20, "BDMV/STREAM/SSIF/1.ssif").build()
        val image = UdfImage.open(test.reader())
        val (base, dependent, both) = listOf("1.m2ts", "2.m2ts", "SSIF/1.ssif").map { image.file("BDMV/STREAM/$it")!! }
        assertEquals(1, both.extents.size)
        assertEquals(dependent.extents[0].imageOffset, both.extents[0].imageOffset)
        assertEquals(dependent.extents[0].imageOffset + 20 * 2048, base.extents[0].imageOffset)
        assertContentEquals(expected(10 * 2048 * 30), image.readBytes(base, 1 shl 24))
        assertContentEquals(expected(10 * 2048 * 20, seed = 9), image.readBytes(dependent, 1 shl 24))
    }

    private fun check(image: UdfImage) {
        assertEquals(listOf("PLAYLIST", "STREAM", "index.bdmv"), assertNotNull(image.list("BDMV")).map { it.name }.sorted())
        assertContentEquals(ByteArray(5000) { (it * 3).toByte() }, image.bytes("/bdmv/playlist/00800.MPLS"))
        assertContentEquals(expected(3_000_000), image.bytes("BDMV/STREAM/00800.m2ts"))
        assertContentEquals(expected(1000, seed = 5), image.bytes("BDMV/STREAM/SSIF/00800.ssif"))
        assertEquals(1, image.file("BDMV/STREAM/00800.m2ts")!!.extents.size)
        assertNull(image.file("BDMV/STREAM/00801.m2ts"))
        assertNull(image.list("BDMV/BACKUP"))
        assertNull(image.file("BDMV/STREAM"))
    }

    @Test
    fun `joins the extents of a file over 4 GB and finds positions in it`() {
        val length = (10L shl 30) + 12_345
        val test = TestUdfImage().file("a.m2ts", pattern(length)).build()
        val image = UdfImage.open(test.reader())
        val file = image.file("a.m2ts")!!
        assertEquals(length, file.length)
        assertEquals(listOf(UdfExtent(test.dataBlocks["/a.m2ts"]!! * 2048, length)), file.extents)

        val at = (9L shl 30) + 777
        val out = ByteArray(5000)
        UdfFileStream(file, null, test.opener(), at, Long.MAX_VALUE).use { it.readFully(out) }
        assertContentEquals(expected(5000, from = at), out)
    }

    @Test
    fun `follows thousands of extents through continuation blocks`() {
        for (udf250 in listOf(true, false)) for (long in listOf(true, false)) {
            if (udf250 && !long) continue // Short descriptors would mean the metadata partition.
            val test = TestUdfImage(udf250).file("a", pattern(2048L * 3 * 3000 + 5), extentBlocks = 3, gapBlocks = 2, longDescriptors = long).build()
            val file = UdfImage.open(test.reader()).file("a")!!
            assertEquals(3001, file.extents.size)
            assertEquals(1500, file.extentAt(2048L * 3 * 1500))
            assertEquals(1499, file.extentAt(2048L * 3 * 1500 - 1))
            val out = ByteArray(file.length.toInt())
            UdfFileStream(file, null, test.opener(), 0, Long.MAX_VALUE).use { it.readFully(out) }
            assertContentEquals(expected(out.size), out)
        }
    }

    @Test
    fun `reads inline files, unrecorded extents, empty files and wide names`() {
        val test = TestUdfImage()
            .file("inline.mpls", ByteArray(300) { it.toByte() }, inline = true)
            .file("holes", ByteArray(5 * 4096) { 1 }, extentBlocks = 2, zeroExtentAt = 1)
            .file("empty", ByteArray(0))
            .file("映画", byteArrayOf(9))
            .build()
        val image = UdfImage.open(test.reader())
        assertContentEquals(ByteArray(300) { it.toByte() }, image.bytes("inline.mpls"))
        val holes = ByteArray(5 * 4096) { if (it in 4096 until 8192) 0 else 1 }
        assertContentEquals(holes, image.bytes("holes"))
        val streamed = ByteArray(holes.size)
        UdfFileStream(image.file("holes")!!, null, test.opener(), 0, Long.MAX_VALUE).use { it.readFully(streamed) }
        assertContentEquals(holes, streamed)
        assertEquals(0, image.file("empty")!!.length)
        assertContentEquals(byteArrayOf(9), image.bytes("映画"))
    }

    @Test
    fun `falls back to the second anchor, volume descriptors and metadata file`() {
        disc().build().apply { patch(256) { it.fill(0) } }.let { check(UdfImage.open(it.reader())) }
        disc().build().apply { for (b in 32L..36L) patch(b) { it.fill(0) } }.let { check(UdfImage.open(it.reader())) }
        disc().build().apply { patch(metadataFileBlock) { it.fill(0) } }.let { check(UdfImage.open(it.reader())) }
    }

    @Test
    fun `recognizes disc images from their first blocks`() {
        fun head(test: TestUdfImage) = ByteArray(65536).also { test.build().read(0, it) }
        assertEquals(UdfImage.Kind.UDF, UdfImage.recognize(head(disc())))
        assertEquals(UdfImage.Kind.UDF, UdfImage.recognize(head(disc(udf250 = false))))
        assertEquals(UdfImage.Kind.NONE, UdfImage.recognize(ByteArray(65536)))
        assertEquals(UdfImage.Kind.NONE, UdfImage.recognize(ByteArray(10)))
        val iso9660 = ByteArray(65536).also { "CD001".toByteArray().copyInto(it, 32769); "CD001".toByteArray().copyInto(it, 34817) }
        assertEquals(UdfImage.Kind.ISO9660, UdfImage.recognize(iso9660))
        // DVD images have both; UDF wins.
        "BEA01".toByteArray().copyInto(iso9660, 36865); "NSR02".toByteArray().copyInto(iso9660, 38913)
        assertEquals(UdfImage.Kind.UDF, UdfImage.recognize(iso9660))
    }

    // --- Damaged and hostile images ---

    private fun assertDamaged(test: TestUdfImage, path: String = "BDMV/STREAM/00800.m2ts") {
        val e = assertFailsWith<UdfException> { UdfImage.open(test.reader()).let { it.bytes(path) } }
        assertEquals(UdfException.Reason.DAMAGED, e.reason)
    }

    private fun entryOf(test: TestUdfImage, path: String) = test.metadataImageBlock(test.entryBlocks[path]!!)
    private fun ByteArray.u32(at: Int, v: Long) { for (i in 0..3) this[at + i] = (v shr (8 * i)).toByte() }

    @Test
    fun `refuses lengths and positions outside the image`() {
        val stream = "/BDMV/STREAM/00800.m2ts"
        // File length far beyond its extents, negative, attribute area and descriptors past the block.
        for (change in listOf<(ByteArray) -> Unit>(
            { it.u32(60, 0x10) }, { it.u32(60, 0xFFFFFFFF) }, { it.u32(208, 0xFFFFFFFF) }, { it.u32(212, 0xFFFFFFF0) },
            { it.u32(216 + 4, 0xFFFFFFF0) }, { it[216 + 8] = 7 },
        )) assertDamaged(disc().build().apply { patch(entryOf(this, stream), change = change) })
        assertDamaged(disc().build().apply { cut(blockCount - 1000) })
        assertDamaged(disc().build().apply { patch(256) { it.fill(0) }; cut(300) })
    }

    @Test
    fun `refuses loops`() {
        // An allocation extent that continues in itself.
        val test = TestUdfImage().file("a", pattern(2048L * 400), extentBlocks = 1, gapBlocks = 1).build()
        val entry = test.block(entryOf(test, "/a"))
        val count = (entry[212].toInt() and 0xFF or (entry[213].toInt() and 0xFF shl 8)) / 16
        val continuation = entry[216 + (count - 1) * 16 + 4].toLong() and 0xFF
        test.patch(test.metadataImageBlock(continuation)) {
            it.u32(20, 16); it.u32(24, 2048L or (3L shl 30)); it.u32(28, continuation); it[32] = 1
        }
        assertDamaged(test, "a")
        // A directory that contains itself is only ever followed as deep as a path goes.
        val loop = disc().build()
        loop.patch(entryOf(loop, "/BDMV/STREAM")) { stream -> loop.block(entryOf(loop, "/BDMV")).copyInto(stream) }
        assertNull(UdfImage.open(loop.reader()).list("BDMV/" + "STREAM/".repeat(50)))
        // Volume descriptor pointers in a circle.
        val volume = disc().build()
        for (at in listOf(32L, 48L)) volume.patch(at) { it.fill(0); it[0] = 3; it.u32(20, 32768); it.u32(24, at) }
        assertDamaged(volume)
    }

    @Test
    fun `never fails with anything but an IOException on random damage`() {
        val random = Random(1)
        var opened = 0
        repeat(3000) {
            val test = TestUdfImage(metadataPartition = it % 3 != 0, metadataPieceBlocks = if (it % 2 == 0) 11 else null)
                .file("BDMV/a", pattern(2048L * 200), extentBlocks = 1, gapBlocks = 1).file("b", ByteArray(50), inline = true).build()
            val targets = listOf(256L, 33L, 34L, 35L, test.metadataFileBlock) + (0L until 14L).map(test::metadataImageBlock)
            repeat(1 + random.nextInt(3)) {
                val target = targets[random.nextInt(targets.size)]
                test.patch(target) { block ->
                    repeat(1 + random.nextInt(4)) {
                        val at = if (random.nextBoolean()) random.nextInt(500) else 16 + random.nextInt(240)
                        block[at] = if (random.nextBoolean()) -1 else random.nextInt().toByte()
                    }
                }
            }
            try {
                val image = UdfImage.open(test.reader())
                for (path in listOf("BDMV/a", "b")) image.file(path)?.let { file -> image.readBytes(file, 1 shl 20) }
                opened++
            } catch (_: IOException) {
            }
        }
        assertTrue(opened in 1 until 3000)
    }

    // --- Requests ---

    @Test
    fun `opening a disc and its small files takes few requests`() {
        val test = TestUdfImage()
        for (i in 0 until 300) test.file("BDMV/PLAYLIST/%05d.mpls".format(i), pattern(3000, i))
        test.file("BDMV/STREAM/00800.m2ts", pattern(20L shl 30)).build()
        val opener = test.opener()
        val cache = BlockCache(opener)
        assertTrue(cache.readHead(1 shl 20) { UdfImage.recognize(it) == UdfImage.Kind.UDF })
        assertEquals(1, opener.requests.size)
        val image = UdfImage.open(cache)
        val files = image.list("BDMV/PLAYLIST")!!.map(image::file)
        cache.prefetch(files.flatMap { f -> f.extents.map { it.imageOffset to it.length } })
        files.forEachIndexed { i, file -> assertContentEquals(expected(3000, seed = i), image.readBytes(file, 10_000)) }
        // The head, at most one more for the directories, one for all playlists.
        assertTrue(opener.requests.size <= 3, opener.requests.toString())
    }

    @Test
    fun `probing something else reads one block`() {
        val opener = object : RangeOpener {
            var read = 0L
            override val imageSize = 1L shl 30
            override fun open(offset: Long, length: Long) = object : java.io.InputStream() {
                override fun read() = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int = len.also { read += it }
            }
        }
        assertFalse(BlockCache(opener).readHead(1 shl 20) { UdfImage.recognize(it) != UdfImage.Kind.NONE })
        assertEquals(128L * 1024, opener.read)
    }

    @Test
    fun `a file shorter than a block is seen whole, one that breaks off is an error`() {
        fun opener(sent: Int) = object : RangeOpener {
            override var imageSize = -1L // Told by the first answer.
            override fun open(offset: Long, length: Long) = java.io.ByteArrayInputStream(ByteArray(sent)).also { imageSize = 118_743 }
        }
        var seen = 0
        assertFalse(BlockCache(opener(118_743)).readHead(1 shl 20) { seen = it.size; false })
        assertEquals(118_743, seen)
        assertFailsWith<java.io.EOFException> { BlockCache(opener(100_000)).readHead(1 shl 20) { true } }
    }

    @Test
    fun `cache stays within its size and reads images of unknown length`() {
        val test = TestUdfImage().file("a", pattern(8L shl 20)).build()
        val opener = test.opener(knownSize = false)
        val cache = BlockCache(opener, blockSize = 4096, maxBlocks = 16, missBlocks = 4)
        val out = ByteArray(1 shl 20)
        val start = test.dataBlocks["/a"]!! * 2048
        cache.read(start + 100, out, 0, out.size)
        assertContentEquals(expected(out.size, from = 100), out)
        assertFailsWith<IOException> { cache.read(test.size - 10, out, 0, 20) }
        assertEquals(test.size, cache.imageSize)
        cache.prefetch(listOf(0L to Long.MAX_VALUE / 2))
        assertEquals(0, cache.readCached(1L shl 40, out, 0, 10))
    }

    @Test
    fun `an interleaved file streams with one request and a seek needs one`() {
        // As on a 3D disc: 2 MB of this view, 3 MB of the other.
        val test = TestUdfImage().file("a", pattern(100L shl 20), extentBlocks = 1024, gapBlocks = 1536).build()
        val file = UdfImage.open(test.reader()).file("a")!!
        assertEquals(50, file.extents.size)
        val opener = test.opener()
        val out = ByteArray(6 shl 20)
        UdfFileStream(file, null, opener, 0, Long.MAX_VALUE).use { it.readFully(out) }
        assertContentEquals(expected(out.size), out)
        assertEquals(1, opener.requests.size)
        UdfFileStream(file, null, opener, 33_333_333, Long.MAX_VALUE).use { it.readFully(out) }
        assertContentEquals(expected(out.size, from = 33_333_333), out)
        assertEquals(2, opener.requests.size)
    }

    @Test
    fun `far apart extents take one request each, and none reads past what was asked`() {
        val test = TestUdfImage().file("a", pattern(4L shl 20), extentBlocks = 512, gapBlocks = 10_000).build()
        val file = UdfImage.open(test.reader()).file("a")!!
        val opener = test.opener()
        val out = ByteArray(3 shl 20)
        UdfFileStream(file, null, opener, 100, out.size.toLong()).use {
            it.readFully(out)
            assertEquals(-1, it.read(out, 0, 1))
        }
        assertContentEquals(expected(out.size, from = 100), out)
        assertEquals(4, opener.requests.size)
        assertEquals(out.size.toLong(), opener.requests.sumOf { it.second })
    }

    @Test
    fun `cached bytes take no request`() {
        val test = TestUdfImage().file("a", pattern(4L shl 20)).build()
        val file = UdfImage.open(test.reader()).file("a")!!
        val opener = test.opener()
        val cache = BlockCache(opener)
        cache.prefetch(listOf(file.extents[0].imageOffset to (1L shl 20)))
        val out = ByteArray(500_000)
        UdfFileStream(file, cache, opener, 0, Long.MAX_VALUE).use { it.readFully(out) }
        assertContentEquals(expected(out.size), out)
        assertEquals(1, opener.requests.size)
        val all = ByteArray(4 shl 20)
        UdfFileStream(file, cache, opener, 0, Long.MAX_VALUE).use { it.readFully(all) }
        assertContentEquals(expected(all.size), all)
        assertEquals(2, opener.requests.size)
    }

    @Test
    fun `tells encrypted clips from clear ones`() {
        val clear = ByteArray(BdavScrambling.CHECK_BYTES) { if (it % 192 == 4) 0x47 else (it * 7).toByte() }
        assertEquals(BdavScrambling.State.CLEAR, BdavScrambling.check(clear))
        val random = Random(2)
        val encrypted = clear.copyOf().also { for (i in it.indices) if (i % 6144 >= 16) it[i] = random.nextInt().toByte() }
        assertEquals(BdavScrambling.State.ENCRYPTED, BdavScrambling.check(encrypted))
        assertEquals(BdavScrambling.State.NOT_BDAV, BdavScrambling.check(ByteArray(100_000)))
        assertEquals(BdavScrambling.State.CLEAR, BdavScrambling.check(clear.copyOf(400)))
        assertEquals(BdavScrambling.State.NOT_BDAV, BdavScrambling.check(ByteArray(0)))
    }

    private fun UdfFileStream.readFully(out: ByteArray) {
        var done = 0
        while (done < out.size) done += read(out, done, out.size - done).also { check(it > 0) { "ended at $done" } }
    }

    /** Not a test: lists the image at XR_ISO_READ and the requests that took, to try a disc on the Mac. */
    @Test
    fun `read an image on request`() {
        val source = java.io.RandomAccessFile(System.getenv("XR_ISO_READ") ?: return, "r")
        val requests = ArrayList<Pair<Long, Long>>()
        val opener = object : RangeOpener {
            override val imageSize = source.length()
            override fun open(offset: Long, length: Long): java.io.InputStream {
                requests += offset to length
                source.seek(offset)
                return java.nio.channels.Channels.newInputStream(source.channel)
            }
        }
        val image = UdfImage.open(BlockCache(opener).apply { readHead(1 shl 20) { true } })
        fun show(path: String) {
            for (entry in image.list(path)!!) {
                val file = if (entry.isDirectory) null else image.file(entry)
                println("$path/${entry.name} ${file?.length ?: "dir"} extents=${file?.extents?.size} ${file?.extents?.firstOrNull()}")
                if (entry.isDirectory && path.count { it == '/' } < 6) show("$path/${entry.name}")
            }
        }
        show("")
        println("requests: $requests")
    }

    /**
     * Not a test: packs a folder into a disc image for device runs and for macOS to mount (XR_ISO_SRC, XR_ISO_OUT).
     * XR_ISO_3D: clips 1 and 2, 3 and 4 and so on are the views of a 3D disc, and lie interleaved.
     */
    @Test
    fun `write an image on request`() {
        val source = java.io.File(System.getenv("XR_ISO_SRC") ?: return)
        val image = TestUdfImage()
        fun data(file: java.io.File): TestUdfImage.Data {
            val raf = java.io.RandomAccessFile(file, "r")
            return TestUdfImage.Data(file.length()) { at, into -> raf.seek(at); raf.read(into) }
        }
        val files = source.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.associateBy { it.relativeTo(source).path }.toSortedMap()
        val done = HashSet<String>()
        for ((path, file) in files) {
            val name = path.substringAfterLast('/')
            val second = if (System.getenv("XR_ISO_3D") != null && name.endsWith(".m2ts")) path.replace(name, "%05d.m2ts".format(name.take(5).toInt() + 1)) else null
            val dependent = second?.takeIf { it !in done && path !in done }?.let(files::get)
            if (dependent != null) {
                // Blocks of about 4 MB of the base view, and as many of the second.
                val count = file.length() / (4 shl 20) + 1
                fun blocks(length: Long) = (length + count * 2048 - 1) / (count * 2048)
                image.interleaved(path, data(file), blocks(file.length()), second, data(dependent), blocks(dependent.length()), path.replace("STREAM/", "STREAM/SSIF/").replace(".m2ts", ".ssif"))
                done += second
            } else if (path !in done) {
                image.file(path, data(file))
            }
            done += path
        }
        image.build().writeTo(java.io.File(System.getenv("XR_ISO_OUT")!!))
    }
}
