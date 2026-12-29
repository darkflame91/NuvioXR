package com.nuvio.xr.bitstream.disc

import java.io.EOFException
import java.io.IOException

/*
 * Read-only UDF reader for Blu-ray disc images.
 *
 * Written from ECMA-167 and OSTA UDF 2.60, with libudfread (Copyright (C) 2014-2026 VLC authors and VideoLAN, author
 * Petri Hintukainen, LGPL-2.1-or-later, https://code.videolan.org/videolan/libudfread) as the reference for how real
 * discs are read: anchor fallbacks, choice of descriptor instance and safety limits.
 */

/** Why a disc image cannot be read. */
class UdfException(val reason: Reason, message: String) : IOException(message) {
    enum class Reason {
        /** The structures contradict themselves, point outside the image, or are missing. */
        DAMAGED,

        /** Valid UDF of a kind that optical discs with films don't use. */
        UNSUPPORTED,
    }
}

/** A run of a file's bytes at [imageOffset] in the image, or zeros that are not stored when it is [ZEROS]. */
data class UdfExtent(val imageOffset: Long, val length: Long) {
    companion object {
        const val ZEROS = -1L
    }
}

/** A file's bytes: [extents] in order, adjacent ones joined, or [inline] when they are stored in its file entry. */
class UdfFile internal constructor(val name: String, val length: Long, val extents: List<UdfExtent>, val inline: ByteArray?) {
    /** The position in the file of each extent's first byte. */
    private val starts = LongArray(extents.size).also { starts ->
        var at = 0L
        extents.forEachIndexed { i, extent ->
            starts[i] = at
            at += extent.length
        }
    }

    fun extentStart(index: Int): Long = starts[index]

    /** Index of the extent that holds file position [position], which must be inside the file. */
    fun extentAt(position: Long): Int {
        val found = starts.binarySearch(position)
        return if (found >= 0) found else -found - 2
    }
}

class UdfEntry internal constructor(val name: String, val isDirectory: Boolean, internal val partition: Int, internal val block: Long)

/** The file system of a UDF disc image (1.02 to 2.60, 2048-byte blocks). Thread-safe. */
class UdfImage private constructor(private val reader: ImageReader) {
    private sealed interface Partition {
        /** A plain partition: block n of it is image block [start] + n. */
        class Physical(val start: Long) : Partition

        /** UDF 2.50 metadata partition: its blocks are the blocks of the metadata file. */
        class Metadata(val file: UdfFile) : Partition

        /** A map this reader does not handle; only an error if something refers to it. */
        class Unsupported(val what: String) : Partition
    }

    private class Node(val type: Int, val file: UdfFile) {
        val isDirectory get() = type == FILE_TYPE_DIRECTORY
    }

    private var partitions: List<Partition> = emptyList()
    private lateinit var root: UdfEntry
    private val directories = HashMap<String, List<UdfEntry>>()

    /** The entries of the directory at [path] ("/" separated, names matched without case), or null when there is none. */
    @Synchronized
    @Throws(IOException::class)
    fun list(path: String): List<UdfEntry>? {
        val names = path.split('/').filter { it.isNotEmpty() }
        if (names.size > MAX_DEPTH) return null
        var key = ""
        var entries = directories.getOrPut(key) { readDirectory(root) }
        for (name in names) {
            val entry = entries.firstOrNull { it.isDirectory && it.name.equals(name, ignoreCase = true) } ?: return null
            key += "/" + name.lowercase()
            entries = directories.getOrPut(key) { readDirectory(entry) }
        }
        return entries
    }

    /** The file at [path], or null when there is none. */
    @Throws(IOException::class)
    fun file(path: String): UdfFile? {
        val name = path.substringAfterLast('/')
        return list(path.substringBeforeLast('/', ""))?.firstOrNull { !it.isDirectory && it.name.equals(name, ignoreCase = true) }?.let(::file)
    }

    @Synchronized
    @Throws(IOException::class)
    fun file(entry: UdfEntry): UdfFile {
        val node = readNode(entry.name, entry.partition, entry.block)
        if (entry.isDirectory || node.isDirectory) damaged("${entry.name} is a directory")
        return node.file
    }

    /** The first [limit] bytes of [file], or all of it when it is shorter. */
    @Throws(IOException::class)
    fun readBytes(file: UdfFile, limit: Int): ByteArray {
        val out = ByteArray(minOf(file.length, limit.toLong()).toInt())
        file.inline?.let { return it.copyOf(out.size) }
        var done = 0
        for (extent in file.extents) {
            if (done == out.size) break
            val count = minOf(extent.length, (out.size - done).toLong()).toInt()
            if (extent.imageOffset != UdfExtent.ZEROS) reader.read(extent.imageOffset, out, done, count)
            done += count
        }
        return out
    }

