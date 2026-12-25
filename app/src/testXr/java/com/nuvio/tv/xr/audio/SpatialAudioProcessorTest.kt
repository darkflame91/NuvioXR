package com.nuvio.tv.xr.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpatialAudioProcessorTest {
    private val asked = ArrayList<Long>()
    private val processor = SpatialAudioProcessor({ testFilters }, { t, _, out ->
        asked += t
        SpatialScene.turn(0f, 0f, 0f, 1f, 0f, out)
    }, clock = { 1_000_000_000L })

    private fun ints(vararg v: Int) = ByteBuffer.allocate(4 * v.size).also { b -> v.forEach(b::putInt) }.array()
    private fun sa3d(order: Int, map: IntArray, type: Int = 0, ordering: Int = 0, norm: Int = 0) =
        byteArrayOf(0, type.toByte()) + ints(order) + byteArrayOf(ordering.toByte(), norm.toByte()) + ints(map.size, *map)

    private fun opus(channels: Int, family: Int) = "OpusHead".toByteArray() + byteArrayOf(1, channels.toByte()) + ByteArray(8) + byteArrayOf(family.toByte()) + ByteArray(32)
    private fun configure(layout: AmbisonicLayout?, channels: Int, encoding: Int = C.ENCODING_PCM_16BIT, rate: Int = 48000): AudioFormat {
        processor.nextLayout = layout
        return processor.configure(AudioFormat(rate, channels, encoding))
    }

    /** 16-bit input whose channel `c` is [value]. */
    private fun input(frames: Int, channels: Int, value: (Int, Int) -> Float): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) for (c in 0 until channels) b.putShort((value(i, c) * 32767).toInt().toShort())
        b.flip()
        return b
    }

    private fun output() = processor.output.let { o -> ShortArray(o.remaining() / 2) { o.short } }

    @Test
    fun layouts() {
        assertEquals(listOf(4 to 1, 6 to 1, 9 to 2, 11 to 2, 16 to 3, 18 to 3, 25 to 3), (1..25).mapNotNull { n -> AmbisonicLayout.of(n)?.let { n to it.order } })
        assertEquals(listOf(4, 5), AmbisonicLayout.of(6)!!.stereo)
        assertEquals(16, AmbisonicLayout.of(27)!!.components.size)
        assertEquals(listOf(25, 26), AmbisonicLayout.of(27)!!.stereo)
        assertNull(AmbisonicLayout.of(4, listOf(0, 1, 1, 3)))
        assertNull(AmbisonicLayout.of(4, listOf(0, 1, 2, 4)))
    }

    @Test
    fun sa3dBoxes() {
        assertEquals(listOf(0, 2, 3, 1), AmbisonicTag.fromSa3d(sa3d(1, intArrayOf(0, 2, 3, 1)))!!.layout.components)
        val stereoFirst = AmbisonicTag.fromSa3d(sa3d(1, intArrayOf(4, 5, 0, 1, 2, 3), type = 0x80))!!.layout
        assertEquals(listOf(4, 5, 0, 1) to listOf(2, 3), stereoFirst.components to stereoFirst.stereo)
        assertNull(AmbisonicTag.fromSa3d(sa3d(1, IntArray(4) { it }, ordering = 1)), "FuMa order")
        assertNull(AmbisonicTag.fromSa3d(sa3d(1, IntArray(4) { it }, norm = 1)))
        assertNull(AmbisonicTag.fromSa3d(sa3d(2, IntArray(4) { it })), "order and channels disagree")
        assertNull(AmbisonicTag.fromSa3d(sa3d(1, IntArray(4) { it }).copyOf(20)))
    }

    @Test
    fun opusFamiliesAndNames() {
        fun track(mime: String, channels: Int, head: ByteArray? = null, name: String? = null) =
            AmbisonicTag.recognise(Format.Builder().setSampleMimeType(mime).setChannelCount(channels).setInitializationData(listOfNotNull(head)).build(), name)
        assertEquals(1, track(MimeTypes.AUDIO_OPUS, 4, opus(4, 2))!!.layout.order)
        assertEquals(2, track(MimeTypes.AUDIO_OPUS, 6, opus(6, 2))!!.layout.stereo.size)
        assertNull(track(MimeTypes.AUDIO_OPUS, 6, opus(6, 1)), "5.1")
        assertNull(track(MimeTypes.AUDIO_AAC, 4, name = "Concert_360_VR360.mp4"), "quad in a 360 video")
        assertNull(track(MimeTypes.AUDIO_AAC, 6, name = "Film.5.1.mkv"))
        assertNotNull(track(MimeTypes.AUDIO_AAC, 4, name = "Concert_360_ambix.mp4"))
        assertNull(track(MimeTypes.AUDIO_AAC, 4, name = "Concert_ambisonic_FuMa.mp4"))
        assertNotNull(track(MimeTypes.AUDIO_RAW, 16, name = "Concert_VR360.mov"))
        assertNull(track(MimeTypes.AUDIO_RAW, 16, name = "Film.mov"))
        assertNull(track(MimeTypes.AUDIO_E_AC3, 8, name = "Film_ambisonic.mkv"))
    }

    @Test
    fun theBoxOfAnMp4ReachesItsTrackOnly() {
        val tagger = AmbisonicTagger()
        fun box(type: String, body: ByteArray) = (ints(body.size + 8) + type.toByteArray() + body).also { tagger.onRead(it, 8, body.size) }
        fun tkhd(id: Int) = box("tkhd", ints(0, 0, 0, id) + ByteArray(68))
        val sound = sa3d(1, IntArray(4) { it }).let { ints(it.size + 8) + "SA3D".toByteArray() + it }
        val entry = ByteArray(28) + ints(12) + "esds".toByteArray() + ByteArray(4) + sound
        tkhd(2)
        box("stsd", ints(0, 1, entry.size + 8) + "mp4a".toByteArray() + entry)
        tkhd(3)
        box("stsd", ints(0, 1, 36) + "mp4a".toByteArray() + ByteArray(28))
        fun format(id: Int) = Format.Builder().setId(id).setSampleMimeType(MimeTypes.AUDIO_AAC).setChannelCount(4).build()
        assertEquals("SA3D", AmbisonicTag.of(tagger.tag(format(2)))?.source)
        assertNull(AmbisonicTag.of(tagger.tag(format(3))))
    }

    @Test
    fun offForEverythingElse() {
        for (channels in listOf(1, 2, 4, 6, 8)) {
            assertEquals(AudioFormat.NOT_SET, configure(null, channels))
            processor.flush()
            assertFalse(processor.isActive)
        }
        assertEquals(AudioFormat.NOT_SET, configure(AmbisonicLayout.of(4), 2), "the decoder mixed it down")
        assertEquals(AudioFormat.NOT_SET, configure(AmbisonicLayout.of(4), 4, C.ENCODING_PCM_24BIT))
    }

    @Test
    fun stereoComesOutAndFramesAreKept() {
        for (encoding in listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT)) {
            assertEquals(AudioFormat(48000, 2, encoding), configure(AmbisonicLayout.of(6), 6, encoding))
        }
        configure(AmbisonicLayout.of(6), 6)
        processor.flush()
        assertTrue(processor.isActive)
        for (frames in listOf(1, 960, 1024, 7)) {
            val buffer = input(frames, 6) { _, c -> if (c == 4) 0.5f else if (c == 5) -0.25f else 0f }
            processor.queueInput(buffer)
            assertFalse(buffer.hasRemaining())
            val out = output()
            assertEquals(2 * frames, out.size)
            // The head's stereo passes as it is.
            for (i in 0 until frames) { assertEquals(16383, out[2 * i].toInt(), 2); assertEquals(-8191, out[2 * i + 1].toInt(), 2) }
        }
    }

    private fun assertEquals(want: Int, got: Int, by: Int) = assertTrue(abs(want - got) <= by, "$got, not $want")

    @Test
    fun theHeadIsAskedForWhenThePieceIsHeard() {
        configure(AmbisonicLayout.of(4), 4)
        processor.flush()
        processor.latencyNs = 120_000_000
        processor.queueInput(input(1024, 4) { _, _ -> 0f })
        assertEquals(listOf(256, 512, 768, 1024).map { 1_120_000_000L + it * 1_000_000_000L / 48000 }, asked)
    }

    @Test
    fun aSeekLeavesNothingOfTheOldSound() {
        configure(AmbisonicLayout.of(4), 4)
        processor.flush()
        processor.queueInput(input(1024, 4) { i, c -> if (c == 0) sin(2 * PI * i / 48).toFloat() * 0.8f else 0f })
        assertTrue(output().any { abs(it.toInt()) > 1000 })
        processor.flush()
        processor.queueInput(input(1024, 4) { _, _ -> 0f })
        assertTrue(output().all { it.toInt() == 0 })
    }

    @Test
    fun formatsChangeAtTheFlushNotBefore() {
        configure(AmbisonicLayout.of(4), 4)
        processor.flush()
        assertEquals(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT), configure(AmbisonicLayout.of(11), 11, rate = 44100))
        processor.queueInput(input(960, 4) { _, _ -> 0.1f })  // what is left of the old format
        assertEquals(1920, output().size)
        processor.flush()
        processor.queueInput(input(441, 11) { _, _ -> 0.1f })
        assertEquals(882, output().size)
        configure(null, 2)
        processor.flush()
        assertFalse(processor.isActive)
        processor.reset()
        assertFalse(processor.isActive)
    }

    @Test
    fun theBufferIsShortForSoundFieldsOnly() {
        val size = SpatialAudioSink.bufferSize(processor)
        fun bytes(minimum: Int = 4000) = size.getBufferSizeInBytes(minimum, C.ENCODING_PCM_16BIT, 0, 4, 48000, Format.NO_VALUE, 1.0)
        val usual = bytes()
        configure(AmbisonicLayout.of(4), 4)
        assertEquals(4800 * 4, bytes())
        assertEquals(40000, bytes(40000))
        assertTrue(usual >= 48000)
        configure(null, 2)
        assertEquals(usual, bytes())
    }
}
