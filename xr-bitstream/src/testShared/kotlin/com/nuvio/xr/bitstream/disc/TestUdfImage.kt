package com.nuvio.xr.bitstream.disc

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream

/**
 * Builds UDF disc images for tests: 2.50 with a metadata partition as on a Blu-ray, 1.02 without one, or another
 * [revision] as authoring tools write them. The image is a
 * sparse map of blocks, so files of many gigabytes cost nothing. macOS mounts the images [writeTo] writes, which checks
 * the builder against another UDF implementation.
 */
class TestUdfImage(
    private val metadataPartition: Boolean = true,
    /** Split the metadata file into pieces of this many blocks with holes between them. */
    private val metadataPieceBlocks: Int? = null,
    /** From 2.00 on a volume is NSR03 with extended file entries, with or without a metadata partition. */
    private val revision: Int = if (metadataPartition) 0x0250 else 0x0102,
    /** Without one, as UDF 2.50 allows, the mirror's place is given as 0xFFFFFFFF or as that of the only file. */
    private val metadataMirror: Boolean = true,
    /** An ISO 9660 volume in front, as on images that carry both file systems. */
    private val bridge: Boolean = false,
) {
    private val nsr03 = revision >= 0x0200

    /** Where the first anchor is; images of recordable media can have only the ones at the end. */
    private val volumeAt = if (bridge) 96L else 32L

    /** File content: [read] fills a block of data at a position in the file. */
    class Data(val length: Long, val read: (position: Long, into: ByteArray) -> Unit)

    private class File(val name: String, val data: Data, val extentBlocks: Long, val gapBlocks: Long, val inline: Boolean, val zeroExtentAt: Int, val longDescriptors: Boolean)
    private class Dir(val name: String) {
        val dirs = ArrayList<Dir>()
        val files = ArrayList<File>()
    }

    private val rootDir = Dir("")
    private val blocks = HashMap<Long, ByteArray>()
    private val stored = ArrayList<Triple<Long, Long, Pair<Data, Long>>>()
    var blockCount = 0L
        private set

    // Where the interesting structures ended up, as image blocks, for tests that damage them.
    var metadataFileBlock = 0L
        private set
    var metadataMirrorBlock = 0L
        private set
    val entryBlocks = HashMap<String, Long>()
    val dataBlocks = HashMap<String, Long>()

    fun file(
        path: String, content: ByteArray, extentBlocks: Long = MAX_EXTENT_BLOCKS, gapBlocks: Long = 0, inline: Boolean = false,
        zeroExtentAt: Int = -1, longDescriptors: Boolean = metadataPartition,
    ) = file(path, Data(content.size.toLong()) { at, into -> content.copyInto(into, 0, at.toInt(), minOf(content.size, at.toInt() + into.size)) }, extentBlocks, gapBlocks, inline, zeroExtentAt, longDescriptors)

    /** [extentBlocks] per extent, each followed by a hole of [gapBlocks]; extent number [zeroExtentAt] is not recorded. */
    fun file(
        path: String, data: Data, extentBlocks: Long = MAX_EXTENT_BLOCKS, gapBlocks: Long = 0, inline: Boolean = false,
        zeroExtentAt: Int = -1, longDescriptors: Boolean = metadataPartition,
    ): TestUdfImage {
        var dir = rootDir
        val names = path.split('/')
        for (name in names.dropLast(1)) dir = dir.dirs.firstOrNull { it.name == name } ?: Dir(name).also(dir.dirs::add)
        dir.files += File(names.last(), data, extentBlocks, gapBlocks, inline, zeroExtentAt, longDescriptors)
        return this
    }

    /**
     * The two views of a 3D clip as on a disc: a block of [dependent], then one of [base], and so on, together the
     * interleaved file [ssif]. Blocks are in units of 2048 bytes; both files need the same number of them.
     */
    fun interleaved(base: String, baseData: Data, baseBlocks: Long, dependent: String, dependentData: Data, dependentBlocks: Long, ssif: String?): TestUdfImage {
        file(dependent, dependentData, dependentBlocks, baseBlocks)
        file(base, baseData, baseBlocks, dependentBlocks)
        pairs += Interleaved("/$base", "/$dependent", ssif?.let { "/$it" })
        if (ssif != null) file(ssif, Data(baseData.length + dependentData.length) { _, _ -> error("The stream files hold the data") }, 1)
        return this
    }

    private class Interleaved(val base: String, val dependent: String, val ssif: String?)
    private val pairs = ArrayList<Interleaved>()
    private val placed = HashMap<String, List<Pair<Long, Long>>>()
    private val starts = HashMap<String, Long>()

    // --- Layout ---

    private val metadata = ArrayList<ByteArray>()
    private var nextData = 0L
    private var nextUnique = 16L

    fun build(): TestUdfImage {
        // Metadata first in memory: its size decides where the data starts. Data blocks are partition-relative.
        nextData = METADATA_AT + METADATA_BLOCKS * 2L
        val fsd = metadataBlock()
        metadataBlock() // Terminator.
        val rootBlock = metadataBlock()
        writeDirectory(rootDir, rootBlock, rootBlock, "")
        metadata[fsd] = fileSetDescriptor(rootBlock)
        metadata[fsd + 1] = descriptor(8, 1, 496) {}
        check(metadata.size <= METADATA_BLOCKS) { "${metadata.size} metadata blocks" }
        val partitionBlocks = nextData + 32
        blockCount = PARTITION_AT + partitionBlocks + 257

        if (metadataPartition) {
            metadataFileBlock = PARTITION_AT + 0L
            metadataMirrorBlock = PARTITION_AT + 1L
            val piece = metadataPieceBlocks ?: METADATA_BLOCKS
            // Pieces are laid out backwards with a hole after each, so nothing works by accident of being contiguous.
            val pieces = (0 until METADATA_BLOCKS step piece).map { it to minOf(piece, METADATA_BLOCKS - it) }
            val places = LongArray(pieces.size)
            var at = METADATA_AT.toLong()
            for (i in pieces.indices.reversed()) { places[i] = at; at += pieces[i].second + if (pieces.size > 1) 1 else 0 }
            check(at <= METADATA_AT + METADATA_BLOCKS * 2L)
            val extents = pieces.mapIndexed { i, (_, count) -> places[i] to count * BLOCK.toLong() }
            pieces.forEachIndexed { i, (start, count) ->
                for (b in 0 until count) metadata.getOrNull(start + b)?.let { blocks[PARTITION_AT + places[i] + b] = it }
            }
            blocks[metadataFileBlock] = fileEntry(250, METADATA_BLOCKS * BLOCK.toLong(), extents, 0, 0)
            if (metadataMirror) blocks[metadataMirrorBlock] = fileEntry(251, METADATA_BLOCKS * BLOCK.toLong(), extents, 1, 0)
        } else {
            metadata.forEachIndexed { i, b -> blocks[PARTITION_AT + METADATA_AT + i.toLong()] = b }
        }

        val iso9660 = if (bridge) listOf("CD001" to 1, "CD001" to 2, "CD001" to 255) else emptyList()
        for ((i, id) in (iso9660 + listOf("BEA01" to 0, (if (nsr03) "NSR03" else "NSR02") to 0, "TEA01" to 0)).withIndex()) {
            blocks[16L + i] = ByteArray(BLOCK).also { b -> b[0] = id.second.toByte(); id.first.toByteArray().copyInto(b, 1); b[6] = 1 }
        }
        for (start in listOf(volumeAt, volumeAt + 16)) volumeDescriptors(start, partitionBlocks)
        blocks[64] = integrityDescriptor(partitionBlocks)
        blocks[65] = descriptor(8, 65, 496) {}
        for (at in listOf(256L, blockCount - 257, blockCount - 1)) blocks[at] = descriptor(2, at, 496) {
            u32(16, 16L * BLOCK); u32(20, volumeAt); u32(24, 16L * BLOCK); u32(28, volumeAt + 16)
        }
        return this
    }

    private fun metadataBlock(): Int = metadata.size.also { metadata += ByteArray(BLOCK) }

    private fun writeDirectory(dir: Dir, block: Int, parent: Int, path: String) {
        val out = java.io.ByteArrayOutputStream()
        out.write(fileIdentifier(null, isDirectory = true, parent, block))
        val children = dir.dirs.map { child ->
            val at = metadataBlock()
            out.write(fileIdentifier(child.name, isDirectory = true, at, block))
            Triple(child, at, "$path/${child.name}")
        }
        // A deleted entry that points nowhere: readers must not follow it.
        out.write(fileIdentifier("deleted", isDirectory = false, 0xFFFFFF, block, deleted = true))
        for (file in dir.files) {
            val at = metadataBlock()
            out.write(fileIdentifier(file.name, isDirectory = false, at, block))
            writeFile(file, at, "$path/${file.name}")
        }
        // A directory of any size lies in its own metadata blocks, in the order they were taken.
        val bytes = out.toByteArray()
        val first = metadata.size
        for (at in bytes.indices step BLOCK) metadata[metadataBlock()] = bytes.copyOfRange(at, minOf(at + BLOCK, bytes.size)).copyOf(BLOCK)
        val base = if (metadataPartition) 0L else METADATA_AT.toLong()
        entryBlocks[path] = block.toLong()
        metadata[block] = fileEntry(4, bytes.size.toLong(), listOf(base + first to bytes.size.toLong()), block.toLong(), if (path == "") 0 else nextUnique++)
        for ((child, at, childPath) in children) writeDirectory(child, at, block, childPath)
    }

    private fun writeFile(file: File, block: Int, path: String) {
        val unique = nextUnique++
        entryBlocks[path] = block.toLong()
        if (file.inline) {
            val content = ByteArray(file.data.length.toInt()).also { file.data.read(0, it) }
            metadata[block] = fileEntry(5, file.data.length, emptyList(), block.toLong(), unique, inline = content)
            return
        }
        val extents = ArrayList<Pair<Long, Long>>()
        var position = 0L
        val pair = pairs.firstOrNull { path == it.base || path == it.dependent || path == it.ssif }
        if (pair != null && path == pair.ssif) {
            val views = placed.getValue(pair.dependent) zip placed.getValue(pair.base)
            extents += views.flatMap { (d, b) -> listOf(d, b) }
            position = file.data.length
        }
        // The other view's file already took the room for both.
        val resume = nextData
        starts[pair?.let { if (path == it.base) it.dependent else null } ?: ""]?.let { nextData = it }
        starts[path] = nextData + file.extentBlocks
        dataBlocks[path] = PARTITION_AT + nextData
        while (position < file.data.length) {
            val length = minOf(file.extentBlocks * BLOCK, file.data.length - position)
            if (extents.size == file.zeroExtentAt) {
                extents += -1L to length
            } else {
                extents += nextData to length
                stored += Triple((PARTITION_AT + nextData) * BLOCK, length, file.data to position)
                nextData += (length + BLOCK - 1) / BLOCK + file.gapBlocks
            }
            position += length
        }
        placed[path] = extents
        nextData = maxOf(nextData, resume)
        val step = if (file.longDescriptors) 16 else 8
        val perEntry = (BLOCK - (if (nsr03) 216 else 176)) / step - 1
        val perContinuation = (BLOCK - 24) / step - 1
        // The last descriptor of a full block points to the next one.
        val rest = extents.drop(perEntry).chunked(perContinuation)
        val continuations = rest.map { metadataBlock() }
        val base = if (metadataPartition) 0L else METADATA_AT.toLong()
        val here = if (metadataPartition) 1 else 0
        metadata[block] = fileEntry(5, file.data.length, extents.take(perEntry), block.toLong(), unique, file.longDescriptors, next = continuations.firstOrNull()?.let { base + it }, nextPartition = here)
        rest.forEachIndexed { i, chunk ->
            val descriptors = descriptors(chunk, file.longDescriptors, continuations.getOrNull(i + 1)?.let { base + it }, here)
            metadata[continuations[i]] = descriptor(258, continuations[i].toLong(), 8 + descriptors.size) {
                u32(20, descriptors.size.toLong())
                descriptors.copyInto(bytes, 24)
            }
        }
    }

    // --- Descriptors ---

    private fun descriptors(extents: List<Pair<Long, Long>>, long: Boolean, next: Long?, nextPartition: Int): ByteArray {
        val step = if (long) 16 else 8
        val fields = Fields(ByteArray(step * (extents.size + if (next != null) 1 else 0)))
        extents.forEachIndexed { i, (block, length) ->
            fields.u32(i * step, if (block < 0) length or (1L shl 30) else length)
            fields.u32(i * step + 4, maxOf(block, 0))
        }
        if (next != null) {
            fields.u32(extents.size * step, BLOCK.toLong() or (3L shl 30))
            fields.u32(extents.size * step + 4, next)
            if (long) fields.u16(extents.size * step + 8, nextPartition)
        }
        return fields.bytes
    }

    private fun fileEntry(
        type: Int, length: Long, extents: List<Pair<Long, Long>>, location: Long, unique: Long, long: Boolean = false,
        inline: ByteArray? = null, next: Long? = null, nextPartition: Int = 0,
    ): ByteArray {
        val extended = nsr03
        val header = if (extended) 216 else 176
        val tail = inline ?: descriptors(extents, long, next, nextPartition)
        return descriptor(if (extended) 266 else 261, location, header - 16 + tail.size) {
            u16(20, 4); u16(24, 1); u8(27, type)
            u16(34, if (inline != null) 3 else if (long) 1 else 0)
            u32(36, 0xFFFFFFFF); u32(40, 0xFFFFFFFF); u32(44, 0x14A5); u16(48, 1)
            u64(56, length)
            val recorded = extents.filter { it.first >= 0 }.sumOf { (it.second + BLOCK - 1) / BLOCK }
            if (extended) { u64(64, length); u64(72, recorded) } else u64(64, recorded)
            for (at in if (extended) listOf(80, 92, 104, 116) else listOf(72, 84, 96)) timestamp(at)
            u32(if (extended) 128 else 108, 1)
            identifier(if (extended) 168 else 128, "*NuvioXR test")
            u64(if (extended) 200 else 160, unique)
            u32(header - 4, tail.size.toLong())
            tail.copyInto(bytes, header)
        }
    }

    private fun fileIdentifier(name: String?, isDirectory: Boolean, icb: Int, location: Int, deleted: Boolean = false): ByteArray {
        val encoded = if (name == null) ByteArray(0) else if (name.all { it.code < 256 }) byteArrayOf(8) + name.toByteArray(Charsets.ISO_8859_1) else byteArrayOf(16) + name.toByteArray(Charsets.UTF_16BE)
        val fields = Fields(ByteArray((38 + encoded.size + 3) and 3.inv()))
        fields.u16(16, 1)
        fields.u8(18, (if (isDirectory) 2 else 0) or (if (name == null) 8 else 0) or (if (deleted) 4 else 0))
        fields.u8(19, encoded.size)
        fields.longAd(20, BLOCK.toLong(), base(icb), if (metadataPartition) 1 else 0)
        encoded.copyInto(fields.bytes, 38)
        fields.tag(257, base(location), fields.bytes.size - 16)
        return fields.bytes
    }

    private fun base(block: Int): Long = block + if (metadataPartition) 0L else METADATA_AT.toLong()

    private fun fileSetDescriptor(rootBlock: Int) = descriptor(256, base(0), 496) {
        timestamp(16); u16(28, 3); u16(30, 3); u32(32, 1); u32(36, 1)
        charset(48); dstring(112, 128, "NUVIO_TEST"); charset(240); dstring(304, 32, "NUVIO_TEST")
        longAd(400, BLOCK.toLong(), base(rootBlock), if (metadataPartition) 1 else 0)
        domain(416)
    }

    private fun volumeDescriptors(at: Long, partitionBlocks: Long) {
        blocks[at] = descriptor(1, at, 496) {
            u32(16, 1); dstring(24, 32, "NUVIO_TEST"); u16(56, 1); u16(58, 1); u16(60, 2); u16(62, 2); u32(64, 1); u32(68, 1)
            dstring(72, 128, "0123456789ABCDEF_NUVIO"); charset(200); charset(264); identifier(344, "*NuvioXR test"); timestamp(376); identifier(388, "*NuvioXR test")
        }
        // An outdated partition descriptor ahead of the valid one.
        blocks[at + 1] = partitionDescriptor(at + 1, sequence = 1, start = 5, partitionBlocks)
        blocks[at + 2] = partitionDescriptor(at + 2, sequence = 2, start = PARTITION_AT.toLong(), partitionBlocks)
        blocks[at + 3] = descriptor(6, at + 3, 424 + (if (metadataPartition) 70 else 6)) {
            u32(16, 3); charset(20); dstring(84, 128, "NUVIO_TEST"); u32(212, BLOCK.toLong()); domain(216)
            longAd(248, 2L * BLOCK, base(0), if (metadataPartition) 1 else 0)
            u32(264, if (metadataPartition) 70 else 6); u32(268, if (metadataPartition) 2 else 1)
            identifier(272, "*NuvioXR test"); u32(432, 2L * BLOCK); u32(436, 64)
            u8(440, 1); u8(441, 6); u16(442, 1); u16(444, 0)
            if (metadataPartition) {
                u8(446, 2); u8(447, 64); identifier(450, "*UDF Metadata Partition"); u16(450 + 24, revision)
                u16(482, 1); u16(484, 0); u32(486, 0); u32(490, 1); u32(494, 0xFFFFFFFF); u32(498, 32); u16(502, 1); u8(504, if (metadataMirror) 1 else 0)
                if (!metadataMirror) u32(490, 0xFFFFFFFF)
            }
        }
        blocks[at + 4] = descriptor(7, at + 4, 8) { u32(16, 4) }
        blocks[at + 5] = descriptor(8, at + 5, 496) {}
    }

    private fun partitionDescriptor(at: Long, sequence: Long, start: Long, length: Long) = descriptor(5, at, 496) {
        u32(16, sequence); u16(20, 1); u16(22, 0); identifier(24, if (nsr03) "+NSR03" else "+NSR02")
        u32(184, 1); u32(188, start); u32(192, length); identifier(196, "*NuvioXR test")
    }

    private fun integrityDescriptor(partitionBlocks: Long) = descriptor(9, 64, 72 + 16 + 46) {
        val partitions = if (metadataPartition) 2 else 1
        timestamp(16); u32(28, 1); u64(40, 1000); u32(72, partitions.toLong()); u32(76, 46)
        for (i in 0 until partitions) { u32(80 + i * 4, 0); u32(80 + (partitions + i) * 4, if (i == 0) partitionBlocks else METADATA_BLOCKS.toLong()) }
        val use = 80 + partitions * 8
        identifier(use, "*NuvioXR test"); u32(use + 32, 1000); u32(use + 36, 100)
        u16(use + 40, revision); u16(use + 42, revision); u16(use + 44, revision)
    }

    private fun descriptor(tag: Int, location: Long, crcLength: Int, fill: Fields.() -> Unit): ByteArray =
        Fields(ByteArray(BLOCK)).apply(fill).apply { tag(tag, location, crcLength) }.bytes

    private inner class Fields(val bytes: ByteArray) {
        fun u8(at: Int, v: Int) { bytes[at] = v.toByte() }
        fun u16(at: Int, v: Int) { u8(at, v); u8(at + 1, v shr 8) }
        fun u32(at: Int, v: Long) { u16(at, v.toInt() and 0xFFFF); u16(at + 2, (v shr 16).toInt() and 0xFFFF) }
        fun u64(at: Int, v: Long) { u32(at, v and 0xFFFFFFFF); u32(at + 4, v ushr 32) }
        fun longAd(at: Int, length: Long, block: Long, partition: Int) { u32(at, length); u32(at + 4, block); u16(at + 8, partition) }
        fun identifier(at: Int, id: String) = id.toByteArray().copyInto(bytes, at + 1).let {}
        fun domain(at: Int) { identifier(at, "*OSTA UDF Compliant"); u16(at + 24, revision) }
        fun charset(at: Int) { "OSTA Compressed Unicode".toByteArray().copyInto(bytes, at + 1) }
        fun dstring(at: Int, size: Int, s: String) { bytes[at] = 8; s.toByteArray().copyInto(bytes, at + 1); bytes[at + size - 1] = (s.length + 1).toByte() }
        fun timestamp(at: Int) { u16(at, 0x1000); u16(at + 2, 2026); u8(at + 4, 1); u8(at + 5, 1) }
        fun tag(id: Int, location: Long, crcLength: Int) {
            u16(0, id); u16(2, if (nsr03) 3 else 2); u16(6, 1); u16(10, crcLength); u32(12, location)
            var crc = 0
            for (i in 16 until 16 + crcLength) {
                crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
                repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
                crc = crc and 0xFFFF
            }
            u16(8, crc)
            retag(bytes)
        }
    }

    // --- Access ---

    val size: Long get() = blockCount * BLOCK

    fun block(index: Long): ByteArray = ByteArray(BLOCK).also { read(index * BLOCK, it) }

    /** Changes a block; [checksum] keeps its tag valid, so that the change itself is what a reader trips over. */
    fun patch(index: Long, checksum: Boolean = true, change: (ByteArray) -> Unit) {
        val bytes = block(index)
        change(bytes)
        if (checksum) retag(bytes)
        blocks[index] = bytes
    }

    fun cut(blocks: Long) { blockCount = blocks }

    /** The image block of a metadata block, for unsplit metadata. */
    fun metadataImageBlock(block: Long): Long = PARTITION_AT + METADATA_AT + block

    fun read(offset: Long, into: ByteArray, count: Int = into.size) {
        var done = 0
        while (done < count) {
            val at = offset + done
            val inBlock = (at % BLOCK).toInt()
            val n = minOf(count - done, BLOCK - inBlock)
            val special = blocks[at / BLOCK]
            if (special != null) {
                special.copyInto(into, done, inBlock, inBlock + n)
            } else {
                stored.firstOrNull { (start, length) -> at >= start && at < start + length }?.let { (start, length, source) ->
                    val take = minOf(n.toLong(), start + length - at).toInt()
                    val piece = ByteArray(take)
                    source.first.read(source.second + at - start, piece)
                    piece.copyInto(into, done)
                }
            }
            done += n
        }
    }

    fun writeTo(file: java.io.File) = java.io.RandomAccessFile(file, "rw").use { out ->
        out.setLength(size)
        for ((index, bytes) in blocks) { out.seek(index * BLOCK); out.write(bytes) }
        val buffer = ByteArray(1 shl 20)
        for ((start, length, source) in stored) {
            var done = 0L
            while (done < length) {
                val piece = if (length - done < buffer.size) ByteArray((length - done).toInt()) else buffer
                source.first.read(source.second + done, piece)
                out.seek(start + done)
                out.write(piece)
                done += piece.size
            }
        }
    }

    /** Serves the image and records each request. */
    fun opener(knownSize: Boolean = true) = Opener(knownSize)

    inner class Opener(knownSize: Boolean) : RangeOpener {
        val requests = ArrayList<Pair<Long, Long>>()
        var bytesRead = 0L
            private set
        override val imageSize = if (knownSize) size else -1L

        override fun open(offset: Long, length: Long): InputStream {
            requests += offset to length
            return object : InputStream() {
                var at = offset
                val end = minOf(offset + length, size)
                override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (at >= end) return -1
                    // Short reads, as from a socket.
                    val piece = ByteArray(minOf(len.toLong(), end - at, 50_000L).toInt())
                    read(at, piece)
                    piece.copyInto(b, off)
                    at += piece.size
                    bytesRead += piece.size
                    return piece.size
                }
            }
        }
    }

    /** The image without a cache in between. */
    fun reader() = object : ImageReader {
        override val imageSize = size
        override fun read(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int) {
            if (offset + length > size) throw EOFException()
            ByteArray(length).also { read(offset, it) }.copyInto(buffer, bufferOffset)
        }
    }

    companion object {
        const val BLOCK = 2048
        const val PARTITION_AT = 288
        private const val METADATA_AT = 32
        private const val METADATA_BLOCKS = 2048
        const val MAX_EXTENT_BLOCKS = (1L shl 30) / BLOCK - 1

        fun retag(block: ByteArray) {
            block[4] = 0
            block[4] = (0 until 16).sumOf { block[it].toInt() and 0xFF }.toByte()
        }

        /** Content whose every byte depends on its position, at any size. */
        fun pattern(length: Long, seed: Int = 0) = Data(length) { at, into ->
            for (i in into.indices) into[i] = byteAt(at + i, seed)
        }

        fun byteAt(position: Long, seed: Int = 0): Byte = (position * 31 + (position ushr 11) * 7 + (position ushr 29) + seed).toByte()
    }
}
