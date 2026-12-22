package com.nuvio.xr.bitstream.disc

/*
 * What a Blu-ray playlist (.mpls) says about 3D (P4.5d, notes:ARCHITECTURE-iso I7). Field layout from libbluray's
 * mpls_parse.c and extdata_parse.c (Copyright (C) 2009-2010 John Stebbins, LGPL-2.1-or-later), read as a reference; see
 * notes:OPEN_SOURCE.
 */

/** [dependentClips]: the clip id of the second view, by play item. [baseIsRight]: the base view is the right eye. */
class StereoPlaylist(val dependentClips: Map<Int, String>, val baseIsRight: Boolean) {
    companion object {
        private const val SUB_PATH_STEREO_VIDEO = 8
        private const val MAX_ITEMS = 1_000

        /** Never throws: a playlist that is cut short or contradicts itself says nothing about 3D. */
        fun parse(data: ByteArray): StereoPlaylist {
            val clips = LinkedHashMap<Int, String>()
            var baseIsRight = false
            try {
                val fields = Fields(data)
                if (!fields.text(0, 4).equals("MPLS")) return StereoPlaylist(clips, false)
                // AppInfoPlayList starts at 40; its flags follow the length, playback type and count, and the UO mask.
                if (fields.u32(40) in 14..200) baseIsRight = fields.u8(56) and 0x10 != 0
                readSubPaths(fields, playListSubPaths(fields), clips)
                readExtension(fields, clips)
            } catch (_: IndexOutOfBoundsException) {
            }
            return StereoPlaylist(clips, baseIsRight)
        }

        /** Position and number of the ordinary sub paths, after the play items. */
        private fun playListSubPaths(fields: Fields): Pair<Int, Int> {
            val list = fields.u32(8)
            val items = fields.u16(list + 6)
            var at = list + 10
            repeat(items) { at += 2 + fields.u16(at) }
            return at to fields.u16(list + 8)
        }

        /** The 3D sub paths are in extension data block 2.2, which players without 3D ignore. */
        private fun readExtension(fields: Fields, clips: MutableMap<Int, String>) {
            val start = fields.u32(16)
            if (start == 0 || fields.u32(start) == 0) return
            repeat(fields.u8(start + 11)) { i ->
                val entry = start + 12 + i * 12
                if (fields.u16(entry) == 2 && fields.u16(entry + 2) == 2) {
                    val block = start + fields.u32(entry + 4)
                    readSubPaths(fields, block + 6 to fields.u16(block + 4), clips)
                }
            }
        }

        private fun readSubPaths(fields: Fields, place: Pair<Int, Int>, clips: MutableMap<Int, String>) {
            var at = place.first
            repeat(minOf(place.second, MAX_ITEMS)) {
                val next = at + 4 + fields.u32(at)
                if (fields.u8(at + 5) == SUB_PATH_STEREO_VIDEO) {
                    var item = at + 10
                    repeat(fields.u8(at + 9)) { index ->
                        val clip = fields.text(item + 2, 5)
                        val playItem = fields.u16(item + 2 + 22)
                        if (clip.all { it in '0'..'9' }) clips.putIfAbsent(if (playItem in clips) index else playItem, clip)
                        item += 2 + fields.u16(item)
                    }
                }
                at = next
            }
        }

        private class Fields(private val b: ByteArray) {
            fun u8(at: Int) = b[at].toInt() and 0xFF
            fun u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
            fun u32(at: Int): Int = ((u16(at) shl 16) or u16(at + 2)).also { if (it < 0 || it > b.size) throw IndexOutOfBoundsException() }
            fun text(at: Int, length: Int) = String(b, at, length, Charsets.ISO_8859_1)
        }
    }
}
