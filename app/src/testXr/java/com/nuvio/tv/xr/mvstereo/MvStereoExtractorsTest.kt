package com.nuvio.tv.xr.mvstereo

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** HF17: the extractors of a stream know how to read ranges of it, also behind another factory. */
class MvStereoExtractorsTest {
    private val source = DataSource.Factory { error("not opened here") }
    private val uri: Uri = Uri.EMPTY ?: io.mockk.mockk(relaxed = true)
    private val stereo = MvStereoExtractors.wrapFactory(ExtractorsFactory { arrayOf<Extractor>(Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)) })

    private fun ExtractorsFactory.first(uri: Uri) = createExtractors(uri, emptyMap()).single() as MvStereoExtractor

    @Test
    fun theStreamsRangesReachTheExtractor() {
        assertNull(stereo.first(uri).ranges)
        assertNotNull(MvStereoExtractors.withSource(stereo, source).first(uri).ranges)
    }

    @Test
    fun libassWrapsTheFactoryInOneThatForgetsTheAddress() {
        val libass = ExtractorsFactory { stereo.createExtractors() }
        assertNotNull(MvStereoExtractors.withSource(libass, source).first(uri).ranges)
    }
}
