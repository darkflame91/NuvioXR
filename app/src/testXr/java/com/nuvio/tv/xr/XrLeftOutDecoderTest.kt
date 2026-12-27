package com.nuvio.tv.xr

import kotlin.test.assertFailsWith
import org.junit.Test

/** app/xr.gradle keeps upstream's MPEG-H decoder out of xr; ExoPlayer looks its renderer up by name. */
class XrLeftOutDecoderTest {
    @Test
    fun `xr has no MPEG-H decoder classes`() {
        assertFailsWith<ClassNotFoundException> { Class.forName("androidx.media3.decoder.mpegh.MpeghAudioRenderer") }
        assertFailsWith<ClassNotFoundException> { Class.forName("androidx.media3.decoder.mpegh.MpeghLibrary") }
    }
}
