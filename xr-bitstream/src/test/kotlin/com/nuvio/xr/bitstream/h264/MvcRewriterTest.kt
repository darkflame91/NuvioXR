package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.SyntaxWriter
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** H.264 / MVC syntax round trips and the MVC -> double-rate AVC rewrite on a small synthetic stream. */
class MvcRewriterTest {
    private val sps = H264Sps(
        profileIdc = 100, constraintFlags = 0, levelIdc = 30, spsId = 0, log2MaxFrameNumMinus4 = 0, picOrderCntType = 0,
        log2MaxPicOrderCntLsbMinus4 = 2, maxNumRefFrames = 2, picWidthInMbsMinus1 = 3, picHeightInMapUnitsMinus1 = 2,
        vui = H264Vui(timingInfoPresentFlag = true, numUnitsInTick = 1001, timeScale = 48000, fixedFrameRateFlag = true,
            bitstreamRestrictionFlag = true, maxNumReorderFrames = 1, maxDecFrameBuffering = 2),
    )
    private val levelBits = BitWriter().apply {
        writeUe(0); writeBits(30, 8); writeUe(0); writeBits(0, 3); writeUe(0); writeUe(0); writeUe(1)
    }.toBitString()
    private val mvcExt = MvcSpsExtension(
        viewIds = listOf(0, 1),
        anchorRefsL0 = listOf(emptyList(), listOf(0)), anchorRefsL1 = listOf(emptyList(), emptyList()),
        nonAnchorRefsL0 = listOf(emptyList(), listOf(0)), nonAnchorRefsL1 = listOf(emptyList(), emptyList()),
        levelValues = levelBits,
    )
    private val subset = H264SubsetSps(sps.copy(profileIdc = 128, vui = null), mvcExt, null, null)
    private val pps0 = H264Pps(0, 0, false, false, 0, 0, false, 0, 0, 0, 0, true, false, false)
    private val pps1 = pps0.copy(ppsId = 1)

    private fun nal(h: H264NalHeader, rbsp: ByteArray) = H264NalUnit.toBytes(h, rbsp)

    /** A slice NAL unit: the header, then a few arbitrary "slice data" bits (CAVLC, not decoded here), trailing bits. */
    private fun slice(h: H264NalHeader, header: H264SliceHeader, ctx: H264SliceContext): ByteArray {
        val w = SyntaxWriter(BitWriter())
        header.syntax(w, ctx)
        w.writer.writeBits(0b1011_0110_1L, 9)
        w.writer.writeRbspTrailingBits()
        return nal(h, w.writer.toByteArray())
    }

    private fun ext(nonIdr: Boolean, anchor: Boolean) = MvcNalExtension(nonIdr, 0, 1, 0, anchor, true)

    private fun stream(): List<List<ByteArray>> {
        val sc = { refIdc: Int, idr: Boolean, type: Int, p: H264Pps, s: H264Sps -> H264SliceContext(s, p, type, refIdc, idr) }
        val au0 = listOf(
            nal(H264NalHeader(3, H264NalType.SPS), sps.toRbsp()),
            nal(H264NalHeader(3, H264NalType.SUBSET_SPS), subset.toRbsp()),
            nal(H264NalHeader(3, H264NalType.PPS), pps0.toRbsp(1)),
            nal(H264NalHeader(3, H264NalType.PPS), pps1.toRbsp(1)),
            slice(H264NalHeader(3, H264NalType.IDR), H264SliceHeader(0, 7, 0, frameNum = 0, decRefPicMarking = DecRefPicMarking()), sc(3, true, 5, pps0, sps)),
            slice(H264NalHeader(3, H264NalType.SLICE_EXT, ext(false, true)), H264SliceHeader(0, 5, 1, frameNum = 0, decRefPicMarking = DecRefPicMarking()),
                sc(3, true, 20, pps1, subset.sps)),
        )
        val au1 = listOf(
            slice(H264NalHeader(2, H264NalType.SLICE), H264SliceHeader(0, 5, 0, frameNum = 1, picOrderCntLsb = 4, decRefPicMarking = DecRefPicMarking()),
                sc(2, false, 1, pps0, sps)),
            slice(H264NalHeader(2, H264NalType.SLICE_EXT, ext(true, false)),
                H264SliceHeader(0, 5, 1, frameNum = 1, picOrderCntLsb = 4, numRefIdxActiveOverrideFlag = true, numRefIdxL0ActiveMinus1 = 1, decRefPicMarking = DecRefPicMarking()),
                sc(2, false, 20, pps1, subset.sps)),
        )
        return listOf(au0, au1)
    }

