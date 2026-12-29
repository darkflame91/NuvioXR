package com.nuvio.tv.xr.disc

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsPayloadReader
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Readers for the Blu-ray stream types that upstream's factory leaves out (hook H38); null for all others.
 *
 * Secondary audio (Dolby Digital Plus 0xA1, DTS 0xA2) stays out on purpose: it is a commentary without the film's own
 * sound, made to be mixed over it, and nothing in the stream says so to somebody who picks it as a track.
 */
@UnstableApi
internal fun clipTrackReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? = when (streamType) {
    0x80 -> PesReader(LpcmReader(esInfo.language, esInfo.roleFlags))
    0x84 -> PesReader(DolbyPlusReader(esInfo.language, esInfo.roleFlags))
    0xEA -> PesReader(Vc1Reader())
    else -> null
}

/** Collects PES packets whole and names the track. */
@UnstableApi
internal abstract class PacketReader(private val trackType: Int) : ElementaryStreamReader {
    protected lateinit var output: TrackOutput
    protected lateinit var formatId: String
    protected var data = ByteArray(16 * 1024)
    protected var filled = 0
    /** Of the packet being read; [C.TIME_UNSET] when it has none. */
    protected var packetTimeUs = C.TIME_UNSET

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        formatId = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, trackType)
    }

    override fun seek() {
        filled = 0
        packetTimeUs = C.TIME_UNSET
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        packetTimeUs = pesTimeUs
    }

    override fun consume(data: ParsableByteArray) {
        val length = data.bytesLeft()
        // A packet without an end, in a damaged stream: the rest of it is left out.
        if (filled + length > MAX_BYTES) return data.skipBytes(length)
        if (filled + length > this.data.size) this.data = this.data.copyOf(maxOf(this.data.size * 2, filled + length))
        data.readBytes(this.data, filled, length)
        filled += length
    }

    protected fun write(sample: ByteArray, length: Int, timeUs: Long, flags: Int = C.BUFFER_FLAG_KEY_FRAME) {
        output.sampleData(ParsableByteArray(sample, length), length)
        output.sampleMetadata(timeUs, flags, length, 0, null)
    }

    private companion object {
        const val MAX_BYTES = 8 shl 20
    }
}

/**
 * Uncompressed Blu-ray sound. A packet is a 4-byte header (size, channel assignment and rate, sample size) and
 * big-endian samples, with a silent channel added to odd counts. Written as little-endian PCM of 16 or 24 bits in
 * Android's channel order. Android derives the speakers from the channel count alone, so a layout that shares its count
 * with another one is widened to one that Android knows.
 */
@UnstableApi
internal class LpcmReader(private val language: String?, private val roleFlags: Int) : PacketReader(C.TRACK_TYPE_AUDIO) {
    private var header = -1
    private var layout = STEREO
    private var sampleRate = 0
    private var sampleBytes = 0
    private var nextTimeUs = C.TIME_UNSET
    private var pcm = ByteArray(0)

    override fun seek() {
        super.seek()
        nextTimeUs = C.TIME_UNSET
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        super.packetStarted(pesTimeUs, flags)
        filled = 0
    }

    override fun packetFinished(isEndOfInput: Boolean) {
        val length = filled
        filled = 0
        if (length <= HEADER || !readHeader()) return
        val stored = layout.stored + (layout.stored and 1)
        val frames = (length - HEADER) / (stored * sampleBytes)
        val timeUs = if (packetTimeUs != C.TIME_UNSET) packetTimeUs else nextTimeUs
        if (frames == 0 || timeUs == C.TIME_UNSET) return
        nextTimeUs = timeUs + frames * C.MICROS_PER_SECOND / sampleRate

        val size = frames * layout.order.size * sampleBytes
        if (pcm.size < size) pcm = ByteArray(size)
        var to = 0
        for (frame in 0 until frames) {
            val from = HEADER + frame * stored * sampleBytes
            for (channel in layout.order) {
                var sample = if (channel == SILENT) 0 else sample(from + channel * sampleBytes)
                if (channel == layout.shared) sample = (sample * SHARE).roundToInt()
                for (byte in 0 until sampleBytes) pcm[to++] = (sample shr (8 * byte)).toByte()
            }
        }
        write(pcm, size, timeUs)
    }

    /** Big-endian and signed. 20-bit samples are stored as 24 bits. */
    private fun sample(at: Int): Int {
        var value = data[at].toInt()
        for (i in 1 until sampleBytes) value = (value shl 8) or (data[at + i].toInt() and 0xFF)
        return value
    }

