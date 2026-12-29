package com.nuvio.tv.xr.disc

import android.net.Uri
import android.util.Log
import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsPayloadReader
import com.nuvio.tv.ui.screens.player.BlurayClipInfo
import com.nuvio.tv.xr.mvstereo.MvStereoInfo
import com.nuvio.tv.xr.mvstereo.MvStereoTrackOutput
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.xr.bitstream.disc.DependentViewDemuxer
import com.nuvio.xr.bitstream.disc.DependentViewReader
import com.nuvio.xr.bitstream.disc.withoutDelimiters
import com.nuvio.xr.bitstream.h264.OffsetTimeline
import java.io.ByteArrayOutputStream
import java.io.EOFException

/**
 * 3D for Blu-ray clips (hook H38): gives the clip's H.264 access units both views and passes them to
 * [MvStereoTrackOutput], which turns them into the frames of both eyes. The second view comes from its own clip on the
 * disc ([separate]), from a second PID of the same clip, or is in the stream already. Every other clip is passed
 * through from its first picture on. One per extractor; loader thread only.
 */
@UnstableApi
internal class ClipStereo(private val separate: SeparateView?) : XrDiscHooks.ClipStereo {
    private val pairing = ViewPairing()
    private var clock: TimestampAdjuster? = null
    private var sameClip: SecondPidReader? = null
    private var video: VideoOutput? = null

    override fun payloadReaders(delegate: TsPayloadReader.Factory): TsPayloadReader.Factory = object : TsPayloadReader.Factory {
        override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = delegate.createInitialPayloadReaders()

        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? = when {
            streamType == DependentViewDemuxer.STREAM_TYPE_MVC && separate == null ->
                PesReader(SecondPidReader(pairing).also { sameClip = it })
            streamType == DependentViewDemuxer.STREAM_TYPE_AVC && separate != null ->
                delegate.createPayloadReader(streamType, esInfo)?.let(::ClockTap)
            else -> clipTrackReader(streamType, esInfo) ?: delegate.createPayloadReader(streamType, esInfo)
        }
    }

    /** Learns the clock that the base view's times are on, to put the other clip's on the same. */
    private inner class ClockTap(private val delegate: TsPayloadReader) : TsPayloadReader by delegate {
        override fun init(timestampAdjuster: TimestampAdjuster, extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            clock = timestampAdjuster
            delegate.init(timestampAdjuster, extractorOutput, idGenerator)
        }
    }