    @Test
    fun nalHeaderRoundTrip() {
        val h = H264NalHeader(2, H264NalType.SLICE_EXT, MvcNalExtension(true, 5, 513, 3, false, true))
        assertEquals(h, H264NalHeader.parse(h.toBytes()))
        assertEquals(1, H264NalHeader.parse(byteArrayOf(0x41)).type)
        val svc = byteArrayOf(0x74, 0x80.toByte(), 0, 0) // type 20 with svc_extension_flag 1
        assertIs<ParseResult.Unsupported>(ParseResult.catching { H264NalHeader.parse(svc) })
    }

    @Test
    fun parameterSetRoundTrips() {
        assertEquals(sps, H264Sps.parse(sps.toRbsp()).getOrThrow())
        assertEquals(subset, H264SubsetSps.parse(subset.toRbsp()).getOrThrow())
        val ext = pps0.copy(extension = H264PpsExtension(true, null, -2))
        assertEquals(ext, H264Pps.parse(ext.toRbsp(1), 1).getOrThrow())
        // Byte-identical re-serialization.
        val rb = subset.toRbsp()
        assertTrue(rb.contentEquals(H264SubsetSps.parse(rb).getOrThrow().toRbsp()))
        // MFC (profile 134) and SVC subset SPS are unsupported; truncation is malformed.
        assertIs<ParseResult.Unsupported>(H264SubsetSps.parse(subset.copy(sps = subset.sps.copy(profileIdc = 134)).let { s ->
            val w = SyntaxWriter(BitWriter()); s.sps.syntax(w); w.rbspTrailingBits(); w.writer.toByteArray()
        }))
        assertIs<ParseResult.Malformed>(H264Sps.parse(sps.toRbsp().copyOf(5)))
    }

    @Test
    fun sliceHeaderRewriteKeepsCavlcData() {
        val ctx = H264SliceContext(sps, pps0, 1, 2, false)
        val h = H264SliceHeader(0, 5, 0, frameNum = 3, picOrderCntLsb = 12, modL0 = listOf(RefPicListMod(0, 1)),
            decRefPicMarking = DecRefPicMarking(mmcos = listOf(Mmco(1, differenceOfPicNumsMinus1 = 2))))
        val s = H264Slice.parse(H264NalUnit.parse(slice(H264NalHeader(2, 1), h, ctx))) { ctx }
        assertEquals(h, s.header)
        // Rewrite under an SPS with 3 more frame_num bits: the header grows by 3 bits, the CAVLC data moves with it.
        val sps2 = sps.copy(log2MaxFrameNumMinus4 = 3)
        val ctx2 = ctx.copy(sps = sps2)
        val h2 = h.copy(frameNum = 100, modL0 = null)
        val out = H264Slice.parse(H264NalUnit.parse(s.toNal(H264NalHeader(2, 1), h2, ctx2))) { ctx2 }
        assertEquals(h2, out.header)
        val r = BitReader(out.nal.rbsp, out.headerEndBit)
        assertEquals(0b1011_0110_1L, r.readBitsLong(9))
        r.readRbspTrailingBits()
    }

    @Test
    fun distScaleFactorAndImplicitWeights() {
        assertEquals(128, MvcRewriter.distScaleFactor(2, 0, 4)) // half way: tb/td = 1/2 -> 256 * 1/2
        assertNull(MvcRewriter.distScaleFactor(2, 4, 4))
        assertEquals(32, MvcRewriter.implicitW1(2, 0, 4))
        assertEquals(32, MvcRewriter.implicitW1(2, 4, 4))
    }

    @Test
    fun accessUnitSplit() {
        val aus = stream()
        assertEquals(aus.map { it.size }, H264AccessUnits.split(aus.flatten()).map { it.size })
    }