    // --- Volume ---

    private fun mount() {
        val anchor = readAnchor()
        val volume = Volume()
        readVolumeDescriptors(volume, anchor.u32(20), anchor.u32(16))
        if (!volume.isComplete) readVolumeDescriptors(volume, anchor.u32(28), anchor.u32(24))
        val logical = volume.logicalVolume ?: damaged("No logical volume descriptor")
        if (logical.u32(212) != BLOCK.toLong()) unsupported("Block size ${logical.u32(212)}")
        if (!logical.hasIdentifier(216, "*OSTA UDF Compliant")) unsupported("Not a UDF volume")
        try {
            readFileSet(logical, volume.partitionStarts, mirror = false)
        } catch (e: IOException) {
            // A UDF 2.50 disc carries its metadata twice; the second copy is for when the first is damaged.
            if (!hasMetadataMap || (e !is UdfException && e !is EOFException)) throw e
            readFileSet(logical, volume.partitionStarts, mirror = true)
        }
    }

    private var hasMetadataMap = false

    private fun readFileSet(logical: Block, partitionStarts: Map<Int, Long>, mirror: Boolean) {
        directories.clear()
        partitions = readPartitionMaps(logical, partitionStarts, mirror)
        val fileSet = readPartitionBlock(logical.u16(248 + 8), logical.u32(248 + 4))
        if (fileSet.tag() != TAG_FILE_SET) damaged("No file set descriptor")
        root = UdfEntry("", isDirectory = true, partition = fileSet.u16(400 + 8), block = fileSet.u32(400 + 4))
        list("/")
    }

    private fun readAnchor(): Block {
        fun at(block: Long): Block? = readImageBlock(block)?.takeIf { it.tag() == TAG_ANCHOR }
        at(ANCHOR_BLOCK)?.let { return it }
        val size = reader.imageSize
        if (size >= (ANCHOR_BLOCK + 1) * BLOCK) {
            val last = size / BLOCK - 1
            at(last)?.let { return it }
            at(last - ANCHOR_BLOCK)?.let { return it }
        }
        damaged("No anchor volume descriptor")
    }

    private class Volume {
        var logicalVolume: Block? = null
        val partitionStarts = HashMap<Int, Long>()
        val partitionSequences = HashMap<Int, Long>()
        val isComplete get() = logicalVolume != null && partitionStarts.isNotEmpty()
    }

    /** One volume descriptor sequence. Of descriptors that say the same thing, the highest sequence number prevails. */
    private fun readVolumeDescriptors(volume: Volume, firstBlock: Long, lengthBytes: Long) {
        var block = firstBlock
        var end = firstBlock + lengthBytes / BLOCK
        var budget = MAX_VOLUME_DESCRIPTORS
        while (block < end && budget-- > 0) {
            val descriptor = readImageBlock(block++) ?: return
            when (descriptor.tag()) {
                TAG_VOLUME_POINTER -> {
                    block = descriptor.u32(24)
                    end = block + descriptor.u32(20) / BLOCK
                }
                TAG_LOGICAL_VOLUME ->
                    if (volume.logicalVolume.let { it == null || it.u32(16) <= descriptor.u32(16) }) volume.logicalVolume = descriptor
                TAG_PARTITION -> {
                    val number = descriptor.u16(22)
                    if ((volume.partitionSequences[number] ?: -1L) <= descriptor.u32(16)) {
                        volume.partitionSequences[number] = descriptor.u32(16)
                        volume.partitionStarts[number] = descriptor.u32(188)
                    }
                }
                TAG_TERMINATOR -> return
            }
        }
    }

