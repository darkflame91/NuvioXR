package com.nuvio.xr.runtime

/**
 * XrPerfSettingsLevelEXT (XR_EXT_performance_settings): a hint for a range of processor levels, not a clock. On Quest
 * `SUSTAINED_HIGH` holds the highest sustainable level and `BOOST` is time-limited (45 s at a time).
 */
enum class XrPerfLevel(
    /** XrPerfSettingsLevelEXT value. */
    val nativeValue: Int,
) {
    SUSTAINED_LOW(25), SUSTAINED_HIGH(50), BOOST(75);

    companion object {
        /** `sustained_low`, `sustained_high`, `boost` (case-insensitive); null otherwise. */
        fun parse(value: String?): XrPerfLevel? = entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
    }
}