    @Test
    fun rewritesTwoViewsIntoDoubleRateAvc() {
        val rw = MvcRewriter()
        val out = stream().flatMap { rw.rewrite(it).getOrThrow() }
        assertEquals(4, out.size)
        assertEquals(MvcViews(0, 1), rw.views)
        val o = rw.outputSets!!
        assertEquals(5, o.sps.maxNumRefFrames)
        assertEquals(2 * 48000L, o.sps.vui!!.timeScale)
        assertEquals(2, o.sps.vui!!.maxNumReorderFrames)
        // Every output NAL unit is plain AVC; slices parse under the output SPS and the PPSs.
        val outSps = H264Sps.parse(H264NalUnit.parse(out[0][0]).rbsp).getOrThrow()
        assertEquals(o.sps, outSps)
        val pps = out[0].map { H264NalUnit.parse(it) }.filter { it.type == H264NalType.PPS }.map { H264Pps.parse(it.rbsp, 1).getOrThrow() }
        assertEquals(listOf(0, 1), pps.map { it.ppsId })
        assertTrue(pps.all { it.spsId == 0 })
        val slices = out.map { au ->
            val u = H264NalUnit.parse(au.last())
            H264Slice.parse(u) { id -> H264SliceContext(outSps, pps.first { it.ppsId == id }, u.type, u.header.nalRefIdc, u.type == 5) }
        }
        assertEquals(listOf(5, 1, 1, 1), slices.map { it.nal.type })
        assertEquals(listOf(0, 1, 2, 3), slices.map { it.header.frameNum })
        assertEquals(listOf(0, 1, 8, 9), slices.map { it.header.picOrderCntLsb })
        assertTrue(slices.all { it.nal.header.nalRefIdc != 0 })
        // Base P picture: RefPicList0 = [base IDR] (the AVC initial list would start with the second view's picture).
        assertNull(slices[1].header.modL0)
        assertEquals(listOf(RefPicListMod(0, 1)), slices[2].header.modL0)
        // Second view: MVC list [own previous picture, inter-view base picture] = PicNum 1, 2 from CurrPicNum 3.
        assertEquals(listOf(RefPicListMod(0, 1), RefPicListMod(1, 0)), slices[3].header.modL0)
        assertEquals(0, rw.stats.riskSlices)
        assertTrue(NalFraming.splitAnnexB(NalFraming.joinAnnexB(out.flatten())).size == out.flatten().size)
    }

    /** One non-IDR access unit: slice type [type] in the base view, P in the second view, both with [marking]. */
    private fun openGopAu(type: Int, frameNum: Int, lsb: Int, anchor: Boolean, marking: DecRefPicMarking = DecRefPicMarking()): List<ByteArray> = listOf(
        slice(H264NalHeader(2, H264NalType.SLICE), H264SliceHeader(0, type, 0, frameNum = frameNum, picOrderCntLsb = lsb, decRefPicMarking = marking),
            H264SliceContext(sps, pps0, 1, 2, false)),
        slice(H264NalHeader(2, H264NalType.SLICE_EXT, ext(true, anchor)),
            H264SliceHeader(0, 5, 1, frameNum = frameNum, picOrderCntLsb = lsb, decRefPicMarking = marking), H264SliceContext(subset.sps, pps1, 20, 2, false)),
    )