    /** False when the header, or the stream, is not one that a Blu-ray can have. */
    private fun readHeader(): Boolean {
        val header = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xC0)
        if (header == this.header) return true
        val layout = LAYOUTS[header shr 12] ?: return false
        val rate = when ((header shr 8) and 0xF) { 1 -> 48_000; 4 -> 96_000; 5 -> 192_000; else -> return false }
        val bytes = when ((header shr 6) and 3) { 0 -> return false; 1 -> 2; else -> 3 }
        this.header = header
        this.layout = layout
        sampleRate = rate
        sampleBytes = bytes
        output.format(
            Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(if (bytes == 2) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_24BIT)
                .setChannelCount(layout.order.size).setSampleRate(rate).setLanguage(language).setRoleFlags(roleFlags).build()
        )
        return true
    }

    /**
     * [stored]: the channels in the stream. [order]: for each channel of the output, the stored one.
     * [shared]: a single rear channel that goes to both rear speakers, at equal power.
     */
    private class Layout(val stored: Int, val order: IntArray, val shared: Int = NONE)

    private companion object {
        const val HEADER = 4
        const val SILENT = -1
        const val NONE = -2
        val SHARE = sqrt(0.5)
        val STEREO = Layout(2, intArrayOf(0, 1))

        /** By channel assignment. Android's orders: 4 = L R Ls Rs, 5 = L R C Ls Rs, 6 = L R C LFE Ls Rs, 8 = L R C LFE Lb Rb Ls Rs. */
        val LAYOUTS = arrayOfNulls<Layout>(16).also {
            it[1] = Layout(1, intArrayOf(0))
            it[3] = STEREO
            it[4] = Layout(3, intArrayOf(0, 1, 2)) // L R C
            it[5] = Layout(3, intArrayOf(0, 1, 2, 2), shared = 2) // L R S
            it[6] = Layout(4, intArrayOf(0, 1, 2, 3, 3), shared = 3) // L R C S
            it[7] = Layout(4, intArrayOf(0, 1, 2, 3)) // L R Ls Rs
            it[8] = Layout(5, intArrayOf(0, 1, 2, 3, 4)) // L R C Ls Rs
            it[9] = Layout(6, intArrayOf(0, 1, 2, 5, 3, 4)) // L R C Ls Rs LFE
            it[10] = Layout(7, intArrayOf(0, 1, 2, SILENT, 4, 5, 3, 6)) // L R C Ls Lb Rb Rs
            it[11] = Layout(8, intArrayOf(0, 1, 2, 7, 4, 5, 3, 6)) // L R C Ls Lb Rb Rs LFE
        }
    }
}

/**
 * Dolby Digital Plus as Blu-ray's main audio. An access unit is one independent frame and the dependent frames after it
 * that hold more channels; media3's own reader takes each frame for a sample of its own.
 *
 * On pressed discs the first frame is plain AC-3, a complete 5.1 mix, and the dependent ones turn it into 7.1. That mix
 * alone is played: the headset's output is stereo, and every decoder takes it.
 */
@UnstableApi
internal class DolbyPlusReader(private val language: String?, private val roleFlags: Int) : PacketReader(C.TRACK_TYPE_AUDIO) {
    private var format: Format? = null
    /** Where the packet being read starts in [data]; its time belongs to the first unit from there on. */
    private var packetStart = 0
    private var unit = ByteArray(8 * 1024)
    private var unitLength = 0
    private var unitTimeUs = C.TIME_UNSET
    private var info: Ac3Util.SyncFrameInfo? = null
    private var extraChannels = 0
    private var takesDependents = false
    private var nextTimeUs = C.TIME_UNSET

    override fun seek() {
        super.seek()
        packetStart = 0
        unitLength = 0
        takesDependents = false
        nextTimeUs = C.TIME_UNSET
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        super.packetStarted(pesTimeUs, flags)
        packetStart = filled
    }

    override fun packetFinished(isEndOfInput: Boolean) {
        var at = 0
        while (at + FRAME_HEADER <= filled) {
            val size = if (data[at] == 0x0B.toByte() && data[at + 1] == 0x77.toByte()) {
                Ac3Util.parseAc3SyncframeSize(data.copyOfRange(at, at + FRAME_HEADER))
            } else 0
            if (size < FRAME_HEADER) {
                at++
                continue
            }
            if (at + size > filled) break
            readFrame(at, size)
            at += size
        }
        System.arraycopy(data, at, data, 0, filled - at)
        filled -= at
        packetTimeUs = C.TIME_UNSET
        if (isEndOfInput) writeUnit()
    }

