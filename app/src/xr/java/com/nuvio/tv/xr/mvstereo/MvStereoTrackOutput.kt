package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.TrackOutput
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.h264.MvcRewriter
import com.nuvio.xr.bitstream.h264.OffsetTimeline
import com.nuvio.xr.bitstream.hevc.MvHevcRewriter
import com.nuvio.xr.runtime.XrLog
import java.io.EOFException
import java.nio.ByteBuffer

/**
 * The video [TrackOutput] between an extractor and its sample queue. MV-HEVC (`video/mv-hevc`) and H.264 MVC
 * (`video/avc` whose first sample carries NAL type 20 or 15, e.g. MakeMKV MKV) access units are rewritten by
 * `:xr-bitstream` into single-layer samples (base view, [copy picture,] second view) for a stock decoder; every other
 * track passes straight through.
 *
 * Rewritten samples carry the eye in their time's parity ([MvStereoTiming]) and the format carries [MvStereoInfo]. What
 * cannot be rewritten falls back to the original format and bytes (2D base view); a stream that was in 3D before gets
 * more chances at the next key picture ([restartAfterFailure]) and after the next seek. For MVC the second view's NAL
 * units are left out then (Quest 2's AVC decoder fails on them). Loader thread only.
 */
@UnstableApi
internal class MvStereoTrackOutput(
    private val downstream: TrackOutput,
    private val trackId: Int,
    private val loader: LoaderStats = LoaderStats(),
    /** Collects the subtitle depth values of an MVC stream; knows the playlist's table for a disc. */
    private val offsets: OffsetTimeline = OffsetTimeline(),
    /** Known once the container's sample entry was read, so asked late. */
    private val eyeViewsReversed: () -> Boolean = { false },
) : TrackOutput {

    /** [BASE_VIEW]: an MVC stream that cannot be rewritten; samples pass without the second view. */
    private enum class Mode { UNDECIDED, PASSTHROUGH, PROBE_AVC, REWRITE, BASE_VIEW }

    private val subtitleOffsets = MvSubtitleOffsets(offsets)
    private var mode = Mode.UNDECIDED
    private var codec: MvCodec? = null
    private var inputFormat: Format? = null
    /** Why this track is not rewritten (marks the formats passed on); null: it is, or it needs no rewrite. */
    private var fallbackReason: String? = null
    private var emittedSps: List<ByteArray>? = null
    private var hevc: MvHevcRewriter? = null
    private var mvc: MvcRewriter? = null
    private val leading = LeadingPictures()  // MV-HEVC; the MVC rewriter does this by itself
    /** MVC: nothing written since the rewriter was made. Its first output picture is an IDR picture, whatever it was made from. */
    private var atStart = true
    /** Access units rewritten since the rewriter was made. */
    private var sinceStart = 0
    /** Failures since the last seek or long good stretch ([restartAfterFailure]). */
    private var failures = 0
    /** 3D pictures were written, so the stream itself is one that can be rewritten. */
    private var worked = false
    /** Fell back to 2D after 3D had [worked]; [onSeek] tries again. */
    private var retryAfterSeek = false
    private val inBandSets = LinkedHashMap<ByteBuffer, ByteArray>()

    private var buffer = ByteArray(INITIAL_BUFFER)
    private var bufferLength = 0
    private val scratch = ParsableByteArray()
    private val startCode = ParsableByteArray(START_CODE)

    private var accessUnits = 0L
    private var outputSamples = 0L
    private var droppedLeading = 0L
    private var orphanSecondViews = 0L

    /** MVC: the base view of an access unit whose second view may still come with the next sample ([reframeMvc]). */
    private var carry: Access? = null

    private class Access(val nals: List<ByteArray>, val timeUs: Long, val flags: Int)

    /** The sample as it came, written through unchanged when it cannot be rewritten. */
    private class Original(val write: () -> Unit)

    /** Whether this track is being rewritten now (for tests and logs). */
    val rewriting: Boolean get() = mode == Mode.REWRITE

    override fun durationUs(durationUs: Long) = downstream.durationUs(durationUs)

    override fun format(sourceFormat: Format) {
        val format = com.nuvio.tv.xr.dovi.DoviFormats.normalise(sourceFormat)  // DV without a DV decoder
        val previous = inputFormat
        inputFormat = format
        when (mode) {
            Mode.PASSTHROUGH -> emit(format)
            Mode.BASE_VIEW -> emit(baseViewFormat(format))
            Mode.REWRITE -> {
                // A new sample description: its parameter sets go to the rewriter; the output format follows on change.
                if (previous == null || previous.initializationData != format.initializationData) {
                    val fed = feed(initNals(format))
                    if (fed !is ParseResult.Ok) fallback("format change: $fed", null)
                }
            }
            Mode.PROBE_AVC -> if (format.sampleMimeType != MimeTypes.VIDEO_H264) passThroughFrom(format)
            Mode.UNDECIDED -> when (format.sampleMimeType) {
                MimeTypes.VIDEO_MV_HEVC -> if (!start(MvCodec.MV_HEVC)) passThroughFrom(format)
                MimeTypes.VIDEO_H264 -> mode = Mode.PROBE_AVC  // format held until the first sample says MVC or not
                else -> passThroughFrom(format)
            }
        }
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!buffering()) {
            return downstream.sampleData(input, length, allowEndOfInput, sampleDataPart).also { if (it > 0) loader.videoBytes += it }
        }
        if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            fallback("sample data part $sampleDataPart", null, wholeSamples = false)
            return downstream.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        if (isTooLong(length)) return sampleData(input, length, allowEndOfInput, sampleDataPart)
        ensureCapacity(bufferLength + length)
        val read = input.read(buffer, bufferLength, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        bufferLength += read
        loader.videoBytes += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!buffering()) return downstream.sampleData(data, length, sampleDataPart)
        if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            fallback("sample data part $sampleDataPart", null, wholeSamples = false)
            return downstream.sampleData(data, length, sampleDataPart)
        }
        if (isTooLong(length)) return sampleData(data, length, sampleDataPart)
        ensureCapacity(bufferLength + length)
        data.readBytes(buffer, bufferLength, length)
        bufferLength += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        loader.accessUnits++
        if (!buffering()) return downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        if (cryptoData != null || (flags and C.BUFFER_FLAG_ENCRYPTED) != 0 || offset != 0 || size != bufferLength) {
            fallback("sample layout (encrypted=${cryptoData != null}, offset=$offset, size=$size/$bufferLength)", null, wholeSamples = false)
            return downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
        val started = System.nanoTime()
        // The sample stays in [buffer] until the next one starts; only its NAL units are copied out.
        bufferLength = 0
        onSample(NalFraming.splitAnnexB(buffer, size), size, timeUs, flags)
        loader.rewriteNs += System.nanoTime() - started
    }

    private fun onSample(nals: List<ByteArray>, size: Int, timeUs: Long, flags: Int) {
        if (mode == Mode.PROBE_AVC) {
            val format = inputFormat
            if (format == null || !looksLikeMvc(nals) || !start(MvCodec.MVC)) {
                if (format != null && looksLikeMvc(nals)) {
                    mode = Mode.BASE_VIEW
                    emit(baseViewFormat(format))
                    writeBaseView(nals, timeUs, flags)
                    return
                }
                if (format != null) emit(format)
                mode = Mode.PASSTHROUGH
                writeDownstream(buffer, size, timeUs, flags)
                return
            }
        }
        if (mode == Mode.BASE_VIEW) return writeBaseView(nals, timeUs, flags)
        if (codec != MvCodec.MVC) return rewrite(Original { writeDownstream(buffer, size, timeUs, flags) }, nals, timeUs, flags)
        for (au in reframeMvc(nals, timeUs, flags)) {
            if (mode == Mode.REWRITE) readOffsets(au)
            val original = Original { writeBaseView(au.nals, au.timeUs, au.flags) }
            if (mode == Mode.REWRITE) rewrite(original, au.nals, au.timeUs, au.flags) else original.write()
        }
    }

    private var offsetsFailed = false

    /** The subtitle depth values are optional, so reading them must never stop playback. */
    private fun readOffsets(au: Access) {
        runCatching { offsets.onAccessUnit(au.nals, au.timeUs) }.onFailure {
            if (!offsetsFailed) XrLog.w(COMPONENT, "subtitle depth values unreadable", throwable = it)
            offsetsFailed = true
        }
    }

    /**
     * MVC access units from MKV blocks. mkvmerge (not MVC-aware) ends a frame at the SEI in front of the second view,
     * so a block holds the previous picture's second view and then this picture's base view (MakeMKV blocks hold whole
     * access units). NAL units in front of the first base-view slice up to the last type 20 one complete the carried
     * access unit; one is passed on once it has type 20 slices after its base view, or when the next base view starts.
     * A second view with no carried base view (after a seek) is dropped.
     *
     * In front of a key picture mkvmerge puts its parameter sets before the previous picture's second view. An SPS
     * never lies within an access unit, so it tells.
     */
    private fun reframeMvc(nals: List<ByteArray>, timeUs: Long, flags: Int): List<Access> {
        val out = ArrayList<Access>(2)
        val firstBase = nals.indexOfFirst { avcType(it).let { t -> t == 1 || t == 5 } }
        val leadEnd = (0 until (if (firstBase < 0) nals.size else firstBase)).lastOrNull { avcType(nals[it]) == 20 } ?: -1
        val setsEnd = if (leadEnd >= 0) leadingSets(nals) else 0
        val lead = nals.subList(setsEnd, leadEnd + 1)
        val rest = nals.subList(0, setsEnd) + nals.subList(leadEnd + 1, nals.size)
        val held = carry
        carry = null
        if (held != null) {
            out += Access(held.nals + lead, held.timeUs, held.flags)
        } else if (lead.isNotEmpty()) {
            orphanSecondViews++
        }
        if (rest.any { avcType(it).let { t -> t == 1 || t == 5 } }) {
            val access = Access(rest, timeUs, flags)
            if (hasSecondViewAfterBase(rest)) out += access else carry = access
        }
        return out
    }

    /** The extractor seeked: drop a partial sample and restart the rewriter (in-band parameter sets kept). */
    fun onSeek() {
        bufferLength = 0
        carry = null
        failures = 0
        if (retryAfterSeek) {
            retryAfterSeek = false
            XrLog.i(COMPONENT, "stereo rewrite tried again after a seek", "codec" to codec, "track" to trackId, "reason" to fallbackReason)
            fallbackReason = null
            emittedSps = null  // the format in use is the 2D one
            failures = MAX_RESTARTS  // straight back to 2D if it fails again
            mode = Mode.REWRITE
        }
        if (mode != Mode.REWRITE) return
        val fed = restart()
        if (fed !is ParseResult.Ok) fallback("restart after seek: $fed", null)
    }

    private fun restart(): ParseResult<Unit> {
        val c = codec ?: return ParseResult.Malformed("no codec")
        hevc = null
        mvc = null
        leading.restart()
        return create(c)
    }

    /**
     * A damaged access unit in a stream that was in 3D before. The rewrite starts again at the next key picture (the
     * last picture stands until then), up to [MAX_RESTARTS] times. False: give up, 2D. Something the rewriter doesn't
     * support right at a start is a property of the stream, not damage.
     */
    private fun restartAfterFailure(result: ParseResult<*>): Boolean {
        if (!worked || failures >= MAX_RESTARTS || (sinceStart == 0 && result !is ParseResult.Malformed)) return false
        failures++
        XrLog.w(COMPONENT, "stereo rewrite starts again at the next key picture", "codec" to codec, "track" to trackId,
            "reason" to result, "failures" to failures, "accessUnits" to accessUnits)
        if (restart() !is ParseResult.Ok) return false
        leading.restart(awaitKey = true)
        return true
    }

    private fun buffering(): Boolean = mode == Mode.REWRITE || mode == Mode.PROBE_AVC || mode == Mode.BASE_VIEW

    private fun start(c: MvCodec): Boolean {
        codec = c
        val fed = create(c)
        if (fed !is ParseResult.Ok) {
            fallbackReason = fed.toString()
            XrLog.w(COMPONENT, "not rewritten: parameter sets", "codec" to c, "track" to trackId, "result" to fed,
                "sets" to describeSets(inputFormat))
            return false
        }
        mode = Mode.REWRITE
        XrLog.i(COMPONENT, "rewriting stereo track", "codec" to c, "track" to trackId,
            "fps" to inputFormat?.frameRate, "size" to "${inputFormat?.width}x${inputFormat?.height}",
            "matrixCoeffs" to hevc?.matrixCoeffs)
        hevc?.parameterSetNotes?.takeIf { it.isNotEmpty() }?.let {
            XrLog.w(COMPONENT, "parameter sets with extra data (skipped)", "notes" to it, "sets" to describeSets(inputFormat))
        }
        return true
    }

    private fun create(c: MvCodec): ParseResult<Unit> {
        val fps = inputFormat?.frameRate?.takeIf { it > 0f }?.toDouble()
        atStart = true
        sinceStart = 0
        when (c) {
            MvCodec.MV_HEVC -> hevc = MvHevcRewriter(MvHevcRewriter.Options(frameRate = fps))
            MvCodec.MVC -> mvc = MvcRewriter(MvcRewriter.Options(frameRate = fps))
        }
        val format = inputFormat ?: return ParseResult.Ok(Unit)
        return feed(initNals(format) + inBandSets.values)
    }

    private fun feed(nals: List<ByteArray>): ParseResult<Unit> = runCatching {
        hevc?.acceptParameterSets(nals) ?: mvc?.acceptParameterSets(nals) ?: ParseResult.Ok(Unit)
    }.getOrElse { ParseResult.Malformed("exception: $it") }

    private fun rewrite(original: Original, nals: List<ByteArray>, timeUs: Long, flags: Int) {
        val c = codec ?: return fallback("no codec", original)
        rememberParameterSets(c, nals)
        if (c == MvCodec.MV_HEVC && leading.drops(hevcBaseType(nals))) {
            droppedLeading++
            return
        }
        accessUnits++
        val result = runCatching { hevc?.rewrite(nals) ?: mvc?.rewrite(nals) ?: ParseResult.Malformed("no rewriter") }
            .getOrElse { ParseResult.Malformed("exception: $it") }
        val outputs = when (result) {
            is ParseResult.Ok -> result.value
            else -> return if (restartAfterFailure(result)) Unit else fallback(result.toString(), original)
        }
        if (outputs.isEmpty()) return  // MVC before the first IDR access unit
        if (++sinceStart == GOOD_STRETCH) failures = 0
        val format = inputFormat ?: return fallback("no format", original)
        val baseIsLeft = MvStereoInfo.resolveBaseIsLeft(hevc?.views?.baseIsLeft, format.stereoMode, eyeViewsReversed())
        val fps = contentFps(format)
        // A new format (codec reconfiguration) only when the output VPS / SPS change: in-band PPS updates are rewritten
        // into the samples and reach the decoder there (the trailer's PPS change every few pictures).
        val sps = outputSps(c)
        if (emittedSps == null || !sameCsd(emittedSps!!, sps)) {
            val csd = outputCsd(c)
            if (csd.isEmpty() || sps.isEmpty()) return fallback("no output parameter sets", original)
            emittedSps = sps
            val info = MvStereoInfo(c, fps.coerceAtLeast(0f), baseIsLeft)
            val rewritten = MvStereoInfo.rewrittenFormat(format, info, csd)
            downstream.format(if (c == MvCodec.MVC) subtitleOffsets.addTo(rewritten) else rewritten)
            XrLog.i(COMPONENT, "rewritten format", "codec" to c, "track" to trackId, "baseIsLeft" to baseIsLeft,
                "views" to (hevc?.views ?: mvc?.views), "level" to outputLevel(c), "fps" to fps,
                // Decoder load (MV-HEVC decodes base + copy + second view per access unit); Quest 2's
                // c2.qti.hevc.decoder reports 64 fps at 4096x2304, so 4K MV-HEVC may drop frames.
                "size" to "${format.width}x${format.height}",
                "dpbDeclaredOver16" to hevc?.stats?.dpbDeclaredOver16,
                "decodedPicturesPerS" to (fps * (if (c == MvCodec.MV_HEVC) 3 else 2)).takeIf { it > 0f })
        }
        val (baseTime, secondTime) = MvStereoTiming.times(timeUs, baseIsLeft, MvStereoTiming.secondViewOffsetUs(fps))
        val nonKey = flags and C.BUFFER_FLAG_KEY_FRAME.inv() and C.BUFFER_FLAG_LAST_SAMPLE.inv()
        for ((index, au) in outputs.withIndex()) {
            val last = index == outputs.lastIndex
            val time = if (last && index > 0) secondTime else baseTime
            var sampleFlags = if (index == 0) flags and C.BUFFER_FLAG_LAST_SAMPLE.inv() else nonKey
            if (last) sampleFlags = sampleFlags or (flags and C.BUFFER_FLAG_LAST_SAMPLE)
            // A sample queue drops everything before its first key frame, so this one must say that it is one.
            if (index == 0 && c == MvCodec.MVC && atStart) sampleFlags = sampleFlags or C.BUFFER_FLAG_KEY_FRAME
            writeDownstream(au, time, sampleFlags)
            outputSamples++
        }
        atStart = false
        worked = true
        if (accessUnits % STATS_EVERY == 0L) {
            XrLog.i(COMPONENT, "stats", "codec" to c, "accessUnits" to accessUnits, "samples" to outputSamples,
                "droppedLeading" to droppedLeading, "orphanSecondViews" to orphanSecondViews, "rewriter" to (hevc?.stats ?: mvc?.stats))
        }
    }

    /**
     * Switches to the original stream (MVC: to its base view, unless samples do not arrive whole), until a seek if 3D had
     * worked before; [pending] is written through.
     */
    private fun fallback(reason: String, pending: Original?, wholeSamples: Boolean = true) {
        fallbackReason = reason
        retryAfterSeek = wholeSamples && worked
        XrLog.w(COMPONENT, "stereo rewrite off, 2D base view", "codec" to codec, "track" to trackId, "reason" to reason,
            "accessUnits" to accessUnits)
        val buffered = buffer.copyOf(bufferLength)
        bufferLength = 0
        val baseView = wholeSamples && codec == MvCodec.MVC
        mode = if (baseView) Mode.BASE_VIEW else Mode.PASSTHROUGH
        hevc = null
        mvc = null
        inputFormat?.let { emit(if (baseView) baseViewFormat(it) else it) }
        // Whole samples first (the failed one, then a carried MVC base view), then a partial sample's bytes.
        pending?.write()
        carry?.let { writeBaseView(it.nals, it.timeUs, it.flags) }
        carry = null
        if (baseView) {
            bufferLength = buffered.size  // a partial sample goes on in [buffer]
        } else if (buffered.isNotEmpty()) {
            scratch.reset(buffered)
            downstream.sampleData(scratch, buffered.size)
        }
    }

    private fun passThroughFrom(format: Format) {
        mode = Mode.PASSTHROUGH
        emit(format)
    }

    /** A format of the stream as it came (or its base view). */
    private fun emit(format: Format) = downstream.format(MvFallback.mark(format, fallbackReason))

    private fun writeDownstream(bytes: ByteArray, size: Int, timeUs: Long, flags: Int) {
        scratch.reset(bytes, size)
        downstream.sampleData(scratch, size)
        downstream.sampleMetadata(timeUs, flags, size, 0, null)
    }

    /** One sample from NAL units (Annex B, 4-byte start codes), without joining them first. */
    private fun writeDownstream(nals: List<ByteArray>, timeUs: Long, flags: Int) {
        var size = 0
        for (nal in nals) {
            startCode.setPosition(0)
            downstream.sampleData(startCode, START_CODE.size)
            scratch.reset(nal)
            downstream.sampleData(scratch, nal.size)
            size += START_CODE.size + nal.size
        }
        downstream.sampleMetadata(timeUs, flags, size, 0, null)
    }

    /** An MVC sample without its second view; nothing when it held only that. */
    private fun writeBaseView(nals: List<ByteArray>, timeUs: Long, flags: Int) {
        val base = nals.filterNot(::isSecondView)
        if (base.any { avcType(it) in 1..5 }) writeDownstream(base, timeUs, flags)
    }

    private fun outputCsd(c: MvCodec): List<ByteArray> = when (c) {
        MvCodec.MV_HEVC -> hevc?.outputSets?.nalUnits?.let { listOf(NalFraming.joinAnnexB(it)) } ?: emptyList()
        MvCodec.MVC -> mvc?.outputParameterSetNals()?.takeIf { it.isNotEmpty() }?.let {
            listOf(NalFraming.joinAnnexB(it.take(1)), NalFraming.joinAnnexB(it.drop(1)))
        } ?: emptyList()
    }

    /** Output VPS / SPS (a change needs a new format). */
    private fun outputSps(c: MvCodec): List<ByteArray> = when (c) {
        MvCodec.MV_HEVC -> hevc?.outputSets?.nalUnits?.filter { it.isNotEmpty() && hevcType(it) in 32..33 } ?: emptyList()
        MvCodec.MVC -> mvc?.outputSets?.spsNal?.let { listOf(it) } ?: emptyList()
    }

    /**
     * Content frame rate: the container's, else the stream's H.264 VUI timing (MKV carries none in the format; the
     * output SPS timing is the doubled input rate). NO_VALUE when unknown.
     */
    private fun contentFps(format: Format): Float {
        if (format.frameRate > 0f) return format.frameRate
        val vui = mvc?.outputSets?.sps?.vui?.takeIf { it.timingInfoPresentFlag && it.numUnitsInTick > 0 && it.timeScale > 0 }
            ?: return Format.NO_VALUE.toFloat()
        return (vui.timeScale.toDouble() / (4.0 * vui.numUnitsInTick)).toFloat()
    }

    private fun outputLevel(c: MvCodec): Any? = when (c) {
        MvCodec.MV_HEVC -> hevc?.outputSets?.let { "${it.inputLevelIdc}->${it.sps.profileTierLevel?.generalLevelIdc}" }
        MvCodec.MVC -> mvc?.outputSets?.let { "${it.inputLevelIdc}->${it.sps.levelIdc}" }
    }

    private fun rememberParameterSets(c: MvCodec, nals: List<ByteArray>) {
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val isSet = when (c) {
                MvCodec.MV_HEVC -> hevcType(nal) in 32..34
                MvCodec.MVC -> (nal[0].toInt() and 0x1f).let { it == 7 || it == 8 || it == 15 }
            }
            if (!isSet) continue
            val key = ByteBuffer.wrap(nal)
            inBandSets.remove(key)
            inBandSets[key] = nal
            if (inBandSets.size > MAX_IN_BAND_SETS) inBandSets.remove(inBandSets.keys.first())
        }
    }

    /** A sample that never ends, in a damaged stream: from here on the track is passed through as it comes. */
    private fun isTooLong(more: Int): Boolean {
        if (bufferLength == 0 || bufferLength.toLong() + more <= MAX_SAMPLE_BYTES) return false
        fallback("sample of more than $bufferLength bytes", null, wholeSamples = false)
        return true
    }

    private fun ensureCapacity(size: Int) {
        if (size <= buffer.size) return
        buffer = buffer.copyOf(maxOf(size, buffer.size * 2))
    }

    companion object {
        private const val COMPONENT = "mvstereo"
        private const val INITIAL_BUFFER = 256 * 1024
        private const val MAX_SAMPLE_BYTES = 64 shl 20
        private const val STATS_EVERY = 300L
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
        private const val MAX_IN_BAND_SETS = 32
        private const val MAX_RESTARTS = 3
        /** Access units (about ten seconds) after which earlier failures no longer count. */
        private const val GOOD_STRETCH = 240

        /** Media3 init data (each array Annex B, start-code prefixed NAL units) split into NAL units. */
        fun initNals(format: Format): List<ByteArray> = format.initializationData.flatMap { NalFraming.splitAnnexB(it) }

        /** MVC only: prefix NAL unit, subset SPS, second-view slice, view delimiter. */
        fun isSecondView(nal: ByteArray): Boolean = avcType(nal).let { it == 14 || it == 15 || it == 20 || it == 24 }

        /** [format] without the second view's parameter sets. */
        fun baseViewFormat(format: Format): Format {
            if (initNals(format).none(::isSecondView)) return format
            val kept = format.initializationData.map { NalFraming.splitAnnexB(it).filterNot(::isSecondView) }
                .filter { it.isNotEmpty() }.map { NalFraming.joinAnnexB(it) }
            return format.buildUpon().setInitializationData(kept).build()
        }

        /** The parameter sets in hex, for the log of a stream the parser stumbles over. */
        fun describeSets(format: Format?): String = format?.let(::initNals).orEmpty().joinToString(" | ") { nal ->
            nal.take(MAX_SET_BYTES).joinToString("") { "%02x".format(it.toInt() and 0xFF) } + if (nal.size > MAX_SET_BYTES) "+${nal.size - MAX_SET_BYTES}" else ""
        }

        private const val MAX_SET_BYTES = 200

        private fun hevcType(nal: ByteArray): Int = (nal[0].toInt() shr 1) and 0x3f

        private fun avcType(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1f

        /** The number of parameter sets (SPS, subset SPS, PPS) that [nals] start with, if an SPS is the first of them; an AUD may precede it. */
        private fun leadingSets(nals: List<ByteArray>): Int {
            val first = if (avcType(nals[0]) == 9) 1 else 0
            if (first >= nals.size || avcType(nals[first]) != 7) return 0
            return (first until nals.size).firstOrNull { avcType(nals[it]).let { t -> t != 7 && t != 8 && t != 15 } } ?: nals.size
        }

        /** A type 20 slice after the first base-view slice: the access unit holds both views. */
        fun hasSecondViewAfterBase(nals: List<ByteArray>): Boolean {
            val firstBase = nals.indexOfFirst { avcType(it).let { t -> t == 1 || t == 5 } }
            return firstBase >= 0 && (firstBase + 1 until nals.size).any { avcType(nals[it]) == 20 }
        }

        private fun hevcLayer(nal: ByteArray): Int =
            if (nal.size < 2) 0 else ((nal[0].toInt() and 1) shl 5) or ((nal[1].toInt() and 0xff) shr 3)

        /** NAL type 20 (MVC slice extension) or 15 (subset SPS) anywhere in the access unit. */
        fun looksLikeMvc(nals: List<ByteArray>): Boolean =
            nals.any { it.isNotEmpty() && (it[0].toInt() and 0x1f).let { t -> t == 20 || t == 15 } }

        /** The type of the base layer's first slice (6, 7: RADL; 8, 9: RASL; 16-23: key pictures), or -1. */
        fun hevcBaseType(nals: List<ByteArray>): Int =
            nals.firstOrNull { it.size >= 2 && hevcType(it) < 32 && hevcLayer(it) == 0 }?.let(::hevcType) ?: -1

        private fun sameCsd(a: List<ByteArray>, b: List<ByteArray>): Boolean =
            a.size == b.size && a.indices.all { a[it].contentEquals(b[it]) }
    }
}
