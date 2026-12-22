package com.nuvio.tv.xr.mvstereo

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.ui.screens.player.RewrappableExtractor
import com.nuvio.tv.xr.player.XrMediaHooks

/**
 * P4.3 (ARCHITECTURE-render-mvstereo.md MV2): wraps the player's final extractors factory (hook H25,
 * [XrMediaHooks.wrapExtractors]) so every video track goes through an [MvStereoTrackOutput]. Containers, seeking and
 * the other tracks stay the delegate's.
 */
@UnstableApi
object MvStereoExtractors {
    fun wrapFactory(delegate: ExtractorsFactory): ExtractorsFactory =
        if (delegate is Factory) delegate else Factory(delegate)

    private class Factory(private val delegate: ExtractorsFactory) : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> = wrap(delegate.createExtractors())

        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            wrap(delegate.createExtractors(uri, responseHeaders))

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

        private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
            Array(extractors.size) { MvStereoExtractor(extractors[it]) }
    }
}

/** Forwards everything to [delegate]; its output's video tracks are [MvStereoTrackOutput]s. */
@UnstableApi
internal class MvStereoExtractor(private val delegate: Extractor) : RewrappableExtractor {
    private val tracks = HashMap<Int, MvStereoTrackOutput>()

    override val wrappedExtractor: Extractor get() = delegate
    override fun rewrap(inner: Extractor): Extractor = MvStereoExtractor(inner)
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.getSniffFailureDetails()
    override fun init(output: ExtractorOutput) = delegate.init(Output(output))
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = delegate.read(patching(input), seekPosition)

    private var patchingInput: StriPatchingExtractorInput? = null

    /** The same wrapper for the same input, so the delegate sees a stable [ExtractorInput] across calls. */
    private fun patching(input: ExtractorInput): ExtractorInput {
        val cached = patchingInput
        if (cached != null && cached.wrapped === input) return cached
        return StriPatchingExtractorInput(input).also { patchingInput = it }
    }

    override fun seek(position: Long, timeUs: Long) {
        tracks.values.forEach { it.onSeek() }
        delegate.seek(position, timeUs)
    }

    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation

    private inner class Output(private val output: ExtractorOutput) : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            val track = output.track(id, type)
            if (type != C.TRACK_TYPE_VIDEO) return track
            return tracks.getOrPut(id) { MvStereoTrackOutput(track, id) }
        }

        override fun endTracks() = output.endTracks()
        override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
    }
}

/**
 * Registers the wrapper with hook H25 at process start (before any player is built). xr manifest only; never exported.
 */
@UnstableApi
class MvStereoHooksInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        XrMediaHooks.extractorsWrapper = MvStereoExtractors::wrapFactory
        XrMediaHooks.outputFrameFilter = MvStereoWindowFilter::skips
        XrMediaHooks.videoStageFactory = { com.nuvio.tv.xr.dovi.DoviVideoStage() }  // HF10
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
