package com.nuvio.tv.xr.detect

import com.nuvio.tv.xr.detect.DetectionTestData.VR180_BOUND
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProjectionDataParserTest {

    private fun parse(data: ByteArray?, type: MetaProjectionType? = null) = ProjectionDataParser.parse(data, type)

    @Test
    fun mp4ProjBoxEquirect360And180() {
        assertEquals(Projection.ERP_360, parse(DetectionTestData.mp4ProjEqui(0))?.projection)
        val vr180 = parse(DetectionTestData.mp4ProjEqui(VR180_BOUND))
        assertEquals(Projection.ERP_180, vr180?.projection)
        assertEquals(180, vr180?.horizontalFovDegrees)
    }

    @Test
    fun mp4ProjBoxCubemapAndMesh() {
        assertEquals(Projection.CUBEMAP_3X2, parse(DetectionTestData.mp4ProjCubemap())?.projection)
        assertEquals(Projection.MESH, parse(DetectionTestData.mp4ProjMesh())?.projection)
    }

    @Test
    fun matroskaPrivateBySize() {
        assertEquals(Projection.ERP_360, parse(DetectionTestData.mkvEqui(0))?.projection)
        assertEquals(Projection.ERP_180, parse(DetectionTestData.mkvEqui(VR180_BOUND))?.projection)
        assertEquals(Projection.CUBEMAP_3X2, parse(DetectionTestData.mkvCubemap())?.projection)
    }

    @Test
    fun matroskaTypeWhenKnown() {
        assertEquals(Projection.FLAT, parse(null, MetaProjectionType.RECTANGULAR)?.projection)
        assertEquals(Projection.ERP_360, parse(null, MetaProjectionType.EQUIRECTANGULAR)?.projection)
        assertEquals(Projection.CUBEMAP_3X2, parse(ByteArray(12), MetaProjectionType.CUBEMAP)?.projection)
        assertEquals(Projection.MESH, parse(ByteArray(40), MetaProjectionType.MESH)?.projection)
    }

    @Test
    fun unknownOrMalformedIsNull() {
        assertNull(parse(null))
        assertNull(parse(ByteArray(0)))
        assertNull(parse(ByteArray(7)))
        // proj box whose child claims more bytes than there are.
        val broken = DetectionTestData.mp4ProjEqui(0).also { it[8 + 3] = 0x7f }
        assertNull(parse(broken))
    }
}
