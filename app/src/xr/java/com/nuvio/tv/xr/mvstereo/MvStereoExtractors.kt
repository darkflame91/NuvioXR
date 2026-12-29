package com.nuvio.tv.xr.mvstereo

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.ui.screens.player.RewrappableExtractor
import com.nuvio.tv.xr.audio.SpatialAudioSink
import com.nuvio.tv.xr.player.XrMediaHooks

/**
 * Wraps the player's final extractors factory (hook H25, [XrMediaHooks.wrapExtractors]) so every video track goes
 * through an [MvStereoTrackOutput]. Containers, seeking and the other tracks stay the delegate's.
 */
@UnstableApi
object MvStereoExtractors {
    fun wrapFactory(delegate: ExtractorsFactory): ExtractorsFactory =
        if (delegate is Factory) delegate else Factory(delegate) { extractors, _ -> Array(extractors.size) { MvStereoExtractor(extractors[it]) } }

    /**
     * Hook H42: the factory of one stream, whose stereo MP4s may read ranges of it through [source] ([ScatteredReads]).
     * [factory] makes [MvStereoExtractor]s, but may itself be wrapped (libass does).
     */
    fun withSource(factory: ExtractorsFactory, source: DataSource.Factory): ExtractorsFactory = Factory(factory) { extractors, uri ->
        if (uri != null) extractors.forEach {
            (it as? MvStereoExtractor)?.ranges = ScatteredReads.Http(source, uri)
            (it as? MvStereoExtractor)?.ambisonics?.name = uri.lastPathSegment
        }
        extractors
    }

    private class Factory(
        private val delegate: ExtractorsFactory,
        private val finish: (Array<Extractor>, Uri?) -> Array<Extractor>,
    ) : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> = finish(delegate.createExtractors(), null)

        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            finish(delegate.createExtractors(uri, responseHeaders), uri)

        override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
            delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
            return this
        }

        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
            delegate.setSubtitleParserFactory(subtitleParserFactory)
            return this
        }

        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
            delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
            return this
        }
    }
}

/**
 * Forwards everything to [delegate]; its output's video tracks are [MvStereoTrackOutput]s. While the film plays in 3D,
 * an MP4's jumps between its tracks are answered from [ranges] ([ScatteredReads]).
 */
@UnstableApi
internal class MvStereoExtractor(
    private val delegate: Extractor,
    /** Set before the first read, if the stream can be read in ranges. */
    var ranges: ScatteredReads.RangeSource? = null,
) : RewrappableExtractor {
    private companion object {
        const val MAX_FIRST_FRAME_US = 1_000_000L
    }

    private val tracks = HashMap<Int, MvStereoTrackOutput>()
    private val stats = LoaderStats()
    /** The container's `stri` box says the base view is the right eye (the patch hides that from the parser). */
    private var eyeViewsReversed = false
    private val scattered: ScatteredReads? by lazy(LazyThreadSafetyMode.NONE) {
        ranges?.takeIf { delegate.underlyingImplementation is Mp4Extractor }?.let { ScatteredReads(it, stats, chunks) }
    }
    private val chunks = VideoChunks()
    /** Marks sound fields among the audio tracks. */
    val ambisonics = com.nuvio.tv.xr.audio.AmbisonicTagger()

    override val wrappedExtractor: Extractor get() = delegate
    override fun rewrap(inner: Extractor): Extractor = MvStereoExtractor(inner, ranges).also { it.ambisonics.name = ambisonics.name }
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.getSniffFailureDetails()
    override fun init(output: ExtractorOutput) = delegate.init(Output(output))

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val started = System.nanoTime()
        try {
            val main = patching(input)
            val in3d = tracks.values.any { it.rewriting } || NativeFrameSequential.active
            // Not in the middle of a side read, which only ScatteredReads can bring back to the main request.
            if (in3d || scattered?.away == true) {
                scattered?.let { return it.read(delegate, main, seekPosition, stats::videoBytes) }
            }
            return delegate.read(main, seekPosition).also { if (it == Extractor.RESULT_SEEK) stats.reopens++ }
        } finally {
            stats.readNs += System.nanoTime() - started
        }
    }

    private var patchingInput: StriPatchingExtractorInput? = null

    /** The same wrapper for the same input, so the delegate sees a stable [ExtractorInput] across calls. */
    private fun patching(input: ExtractorInput): ExtractorInput {
        val cached = patchingInput
        if (cached != null && cached.wrapped === input) return cached
        val onRead = { data: ByteArray, offset: Int, length: Int ->
            chunks.onRead(data, offset, length)
            ambisonics.onRead(data, offset, length)
        }
        return StriPatchingExtractorInput(input, onRead) { eyeViewsReversed = true }.also { patchingInput = it }
    }

    override fun seek(position: Long, timeUs: Long) {
        tracks.values.forEach { it.onSeek() }
        scattered?.onSeek()
        delegate.seek(position, timeUs)
    }

    override fun release() {
        scattered?.release()
        delegate.release()
    }

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation

    private inner class Output(private val output: ExtractorOutput) : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            val track = output.track(id, type)
            if (type == C.TRACK_TYPE_AUDIO) return ambisonics.wrap(track)
            if (type != C.TRACK_TYPE_VIDEO) return track
            LoaderStats.current = stats
            return tracks.getOrPut(id) { MvStereoTrackOutput(track, id, stats) { eyeViewsReversed } }
        }

        override fun endTracks() = output.endTracks()
        override fun seekMap(seekMap: SeekMap) {
            // Files from some muxers start a frame or more after 0. A first key frame far from there is no first frame.
            stats.firstFrameUs = runCatching { seekMap.getSeekPoints(0).first.timeUs }.getOrDefault(0L)
                .takeIf { it in 1..MAX_FIRST_FRAME_US } ?: 0L
            output.seekMap(seekMap)
        }
    }
}

/**
 * Registers the wrapper with hook H25 at process start (before any player is built). xr manifest only; never exported.
 */
@UnstableApi
class MvStereoHooksInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        XrMediaHooks.extractorsWrapper = MvStereoExtractors::wrapFactory
        XrMediaHooks.sourceBinder = MvStereoExtractors::withSource
        XrMediaHooks.outputFrameFilter = MvStereoWindowFilter::skips
        XrMediaHooks.lateFrames = LatePairs
        XrMediaHooks.videoStageFactory = { com.nuvio.tv.xr.dovi.DoviVideoStage() }
        context?.applicationContext?.let { XrMediaHooks.audioSinkFactory = SpatialAudioSink.factory(it) }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