    private fun readPartitionMaps(logical: Block, starts: Map<Int, Long>, mirror: Boolean): List<Partition> {
        val end = 440 + minOf(logical.u32(264), (BLOCK - 440).toLong()).toInt()
        val count = minOf(logical.u32(268), MAX_PARTITIONS.toLong()).toInt()
        val maps = ArrayList<Partition>()
        val metadata = ArrayList<Pair<Int, Int>>()
        fun physical(number: Int) = Partition.Physical(starts[number] ?: damaged("Partition $number has no descriptor"))
        var at = 440
        while (maps.size < count && at + 2 <= end) {
            val type = logical.u8(at)
            val length = logical.u8(at + 1)
            if (length < 2 || at + length > end) damaged("Partition map table")
            maps += when {
                type == 1 && length == 6 -> physical(logical.u16(at + 4))
                type == 2 && length == 64 && logical.hasIdentifier(at + 4, "*UDF Metadata Partition") -> {
                    metadata += maps.size to at
                    physical(logical.u16(at + 38))
                }
                // Rewritable media: a plain partition with a list of replaced packets, which an image file doesn't need.
                type == 2 && length == 64 && logical.hasIdentifier(at + 4, "*UDF Sparable Partition") -> physical(logical.u16(at + 38))
                else -> Partition.Unsupported("partition map type $type")
            }
            at += length
        }
        if (maps.isEmpty()) damaged("No partitions")
        // The metadata file lies in the physical partition, so it is read once the plain maps stand.
        partitions = maps
        val resolved = maps.toMutableList()
        hasMetadataMap = metadata.isNotEmpty()
        for ((index, map) in metadata) resolved[index] = readMetadataFile(index, logical.u32(map + if (mirror) 44 else 40))
        return resolved
    }

    /** [index] still maps to the physical partition here, which is where the metadata file's own entry lies. */
    private fun readMetadataFile(index: Int, block: Long): Partition.Metadata {
        val node = readNode("metadata", index, block)
        if (node.type != FILE_TYPE_METADATA && node.type != FILE_TYPE_METADATA_MIRROR) damaged("Metadata file type ${node.type}")
        if (node.file.extents.isEmpty()) damaged("Empty metadata file")
        return Partition.Metadata(node.file)
    }

    // --- Files and directories ---

    private fun readDirectory(entry: UdfEntry): List<UdfEntry> {
        val node = readNode(entry.name, entry.partition, entry.block)
        if (!node.isDirectory) damaged("${entry.name} is not a directory")
        if (node.file.length > MAX_DIRECTORY_BYTES) damaged("Directory of ${node.file.length} bytes")
        val data = Block(readBytes(node.file, MAX_DIRECTORY_BYTES))
        val entries = ArrayList<UdfEntry>()
        var at = 0
        while (at + FILE_IDENTIFIER_BYTES <= data.size) {
            if (data.tag(at) != TAG_FILE_IDENTIFIER) damaged("Directory entry")
            val flags = data.u8(at + 18)
            val nameLength = data.u8(at + 19)
            val nameAt = at + FILE_IDENTIFIER_BYTES + data.u16(at + 36)
            val next = (nameAt + nameLength + 3) and 3.inv()
            if (nameAt + nameLength > data.size) damaged("Directory entry length")
            if (flags and (FLAG_DELETED or FLAG_PARENT) == 0 && nameLength > 1) {
                entries += UdfEntry(
                    name = data.name(nameAt, nameLength),
                    isDirectory = flags and FLAG_DIRECTORY != 0,
                    partition = data.u16(at + 28),
                    block = data.u32(at + 24),
                )
            }
            at = next
        }
        return entries
    }

    private fun readNode(name: String, partition: Int, block: Long): Node {
        val entry = readPartitionBlock(partition, block)
        val header = when (val tag = entry.tag()) {
            TAG_FILE_ENTRY -> 176
            TAG_EXTENDED_FILE_ENTRY -> 216
            else -> damaged("File entry of $name has tag $tag")
        }
        if (entry.u16(20) != ICB_STRATEGY_DIRECT) unsupported("File entry strategy ${entry.u16(20)}")
        val type = entry.u8(27)
        val length = entry.u64(56)
        if (length !in 0..MAX_FILE_BYTES) damaged("Length of $name")
        val attributes = entry.u32(header - 8)
        val descriptors = entry.u32(header - 4)
        if (header + attributes + descriptors > BLOCK) damaged("File entry of $name")
        val at = header + attributes.toInt()
        val kind = entry.u16(34) and 7
        if (kind == ALLOCATION_INLINE) {
            if (length > descriptors) damaged("Length of $name")
            return Node(type, UdfFile(name, length, emptyList(), entry.copy(at, length.toInt())))
        }
        return Node(type, UdfFile(name, length, readExtents(name, entry, at, descriptors.toInt(), kind, partition, length), null))
    }

