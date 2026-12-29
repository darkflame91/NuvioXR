package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class XrLayerStatsTest {

    @Test
    fun `parses the native layout`() {
        val values = floatArrayOf(
            10f, 1928f, 1088f, 11f, 542f, 3.05f, 630f, 2.5f, 2f, 1f, 4f, 0f, 1300f, -1f,
            20f, 1280f, 720f, 11f, 3f, 1.83f, 700f, 1.5f, 0f, 0f, 0f, 1f, 7f, 0.75f,
            99f, // trailing partial record is ignored
        )
        val stats = XrLayerStats.fromNative(values)
        assertEquals(2, stats.size)
        assertEquals(XrLayerStats(10, 1928, 1088, 11, 542, 3.05f, 630f, 2.5f, 2, true, 4, frames = 1300), stats[0])
        assertEquals(20, stats[1].id)
        assertEquals(false, stats[1].visible)
        assertEquals(true, stats[1].cylinder)
        assertEquals("cylinder", stats[1].toMap()["shape"])
        assertEquals(7L, stats[1].frames)
        assertEquals(0.75f, stats[1].rangeGpuMs)
        val map = stats[0].toMap()
        assertEquals("1928x1088", map["swapchain"])
        assertEquals(4, map["edgeBorderPx"])
        assertEquals(3.05, map["texelsPerEyePx"])
        assertEquals("0x2", map["settingsFlags"])
        assertEquals("quad", map["shape"])
    }

    @Test
    fun `reads the fields in the order the native side writes them`() {
        val body = nativeFunction("nuvio_xr_jni.cpp", "Java_com_nuvio_xr_runtime_XrNative_nativeGetLayerStats")
        val fields = Regex("""flat\.push_back\(.*?\bs\.(\w+)""").findAll(body).map { it.groupValues[1] }.toList()
        assertEquals(XrLayerStats.FLOATS_PER_LAYER, fields.size)
        assertTrue("kLayerStatFloats = ${fields.size};" in body)
        // Each float says where it stands; the shape is written from "sphere" and "cylinder", 2 = sphere.
        val values = FloatArray(fields.size) { if (fields[it] == "sphere") 2f else it + 1f }
        val s = XrLayerStats.fromNative(values).single()
        val read = mapOf<String, Number>(
            "id" to s.id, "width" to s.width, "height" to s.height, "mipLevels" to s.mipLevels, "copies" to s.copies,
            "texelsPerPixel" to s.texelsPerPixel, "footprintPx" to s.footprintPx, "distanceM" to s.distanceM,
            "settingsFlags" to s.settingsFlags, "borderPx" to s.borderPx, "frames" to s.frames, "rangeGpuMs" to s.rangeGpuMs,
        )
        assertEquals(read.keys + "visible" + "sphere", fields.toSet())
        for ((name, value) in read) assertEquals(fields.indexOf(name) + 1, value.toInt(), name)
        assertTrue(s.sphere)
        values[fields.indexOf("visible")] = 0f
        assertEquals(false, XrLayerStats.fromNative(values).single().visible)
    }

    @Test
    fun `empty input gives no layers`() {
        assertTrue(XrLayerStats.fromNative(FloatArray(0)).isEmpty())
    }

    @Test
    fun `render path and layer filter parse their names`() {
        assertEquals(XrImmersiveSession.RenderPath.PROJECTION, XrImmersiveSession.RenderPath.parse("projection"))
        assertEquals(XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS, XrImmersiveSession.RenderPath.parse(" Layers "))
        assertEquals(null, XrImmersiveSession.RenderPath.parse("bogus"))
        assertEquals(null, XrImmersiveSession.RenderPath.parse(null))
        assertEquals(XrQuad.LayerFilter.NONE, XrQuad.LayerFilter.parse("none"))
        assertEquals(XrQuad.LayerFilter.SUPER_SAMPLING, XrQuad.LayerFilter.parse("ss"))
        assertEquals(XrQuad.LayerFilter.SHARPENING, XrQuad.LayerFilter.parse("sharpen"))
        assertEquals(XrQuad.LayerFilter.BOTH, XrQuad.LayerFilter.parse("BOTH"))
        assertEquals(null, XrQuad.LayerFilter.parse("x"))
    }

    /** The blocks of XrQuad.nativeParams (first float to size); the test below says what is in them. */
    @Test
    fun `the native side reads the quad in the same blocks`() {
        val body = nativeFunction("nuvio_xr_jni.cpp", "Java_com_nuvio_xr_runtime_XrNative_nativeSetQuad")
        val blocks = Regex("""GetFloatArrayRegion\(params, (\d+), (\d+),""").findAll(body)
            .map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }.sortedBy { it.first }.toList()
        assertEquals(
            listOf(0 to 13, 13 to 1, 14 to 1, 15 to 8, 23 to 1, 24 to 2, 26 to 4, 30 to 15, 45 to 4, 49 to 3, 52 to 3, 55 to 1),
            blocks,
        )
        assertEquals(XrQuad(1, com.nuvio.xr.runtime.math.Pose(), 2f, 1f).nativeParams().size, blocks.sumOf { it.second })
    }

    @Test
    fun `quad native params keep their layout`() {
        val quad = XrQuad(1, com.nuvio.xr.runtime.math.Pose(), 2f, 1f, contentWidthPx = 1920, contentHeightPx = 1080)
        assertEquals(56, quad.nativeParams().size)
        assertEquals(0f, quad.nativeParams()[13])
        // Film, glow mode, strength, gap
        assertEquals(listOf(0f, 0f, 0f, 0f), quad.nativeParams().slice(45..48))
        val glowing = quad.copy(film = true, glow = XrQuad.Glow(XrQuad.Glow.Mode.PICTURE, 0.25f, gapM = 0.5f))
        assertEquals(listOf(1f, 2f, 0.25f, 0.5f), glowing.nativeParams().slice(45..48))
        // Gain, share of infinity, near limit; 1 = as filmed
        assertEquals(listOf(1f, 0f, 0f), quad.nativeParams().slice(49..51))
        val deeper = quad.copy(depthRange = com.nuvio.xr.runtime.math.DepthRange(1.5f, 0.0095f, 0.5f))
        assertEquals(listOf(1f, 0f, 0f), deeper.nativeParams().slice(49..51), "a 2D picture has no depth")
        val film = deeper.copy(stereo = com.nuvio.xr.runtime.math.StereoLayout(com.nuvio.xr.runtime.math.StereoPacking.SBS_FULL))
        assertEquals(listOf(1.5f, 0.0095f, 0.5f), film.nativeParams().slice(49..51))
        // Pointer shape, over something clickable, pressed
        assertEquals(listOf(0f, 0f, 0f), quad.nativeParams().slice(52..54))
        // Picture sharpness, -1 = off
        assertEquals(-1f, quad.nativeParams()[55])
        assertEquals(0.6f, quad.copy(sharpen = 0.6f).nativeParams()[55])
        assertEquals(1.5f, quad.copy(curveRadius = 1.5f).nativeParams()[13])
        // 15th float = texture alpha (UI panels).
        assertEquals(0f, quad.nativeParams()[14])
        assertEquals(1f, quad.copy(textureAlpha = true).nativeParams()[14])
        assertEquals(XrQuad.LayerFilter.SUPER_SAMPLING, quad.layerFilter)
        // Floats 15..22 = left and right eye source rects (u0, v0, uScale, vScale); MONO = the full frame twice.
        assertEquals(listOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f), quad.nativeParams().drop(15).take(8))
        val hsbsRl = quad.copy(stereo = com.nuvio.xr.runtime.math.StereoLayout(
            com.nuvio.xr.runtime.math.StereoPacking.SBS_HALF, swapEyes = true))
        assertEquals(listOf(0.5f, 0f, 0.5f, 1f, 0f, 0f, 0.5f, 1f), hsbsRl.nativeParams().drop(15).take(8))
        // Float 23 = frame-sequential eyes (0 off, 1 on, 2 swapped).
        assertEquals(0f, hsbsRl.nativeParams()[23])
        val fs = com.nuvio.xr.runtime.math.StereoLayout(com.nuvio.xr.runtime.math.StereoPacking.FRAME_SEQUENTIAL)
        assertEquals(1f, quad.copy(stereo = fs).nativeParams()[23])
        assertEquals(2f, quad.copy(stereo = fs.copy(swapEyes = true)).nativeParams()[23])
        assertEquals(listOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f), quad.copy(stereo = fs).nativeParams().drop(15).take(8))
        // Float 30 = own places per eye, 31..37 / 38..44 the left / right eye's pose. The left eye's goes right.
        assertEquals(0f, quad.nativeParams()[30])
        val near = quad.copy(eyeShiftM = 0.02f).nativeParams()
        assertEquals(1f, near[30])
        listOf(0.02f, 0f, 0f, 0f, 0f, 0f, 1f).forEachIndexed { i, v -> assertEquals(v, near[31 + i], 1e-6f) }
        assertEquals(-0.02f, near[38], 1e-6f)
        assertEquals(quad.nativeParams().take(30), near.take(30))
    }
}