    override fun wrap(extractor: Extractor): Extractor = object : Extractor {
        override fun sniff(input: ExtractorInput) = extractor.sniff(input)

        override fun init(output: ExtractorOutput) = extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val track = output.track(id, type)
                if (type != C.TRACK_TYPE_VIDEO) return track
                val known = video ?: return VideoOutput(track, id).also { video = it }
                return if (known.trackId == id) known else track // A picture-in-picture track.
            }

            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })

        // The second view is read here rather than as the base view's pictures arrive: a failed request then leaves the
        // extractor between two reads, where the loader can try again.
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            video?.pump(atEnd = false)
            val result = extractor.read(input, seekPosition)
            // Not with a jump on its way, which a failure here would lose.
            if (result != Extractor.RESULT_SEEK) video?.pump(atEnd = result == Extractor.RESULT_END_OF_INPUT)
            return result
        }

        override fun seek(position: Long, timeUs: Long) {
            pairing.clear()
            sameClip?.seek()
            separate?.onSeek(position)
            video?.onSeek()
            extractor.seek(position, timeUs)
        }

        override fun release() {
            extractor.release()
            separate?.release()
        }

        override fun getUnderlyingImplementation(): Extractor = extractor.underlyingImplementation
    }

    private enum class Mode { UNDECIDED, PLAIN, STEREO }

    private inner class VideoOutput(private val track: TrackOutput, val trackId: Int) : TrackOutput {
        private var mode = Mode.UNDECIDED
        private var format: Format? = null
        private var buffer = ByteArray(512 * 1024)
        private var filled = 0
        private val scratch = ParsableByteArray()
        private var stereo: MvStereoTrackOutput? = null
        private var paired = false
        private var missing = 0
        private var pairs = 0L
        private var singles = 0L

        override fun durationUs(durationUs: Long) = track.durationUs(durationUs)

        override fun format(format: Format) {
            this.format = format
            if (mode == Mode.UNDECIDED && format.sampleMimeType != MimeTypes.VIDEO_H264) becomePlain()
            else if (mode == Mode.PLAIN) track.format(format)
            else stereo?.format(withBaseEye(format))
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            if (mode == Mode.PLAIN) return track.sampleData(input, length, allowEndOfInput, sampleDataPart)
            if (isTooLong(length)) return sampleData(input, length, allowEndOfInput, sampleDataPart)
            ensureCapacity(length)
            val read = input.read(buffer, filled, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return read
                throw EOFException()
            }
            filled += read
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (mode == Mode.PLAIN) return track.sampleData(data, length, sampleDataPart)
            if (isTooLong(length)) return sampleData(data, length, sampleDataPart)
            ensureCapacity(length)
            data.readBytes(buffer, filled, length)
            filled += length
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (mode == Mode.PLAIN) return track.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            // The H.264 reader ends a sample when it has seen the start of the next one: [offset] bytes follow it.
            val end = filled - offset
            if (size > end) {
                val kept = minOf(offset, filled)
                System.arraycopy(buffer, filled - kept, buffer, 0, kept)
                filled = kept
                return
            }
            val sample = buffer.copyOfRange(end - size, end)
            if (mode == Mode.UNDECIDED && !becomeStereo(sample)) {
                becomePlain()
                return track.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            }
            System.arraycopy(buffer, end, buffer, 0, offset)
            filled = offset
            val unit = BaseUnit(timeUs, flags, sample)
            if (paired) pairing.addBase(unit) else write(unit, null)
        }

        private fun becomeStereo(first: ByteArray): Boolean {
            val format = format ?: return false
            paired = separate != null || sameClip != null
            if (!paired && !holdsSecondView(first)) return false
            mode = Mode.STEREO
            // A track that ends up in 2D must not say that its pictures are interleaved.
            stereo = MvStereoTrackOutput(PlainWhen2D(track), trackId, offsets = OffsetTimeline(separate?.subtitleOffsets)).also { it.format(withBaseEye(format)) }
            Log.i(TAG, "3D clip: second view ${if (separate != null) "in ${separate.name}" else if (paired) "on its own PID" else "in the same stream"}")
            return true
        }

        private fun becomePlain() {
            mode = Mode.PLAIN
            format?.let(track::format)
            if (filled > 0) {
                scratch.reset(buffer, filled)
                track.sampleData(scratch, filled)
            }
            buffer = ByteArray(0)
            filled = 0
        }

        private fun withBaseEye(format: Format): Format =
            if (separate?.baseIsRight == true) format.buildUpon().setStereoMode(C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY).build() else format

        fun onSeek() {
            filled = 0
            missing = 0
            stereo?.onSeek()
        }

        /** Passes on what is complete, reading as much of the second view's clip as that takes. */
        fun pump(atEnd: Boolean) {
            if (!paired) return
            if (atEnd && separate == null) {
                sameClip?.finish()
                pairing.dependentEnded = true
            }
            while (paired) {
                when (val next = pairing.next()) {
                    is ViewPairing.Result.Pair -> {
                        missing = 0
                        if (pairs++ == 0L) Log.i(TAG, "3D clip: views paired from ${next.base.timeUs / 1000} ms")
                        write(next.base, next.dependent)
                    }
                    is ViewPairing.Result.Single -> dropSingle(next.base)
                    null -> if (pairing.waiting == null || separate?.readMore(pairing, clock, mayWait = !atEnd && !pairing.isFarAhead) != true) return
                }
            }
        }

        /** A picture without its second view can't be shown in 3D: the picture stands until the next key frame. */
        private fun dropSingle(unit: BaseUnit) {
            singles++
            if (missing++ == 0) {
                Log.w(TAG, "3D clip: no second view at ${unit.timeUs / 1000} ms (pairs=$pairs singles=$singles)")
                stereo?.onSeek()
            }
            if (missing < MAX_MISSING) return
            Log.w(TAG, "3D clip: second view lost, on in 2D")
            paired = false
            separate?.release()
            write(unit, null)
            while (true) {
                val held = pairing.waiting ?: break
                pairing.dependentEnded = true
                pairing.next()
                write(held, null)
            }
        }

        private fun write(unit: BaseUnit, dependent: ByteArray?) {
            val output = stereo ?: return
            scratch.reset(unit.data)
            output.sampleData(scratch, unit.data.size)
            if (dependent != null) {
                scratch.reset(dependent)
                output.sampleData(scratch, dependent.size)
            }
            output.sampleMetadata(unit.timeUs, unit.flags, unit.data.size + (dependent?.size ?: 0), 0, null)
        }

        /** A picture that never ends, in a damaged stream: passed through, or in 3D left out. [filled] is then 0. */
        private fun isTooLong(more: Int): Boolean {
            if (filled == 0 || filled.toLong() + more <= MAX_UNIT_BYTES) return false
            if (mode == Mode.UNDECIDED) becomePlain() else filled = 0
            return true
        }

        private fun ensureCapacity(more: Int) {
            if (filled + more > buffer.size) buffer = buffer.copyOf(maxOf(filled + more, buffer.size * 2))
        }
    }

    /** Takes the base view's eye out of the format of a track that [MvStereoTrackOutput] left as it was. */
    private class PlainWhen2D(private val track: TrackOutput) : TrackOutput by track {
        override fun format(format: Format) =
            track.format(if (MvStereoInfo.from(format) != null || format.stereoMode == Format.NO_VALUE) format else format.buildUpon().setStereoMode(Format.NO_VALUE).build())

        override fun durationUs(durationUs: Long) = track.durationUs(durationUs)
    }

    /** The second view on another PID of the same clip. */
    private class SecondPidReader(private val pairing: ViewPairing) : ElementaryStreamReader {
        private val unit = ByteArrayOutputStream(256 * 1024)
        private var unitTimeUs = C.TIME_UNSET

        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) = Unit

        override fun seek() {
            unit.reset()
            unitTimeUs = C.TIME_UNSET
        }

        /** A packet without a time goes on with the access unit before it. */
        override fun packetStarted(pesTimeUs: Long, flags: Int) {
            if (pesTimeUs == C.TIME_UNSET) return
            finish()
            unitTimeUs = pesTimeUs
        }

        override fun consume(data: ParsableByteArray) {
            if (unit.size() > MAX_UNIT_BYTES) seek()
            if (unitTimeUs != C.TIME_UNSET) unit.write(data.data, data.position, data.bytesLeft())
            data.skipBytes(data.bytesLeft())
        }

        override fun packetFinished(isEndOfInput: Boolean) = Unit

        fun finish() {
            if (unitTimeUs != C.TIME_UNSET && unit.size() > 0) pairing.addDependent(unitTimeUs, withoutDelimiters(unit.toByteArray()))
            seek()
        }
    }

    companion object {
        const val TAG = "XrDisc"

        /** About two seconds of pictures. */
        private const val MAX_MISSING = 48

        /** Many times the largest picture of a Blu-ray. */
        private const val MAX_UNIT_BYTES = 32 shl 20

        /** An MVC slice (NAL unit type 20) or subset SPS (15) in an access unit. */
        fun holdsSecondView(unit: ByteArray): Boolean {
            for (i in 0 until unit.size - 3) {
                if (unit[i + 2].toInt() == 1 && unit[i].toInt() == 0 && unit[i + 1].toInt() == 0) {
                    val type = unit[i + 3].toInt() and 0x1F
                    if (type == 20 || type == 15) return true
                }
            }
            return false
        }
    }
}