    @Test
    fun startsAtANonIdrAnchor() {
        val sets = stream()[0].take(4)
        val rw = MvcRewriter()
        rw.acceptParameterSets(sets).getOrThrow()
        // Not a start: a P picture, an I picture without the anchor flag, and one without its second view.
        assertEquals(0, rw.rewrite(openGopAu(5, 4, 20, true)).getOrThrow().size)
        assertEquals(0, rw.rewrite(openGopAu(7, 5, 24, false)).getOrThrow().size)
        assertEquals(0, rw.rewrite(openGopAu(7, 5, 24, true).take(1)).getOrThrow().size)
        assertEquals(3, rw.stats.skippedBeforeStart)
        val first = rw.rewrite(openGopAu(7, 6, 40, true)).getOrThrow()
        // A leading reference picture (POC 36) is dropped; the next one removes a picture from before the start (MMCO 1).
        assertEquals(0, rw.rewrite(openGopAu(5, 7, 36, false)).getOrThrow().size)
        val next = rw.rewrite(openGopAu(5, 8, 48, false, DecRefPicMarking(mmcos = listOf(Mmco(1, 0), Mmco(1, 4))))).getOrThrow()
        assertEquals(1, rw.stats.droppedLeading)
        assertEquals(1, rw.stats.nonIdrStarts)
        val outSps = rw.outputSets!!.sps
        val slices = (first + next).map { au ->
            val u = H264NalUnit.parse(au.last())
            H264Slice.parse(u) { id -> H264SliceContext(outSps, if (id == 0) pps0 else pps1, u.type, u.header.nalRefIdc, u.type == 5) }
        }
        // The base anchor becomes an IDR picture with POC 0; the leading picture leaves no gap in frame_num.
        assertEquals(listOf(5, 1, 1, 1), slices.map { it.nal.type })
        assertEquals(listOf(0, 1, 2, 3), slices.map { it.header.frameNum })
        assertEquals(listOf(0, 1, 16, 17), slices.map { it.header.picOrderCntLsb })
        // The dropped picture heads the MVC lists of the next one: the start picture stands in, as PicNum 0 and 1.
        assertEquals(2, rw.stats.missingReferenceSlices)
        assertEquals(listOf(RefPicListMod(0, 1)), slices[2].header.modL0)
        assertEquals(listOf(RefPicListMod(0, 1)), slices[3].header.modL0)
        // From an IDR on, a missing reference is an error again.
        rw.rewrite(stream()[0]).getOrThrow()
        assertIs<ParseResult.Malformed>(rw.rewrite(openGopAu(5, 1, 4, false, DecRefPicMarking(mmcos = listOf(Mmco(1, 2))))))
    }

    @Test
    fun unsupportedStreams() {
        // An access unit without the second view.
        val rw = MvcRewriter()
        val aus = stream()
        rw.rewrite(aus[0]).getOrThrow()
        assertIs<ParseResult.Unsupported>(rw.rewrite(aus[1].take(1)))
        // Three views.
        val three = subset.copy(mvc = mvcExt.copy(viewIds = listOf(0, 1, 2), anchorRefsL0 = mvcExt.anchorRefsL0 + listOf(listOf(0)),
            anchorRefsL1 = mvcExt.anchorRefsL1 + listOf(emptyList()), nonAnchorRefsL0 = mvcExt.nonAnchorRefsL0 + listOf(listOf(0)),
            nonAnchorRefsL1 = mvcExt.nonAnchorRefsL1 + listOf(emptyList())))
        val au0 = aus[0].toMutableList().also { it[1] = nal(H264NalHeader(3, H264NalType.SUBSET_SPS), three.toRbsp()) }
        assertIs<ParseResult.Unsupported>(MvcRewriter().rewrite(au0))
    }

    /** The ITU-T H.264.1 MVC conformance streams, when present (not in the repo; xr-scripts/fetch_test_sources.sh). */
    @Test
    fun conformanceStreams() {
        val dir = File(System.getProperty("xr.testMedia") ?: return, "ext/mvc")
        if (!dir.isDirectory) return
        val expect = mapOf("MVCDS-4" to "ok", "MVCSPS-1" to "unsupported", "MVCICT-1" to "unsupported", "MVCRP_3" to "ok",
            "MVCNV-2" to "unsupported", "MVCNV-3" to "unsupported", "MVCNV1" to "unsupported")
        for ((name, want) in expect) {
            val f = File(dir, "$name.264").takeIf { it.isFile } ?: continue
            val rw = MvcRewriter()
            var r: ParseResult<*> = ParseResult.Ok(Unit)
            var pictures = 0
            for (au in H264AccessUnits.split(NalFraming.splitAnnexB(f.readBytes()))) {
                r = rw.rewrite(au)
                if (r !is ParseResult.Ok) break
                pictures += (r.value as List<*>).size
            }
            val got = when (r) { is ParseResult.Ok -> "ok"; is ParseResult.Unsupported -> "unsupported"; is ParseResult.Malformed -> "malformed: ${r.reason}" }
            assertEquals(want, got, name)
            if (want == "ok") assertEquals(2 * rw.stats.accessUnits, pictures, name)
        }
    }
}
