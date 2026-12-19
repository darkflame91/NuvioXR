package com.nuvio.xr.bitstream.hevc

/**
 * HEVC level limits used to pick the output level of a double-rate rewrite (H.265 Annex A: Table A.8 MaxLumaPs,
 * Table A.9 MaxLumaSr for the Main / Main 10 profiles, §A.4.2 MaxDpbSize with maxDpbPicBuf = 6).
 */
object HevcLevels {
    data class Level(val idc: Int, val maxLumaPs: Long, val maxLumaSr: Long)

    val levels = listOf(
        Level(30, 36_864, 552_960),
        Level(60, 122_880, 3_686_400),
        Level(63, 245_760, 7_372_800),
        Level(90, 552_960, 16_588_800),
        Level(93, 983_040, 33_177_600),
        Level(120, 2_228_224, 66_846_720),
        Level(123, 2_228_224, 133_693_440),
        Level(150, 8_912_896, 267_386_880),
        Level(153, 8_912_896, 534_773_760),
        Level(156, 8_912_896, 1_069_547_520),
        Level(180, 35_651_584, 1_069_547_520),
        Level(183, 35_651_584, 2_139_095_040),
        Level(186, 35_651_584, 4_278_190_080),
    )

    fun byIdc(idc: Int): Level? = levels.firstOrNull { it.idc == idc }

    /** MaxDpbSize (A-2) for a picture of [picSizeInSamplesY] luma samples at [level]. */
    fun maxDpbSize(level: Level, picSizeInSamplesY: Long): Int {
        val maxDpbPicBuf = 6
        return when {
            picSizeInSamplesY <= level.maxLumaPs shr 2 -> minOf(4 * maxDpbPicBuf, 16)
            picSizeInSamplesY <= level.maxLumaPs shr 1 -> minOf(2 * maxDpbPicBuf, 16)
            picSizeInSamplesY <= (3 * level.maxLumaPs) shr 2 -> minOf((4 * maxDpbPicBuf) / 3, 16)
            else -> maxDpbPicBuf
        }
    }

    /**
     * The lowest level at or above [inputIdc] that holds a picture of [picSizeInSamplesY] samples, [dpbSize] pictures
     * in the DPB and a luma sample rate of [lumaSampleRate] (null: [rateFactor] times the input level's MaxLumaSr, the
     * most the input could use with [rateFactor] decoded pictures per input picture). An input level outside the table
     * (e.g. 0, unspecified) is kept; when no level fits, the highest is returned.
     */
    fun outputLevel(inputIdc: Int, picSizeInSamplesY: Long, dpbSize: Int, lumaSampleRate: Long?, rateFactor: Int = 2): Int {
        val input = byIdc(inputIdc) ?: return inputIdc
        val rate = lumaSampleRate ?: (rateFactor * input.maxLumaSr)
        return levels.firstOrNull {
            it.idc >= inputIdc && it.maxLumaPs >= picSizeInSamplesY && it.maxLumaSr >= rate && maxDpbSize(it, picSizeInSamplesY) >= dpbSize
        }?.idc ?: levels.last().idc
    }
}