    /** Follows the allocation descriptors of a file, through their continuation blocks, up to its [length]. */
    private fun readExtents(name: String, entry: Block, start: Int, bytes: Int, kind: Int, filePartition: Int, length: Long): List<UdfExtent> {
        val step = when (kind) {
            ALLOCATION_SHORT -> 8
            ALLOCATION_LONG -> 16
            else -> unsupported("Allocation descriptor type $kind")
        }
        // An extent is at least a block long. Without this limit, small files could each claim a large list.
        val most = length / BLOCK + 64
        val extents = ExtentList(name, minOf(most, MAX_EXTENTS.toLong()).toInt())
        var block = entry
        var at = start
        var end = start + bytes
        var continuations = 0
        while (extents.length < length && at + step <= end) {
            val word = block.u32(at)
            val target = block.u32(at + 4)
            val partition = if (kind == ALLOCATION_LONG) block.u16(at + 8) else filePartition
            at += step
            val extentLength = word and 0x3FFFFFFF
            if (extentLength == 0L) break
            when ((word ushr 30).toInt()) {
                EXTENT_RECORDED -> forEachRun(partition, target, minOf(extentLength, length - extents.length), extents::add)
                EXTENT_CONTINUATION -> {
                    if (++continuations > minOf(most, MAX_CONTINUATIONS.toLong())) damaged("Allocation descriptors of $name")
                    block = readPartitionBlock(partition, target)
                    if (block.tag() != TAG_ALLOCATION_EXTENT) damaged("Allocation extent of $name")
                    at = 24
                    if (block.u32(20) > BLOCK - at) damaged("Allocation extent of $name")
                    end = at + block.u32(20).toInt()
                }
                else -> extents.add(UdfExtent.ZEROS, minOf(extentLength, length - extents.length))
            }
        }
        if (extents.length < length) damaged("$name is ${extents.length} of $length bytes long")
        return extents.items
    }

    private inner class ExtentList(private val name: String, private val most: Int) {
        val items = ArrayList<UdfExtent>()
        var length = 0L
            private set

        fun add(imageOffset: Long, bytes: Long) {
            val size = reader.imageSize
            if (imageOffset != UdfExtent.ZEROS && size >= 0 && imageOffset + bytes > size) damaged("$name lies past the end of the image")
            val last = items.lastOrNull()
            val joins = last != null &&
                if (imageOffset == UdfExtent.ZEROS) last.imageOffset == UdfExtent.ZEROS
                else last.imageOffset != UdfExtent.ZEROS && last.imageOffset + last.length == imageOffset
            if (joins) {
                items[items.size - 1] = UdfExtent(last!!.imageOffset, last.length + bytes)
            } else {
                if (items.size >= most) damaged("$name has too many extents")
                items += UdfExtent(imageOffset, bytes)
            }
            length += bytes
        }
    }

    /** The parts of the image that hold [length] bytes from [block] of [partition]. */
    private fun forEachRun(partition: Int, block: Long, length: Long, run: (imageOffset: Long, length: Long) -> Unit) {
        when (val map = partitions.getOrNull(partition) ?: damaged("No partition $partition")) {
            is Partition.Physical -> run((map.start + block) * BLOCK, length)
            is Partition.Unsupported -> unsupported(map.what)
            is Partition.Metadata -> {
                var position = block * BLOCK
                val end = position + length
                if (end > map.file.length) damaged("Block $block is outside the metadata partition")
                while (position < end) {
                    val index = map.file.extentAt(position)
                    val extent = map.file.extents[index]
                    if (extent.imageOffset == UdfExtent.ZEROS) damaged("Metadata block $block is not recorded")
                    val into = position - map.file.extentStart(index)
                    val count = minOf(extent.length - into, end - position)
                    run(extent.imageOffset + into, count)
                    position += count
                }
            }
        }
    }

    private fun readPartitionBlock(partition: Int, block: Long): Block {
        val bytes = ByteArray(BLOCK)
        var done = 0
        forEachRun(partition, block, BLOCK.toLong()) { offset, count ->
            reader.read(offset, bytes, done, count.toInt())
            done += count.toInt()
        }
        return Block(bytes)
    }

    /** Null past the end of the image. */
    private fun readImageBlock(block: Long): Block? = try {
        Block(ByteArray(BLOCK).also { reader.read(block * BLOCK, it, 0, BLOCK) })
    } catch (_: EOFException) {
        null
    }

    /** Little-endian fields of a descriptor. Reading outside it is damage in the image, never a crash. */
    private class Block(private val bytes: ByteArray) {
        val size get() = bytes.size

        fun u8(at: Int): Int {
            if (at < 0 || at >= bytes.size) damaged("Descriptor field at $at")
            return bytes[at].toInt() and 0xFF
        }