/** The second view's own clip on a disc, next to an extractor for the base view's. */
@UnstableApi
internal class SeparateView private constructor(
    val name: String,
    val baseIsRight: Boolean,
    /** See [StereoClip.subtitleOffsets]. */
    val subtitleOffsets: Map<Int, OffsetTimeline.PgOffset>?,
    private val reader: DependentViewReader,
    private val baseLength: Long,
    private val baseEntries: BlurayClipInfo.EntryPoints?,
    private val entries: BlurayClipInfo.EntryPoints?,
    private val durationMs: Long
) {
    private var basePosition = 0L
    private var started = false

    /** [position]: in the base clip's 188-byte packets, where the extractor reads on. */
    fun onSeek(position: Long) {
        basePosition = position
        started = false
        reader.forget()
    }

    fun release() = reader.release()

    /** Reads a portion into [pairing]. False when the base view has to be read on first. */
    fun readMore(pairing: ViewPairing, clock: TimestampAdjuster?, mayWait: Boolean): Boolean {
        val first = pairing.waiting ?: return false
        val offsetUs = clock?.timestampOffsetUs?.takeIf { it != C.TIME_UNSET } ?: return false
        if (!started) {
            start(TimestampAdjuster.usToNonWrappedPts(first.timeUs - offsetUs))
            started = true
        } else {
            when (reader.step(mayWait)) {
                DependentViewReader.Step.DATA -> Unit
                DependentViewReader.Step.WAIT -> return false
                DependentViewReader.Step.END -> pairing.dependentEnded = true
            }
        }
        while (true) {
            val unit = reader.poll() ?: break
            pairing.addDependent(TimestampAdjuster.ptsToUs(unit.pts) + offsetUs, unit.data)
        }
        return true
    }

    private fun start(pts: Long) {
        val hint = when {
            basePosition == 0L -> 0L
            baseEntries == null || entries == null -> null
            else -> baseEntries.positions.binarySearch(basePosition).takeIf { it >= 0 }?.let { index ->
                val timeUs = baseEntries.timesUs[index] + ENTRY_TOLERANCE_US
                val at = entries.timesUs.binarySearch(timeUs).let { if (it >= 0) it else -it - 2 }
                entries.positions.getOrNull(at)?.let { it / TS_PACKET * DependentViewDemuxer.PACKET }
            }
        }
        reader.startAt(pts, hint, (basePosition / TS_PACKET * DependentViewDemuxer.PACKET).toDouble() / baseLength, durationMs * 90)
        Log.i(ClipStereo.TAG, "second view from ${pts / 90} ms (hint=$hint)")
    }

    companion object {
        private const val TS_PACKET = 188L
        private const val ENTRY_TOLERANCE_US = 6_000L

        fun open(uri: Uri, disc: IsoDisc, clip: StereoClip, sources: DataSource.Factory): SeparateView? {
            val file = disc.file(clip.dependentPath) ?: return null
            val base = disc.file(uri.path.orEmpty()) ?: return null
            val opener = ImageRangeOpener(disc.address, sources)
            return SeparateView(
                name = file.name,
                baseIsRight = clip.baseIsRight,
                subtitleOffsets = clip.subtitleOffsets,
                reader = DependentViewReader(file, disc.cache, opener, clip.skipped),
                baseLength = base.length,
                baseEntries = BlurayClipInfo.info(uri, sources).entryPoints,
                entries = BlurayClipInfo.info(uri.buildUpon().path("/" + clip.dependentPath).build(), sources).entryPoints,
                durationMs = clip.durationMs
            )
        }
    }
}