    private fun readFrame(at: Int, size: Int) {
        val isPlus = (data[at + 5].toInt() and 0xFF) shr 3 > 10
        val streamType = if (isPlus) (data[at + 2].toInt() and 0xFF) shr 6 else 0
        if (streamType == DEPENDENT) {
            if (takesDependents) {
                extraChannels += extraChannels(at, size)
                append(at, size)
            }
            return
        }
        // Another programme in the same stream, or a reserved type; with the frames that depend on it.
        if (streamType == 3 || isPlus && (data[at + 2].toInt() shr 3) and 7 != 0) {
            takesDependents = false
            return
        }
        writeUnit()
        // Fails on sample rates that don't exist.
        info = runCatching { Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(data.copyOfRange(at, at + size).copyOf(maxOf(size, 128)))) }.getOrNull()
        takesDependents = isPlus && info != null
        if (info == null) return
        unitTimeUs = if (packetTimeUs != C.TIME_UNSET && at >= packetStart) packetTimeUs.also { packetTimeUs = C.TIME_UNSET } else nextTimeUs
        append(at, size)
        // Nothing is added to plain AC-3. Waiting for the next unit would lose a clip's last one: a packet with a length
        // ends without word of the end of the input.
        if (!isPlus) writeUnit()
    }

    private fun append(at: Int, size: Int) {
        if (unitLength + size > unit.size) unit = unit.copyOf(maxOf(unit.size * 2, unitLength + size))
        System.arraycopy(data, at, unit, unitLength, size)
        unitLength += size
    }

    private fun writeUnit() {
        val info = info
        if (unitLength > 0 && info != null && unitTimeUs != C.TIME_UNSET) {
            val channels = minOf(info.channelCount + extraChannels, MAX_CHANNELS)
            val last = format
            if (last == null || last.channelCount != channels || last.sampleRate != info.sampleRate || last.sampleMimeType != info.mimeType) {
                format = Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(info.mimeType)
                    .setChannelCount(channels).setSampleRate(info.sampleRate).setLanguage(language).setRoleFlags(roleFlags)
                    .setPeakBitrate(info.bitrate).build().also(output::format)
            }
            write(unit, unitLength, unitTimeUs)
            nextTimeUs = unitTimeUs + info.sampleCount * C.MICROS_PER_SECOND / info.sampleRate
        }
        unitLength = 0
        extraChannels = 0
    }

    /** The speakers a dependent frame adds to a 5.1 mix, from its channel map (ETSI TS 102 366, E.1.3.1.8). */
    private fun extraChannels(at: Int, size: Int): Int {
        val bits = ParsableBitArray(data.copyOfRange(at, at + size).copyOf(maxOf(size, 16)))
        bits.skipBits(16 + 2 + 3 + 11 + 4)
        val mode = bits.readBits(3)
        bits.skipBits(1 + 5)
        repeat(if (mode == 0) 2 else 1) {
            bits.skipBits(5)
            if (bits.readBit()) bits.skipBits(8)
        }
        if (!bits.readBit()) return 0
        val map = bits.readBits(16)
        return 2 * Integer.bitCount(map and PAIRS) + Integer.bitCount(map and SINGLES)
    }

    private companion object {
        const val FRAME_HEADER = 6
        const val DEPENDENT = 1
        const val MAX_CHANNELS = 8

        /** Lc/Rc, Lrs/Rrs, Lsd/Rsd, Lw/Rw, Lvh/Rvh, Lts/Rts; the map's first location is its highest bit. */
        val PAIRS = listOf(5, 6, 9, 10, 11, 13).sumOf { 0x8000 shr it }

        /** Cs, Ts, Cvh, LFE2. */
        val SINGLES = listOf(7, 8, 12, 14).sumOf { 0x8000 shr it }
    }
}

/** VC-1, so that the player knows of the picture: without the track a film is sound on a black screen, and no error. */
@UnstableApi
internal class Vc1Reader : PacketReader(C.TRACK_TYPE_VIDEO) {
    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        super.createTracks(extractorOutput, idGenerator)
        output.format(Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.VIDEO_VC1).build())
    }

    override fun packetFinished(isEndOfInput: Boolean) {
        // A picture per packet; those that a decoder can start with come with a sequence header (00 00 01 0F).
        val isStart = filled > 3 && data[2].toInt() == 1 && data[3].toInt() == 0x0F
        if (filled > 0 && packetTimeUs != C.TIME_UNSET) write(data, filled, packetTimeUs, if (isStart) C.BUFFER_FLAG_KEY_FRAME else 0)
        filled = 0
    }
}
