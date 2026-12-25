package com.nuvio.tv.xr.audio

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import com.nuvio.xr.runtime.XrLog

/**
 * P5.4: finds the ambisonic audio tracks of one file while its extractor reads it and puts an [AmbisonicTag] on their
 * formats. Media3 drops an MP4's `SA3D` box, so the box is taken from the bytes on their way into the parser, which reads
 * each box with one `readFully` behind its 8-byte header. Loader thread only.
 */
@UnstableApi
internal class AmbisonicTagger {
    /** The file's name, a weak sign ([AmbisonicTag.fromName]); set before the first read. */
    var name: String? = null

    private var trackId = 0
    private val tagged = HashMap<Int, AmbisonicTag>()

    /** `data[offset, offset + length)` was just read into an array that may start with the box header. */
    fun onRead(data: ByteArray, offset: Int, length: Int) {
        if (offset != HEADER || length < 16) return
        when (int(data, 4)) {
            // Version 1 has 64-bit times in front of the ID.
            TKHD -> trackId = int(data, HEADER + if (data[HEADER].toInt() == 1) 20 else 12)
            STSD -> {
                tagged.remove(trackId)
                val end = offset + length
                // The box is a child of a sample entry; where the children start depends on the entry's version.
                for (at in offset + 8..end - 8) {
                    if (int(data, at + 4) != SA3D) continue
                    val size = int(data, at)
                    if (size < 8 || size > end - at) continue
                    val tag = AmbisonicTag.fromSa3d(data.copyOfRange(at + 8, at + size))
                    if (tag == null) XrLog.w(COMPONENT, "unknown SA3D box, played as plain surround", "track" to trackId, "size" to size)
                    else tagged[trackId] = tag
                    return
                }
            }
        }
    }

    fun wrap(output: TrackOutput): TrackOutput = object : ForwardingTrackOutput(output) {
        override fun format(format: Format) {
            super.format(tag(format))
        }
    }

    fun tag(format: Format): Format {
        val tag = format.id?.toIntOrNull()?.let { tagged[it] } ?: AmbisonicTag.recognise(format, name) ?: return format
        XrLog.i(COMPONENT, "ambisonic track", "id" to format.id, "mime" to format.sampleMimeType, "channels" to tag.layout.channelCount,
            "order" to tag.layout.order, "stereo" to tag.layout.stereo.isNotEmpty(), "source" to tag.source)
        return tag.addTo(format)
    }

    private fun int(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
        ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

    private companion object {
        const val COMPONENT = "spatial"
        const val HEADER = 8
        const val TKHD = 0x746b6864
        const val STSD = 0x73747364
        const val SA3D = 0x53413344
    }
}
