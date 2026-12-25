package com.nuvio.tv.xr.audio

import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.xr.detect.NameTokens

/**
 * Which channel of a track is what: [components] holds the track's channel of each ambisonic component in ACN order (SN3D),
 * [stereo] the channels of the left and right sound that does not turn with the picture, or nothing.
 * Orders above [MAX_ORDER] are played with their first components, which are a sound field of a lower order.
 */
internal data class AmbisonicLayout(val channelCount: Int, val components: List<Int>, val stereo: List<Int>) {
    val order: Int get() = orderOf(components.size)!!

    companion object {
        const val MAX_ORDER = 3
        private const val MAX_CHANNELS = 64

        /** The order of a sound field with [components] channels, null if there is none. */
        fun orderOf(components: Int): Int? = (0..7).firstOrNull { (it + 1) * (it + 1) == components }

        /**
         * [channelCount] channels, component `i` being channel `map[i]`: a whole sound field, or one with stereo behind it.
         * Null when it is neither.
         */
        fun of(channelCount: Int, map: List<Int> = List(maxOf(channelCount, 0)) { it }): AmbisonicLayout? {
            if (channelCount !in 4..MAX_CHANNELS || map.sorted() != List(channelCount) { it }) return null
            val count = listOf(channelCount, channelCount - 2).firstOrNull { (orderOf(it) ?: 0) >= 1 } ?: return null
            val used = minOf(count, (MAX_ORDER + 1) * (MAX_ORDER + 1))
            return AmbisonicLayout(channelCount, map.take(used), map.drop(count))
        }
    }
}

/** P5.4: says that an audio track is a sound field. Travels from the extractor to the audio sink in [Format.metadata]. */
@UnstableApi
internal data class AmbisonicTag(val layout: AmbisonicLayout, val source: String) : Metadata.Entry {

    fun addTo(format: Format): Format = format.buildUpon()
        .setMetadata(format.metadata?.copyWithAppendedEntries(this) ?: Metadata(this))
        .build()

    companion object {
        fun of(format: Format): AmbisonicTag? {
            val metadata = format.metadata ?: return null
            return (0 until metadata.length()).firstNotNullOfOrNull { metadata.get(it) as? AmbisonicTag }
        }

        /** The track's own signs (Opus mapping family), then its file's [name]. Without a tag it stays plain surround. */
        fun recognise(format: Format, name: String?): AmbisonicTag? {
            if (format.sampleMimeType == MimeTypes.AUDIO_OPUS) {
                format.initializationData.firstOrNull()?.let(::fromOpusHead)?.let { return it }
            }
            return fromName(format.channelCount, name)
        }

        private const val OPUS_CHANNELS = 9
        private const val OPUS_FAMILY = 18

        /** `OpusHead`: channel mapping family 2 (ambisonics) or 3 (the same, matrixed; the decoder undoes that). RFC 8486. */
        fun fromOpusHead(head: ByteArray): AmbisonicTag? {
            if (head.size <= OPUS_FAMILY || String(head, 0, 8, Charsets.ISO_8859_1) != "OpusHead") return null
            val family = head[OPUS_FAMILY].toInt()
            if (family != 2 && family != 3) return null
            return AmbisonicLayout.of(head[OPUS_CHANNELS].toInt() and 0xFF)?.let { AmbisonicTag(it, "Opus family $family") }
        }

        private val AMBISONIC_WORDS = setOf("AMBIX", "AMBISONIC", "AMBISONICS")
        private val OTHER_ORDER_WORDS = setOf("FUMA", "BFORMAT")

        /**
         * A weak sign. Four or six channels are quad or 5.1 unless the name says "ambix" / "ambisonic"; 9, 11, 16 and 18 are
         * no usual loudspeaker layout, so a VR name is enough there. The old FuMa order is not supported.
         */
        fun fromName(channelCount: Int, name: String?): AmbisonicTag? {
            if (name.isNullOrEmpty() || channelCount == Format.NO_VALUE) return null
            val layout = AmbisonicLayout.of(channelCount) ?: return null
            val words = NameTokens.tokenize(name)
            if (words.any { it in OTHER_ORDER_WORDS }) return null
            val said = words.any { it in AMBISONIC_WORDS }
            val vr = layout.order >= 2 && NameTokens.scan(name).any { it.projectionRank >= 1 }
            return if (said || vr) AmbisonicTag(layout, "name") else null
        }

        /**
         * The `SA3D` box of an MP4 sample entry (google/spatial-media, "Spatial Audio RFC"), [body] without the box header.
         * Only ACN order and SN3D exist in version 0; anything else is not ours.
         */
        fun fromSa3d(body: ByteArray): AmbisonicTag? {
            if (body.size < 12) return null
            fun u32(at: Int) = (0..3).fold(0L) { v, i -> (v shl 8) or (body[at + i].toLong() and 0xFF) }
            val type = body[1].toInt() and 0x7F  // the top bit: with head-locked stereo; the channel count says the same
            val order = u32(2)
            if (body[0].toInt() != 0 || type != 0 || body[6].toInt() != 0 || body[7].toInt() != 0) return null
            val channels = u32(8)
            if (channels !in 4..64 || body.size < 12 + 4 * channels) return null
            val map = List(channels.toInt()) { u32(12 + 4 * it).toInt() }
            val components = (order + 1) * (order + 1)
            if (order !in 1..7 || (components != channels && components + 2 != channels)) return null
            return AmbisonicLayout.of(channels.toInt(), map)?.let { AmbisonicTag(it, "SA3D") }
        }
    }
}