        fun u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
        fun u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
        fun u64(at: Int): Long = u32(at) or (u32(at + 4) shl 32)

        fun copy(at: Int, length: Int): ByteArray {
            if (at < 0 || length < 0 || length > bytes.size - at) damaged("Descriptor data at $at")
            return bytes.copyOfRange(at, at + length)
        }

        /** The descriptor's type, or -1 when its header checksum is wrong. */
        fun tag(at: Int = 0): Int {
            var sum = 0
            for (i in 0 until 16) if (i != 4) sum += u8(at + i)
            return if (sum and 0xFF == u8(at + 4)) u16(at) else -1
        }

        /** An entity identifier: a flags byte, then its text. */
        fun hasIdentifier(at: Int, value: String): Boolean = value.indices.all { u8(at + 1 + it) == value[it].code }

        /** OSTA compressed Unicode: a byte that says 8 or 16 bits per character, then the characters, big-endian. */
        fun name(at: Int, length: Int): String = buildString {
            val wide = u8(at) == 16 || u8(at) == 255
            var i = at + 1
            while (i + (if (wide) 2 else 1) <= at + length) {
                append((if (wide) (u8(i) shl 8) or u8(i + 1) else u8(i)).toChar())
                i += if (wide) 2 else 1
            }
        }
    }

    /** What the volume recognition area says the image is. */
    enum class Kind { UDF, ISO9660, NONE }

    companion object {
        const val BLOCK = 2048

        /** Bytes from the start of the image that [recognize] looks at. */
        const val RECOGNITION_BYTES = 64 * 1024

        private const val ANCHOR_BLOCK = 256L
        private const val TAG_ANCHOR = 2
        private const val TAG_VOLUME_POINTER = 3
        private const val TAG_PARTITION = 5
        private const val TAG_LOGICAL_VOLUME = 6
        private const val TAG_TERMINATOR = 8
        private const val TAG_FILE_SET = 256
        private const val TAG_FILE_IDENTIFIER = 257
        private const val TAG_ALLOCATION_EXTENT = 258
        private const val TAG_FILE_ENTRY = 261
        private const val TAG_EXTENDED_FILE_ENTRY = 266

        private const val FILE_TYPE_DIRECTORY = 4
        private const val FILE_TYPE_METADATA = 250
        private const val FILE_TYPE_METADATA_MIRROR = 251
        private const val ICB_STRATEGY_DIRECT = 4
        private const val ALLOCATION_SHORT = 0
        private const val ALLOCATION_LONG = 1
        private const val ALLOCATION_INLINE = 3
        private const val EXTENT_RECORDED = 0
        private const val EXTENT_CONTINUATION = 3
        private const val FILE_IDENTIFIER_BYTES = 38
        private const val FLAG_DIRECTORY = 0x02
        private const val FLAG_DELETED = 0x04
        private const val FLAG_PARENT = 0x08

        // Limits for damaged or hostile images. A 100 GB file in the 1 MB pieces of a 3D disc needs 100 000 extents,
        // and at least 126 of them fit in a continuation block.
        private const val MAX_VOLUME_DESCRIPTORS = 256
        private const val MAX_PARTITIONS = 8
        private const val MAX_DEPTH = 8
        private const val MAX_DIRECTORY_BYTES = 4 shl 20
        private const val MAX_EXTENTS = 250_000
        private const val MAX_CONTINUATIONS = 4_000
        private const val MAX_FILE_BYTES = 1L shl 40

        /** Opens the file system of the image behind [reader]. */
        @Throws(IOException::class)
        fun open(reader: ImageReader): UdfImage = UdfImage(reader).apply { mount() }

        /** Looks at the first [RECOGNITION_BYTES] of something for the volume recognition area of a disc image. */
        fun recognize(head: ByteArray): Kind {
            var kind = Kind.NONE
            var at = 16 * BLOCK
            while (at + 6 <= minOf(head.size, RECOGNITION_BYTES)) {
                when (String(head, at + 1, 5, Charsets.ISO_8859_1)) {
                    "NSR02", "NSR03" -> return Kind.UDF
                    "CD001" -> kind = Kind.ISO9660
                    "BEA01", "BOOT2", "CDW02", "TEA01" -> Unit
                    else -> return kind
                }
                at += BLOCK
            }
            return kind
        }

        private fun damaged(message: String): Nothing = throw UdfException(UdfException.Reason.DAMAGED, message)
        private fun unsupported(message: String): Nothing = throw UdfException(UdfException.Reason.UNSUPPORTED, message)
    }
}
