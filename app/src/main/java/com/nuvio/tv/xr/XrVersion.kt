package com.nuvio.tv.xr

import com.nuvio.tv.updater.SemanticVersion
import com.nuvio.tv.updater.VersionUtils

/**
 * Our version names, `<upstream version>-xr-<xr version>` such as `1.2.0-beta.10-xr-1.0`, for upstream's updater (hook H69).
 * Upstream reads the `10-xr-1` in it as text, which puts beta.10 before beta.9, and takes `1.2.0-xr-1.0` for a pre-release.
 *
 * Order: upstream's version, then ours. Our part becomes further numbers of the pre-release; a stable version has none
 * (it would count as a beta), so there our part goes into the low digits of the patch number.
 */
internal object XrVersion {
    private val PATTERN = Regex("(.+)-xr-(\\d)\\.(\\d{1,2})(?:\\.(\\d{1,2}))?")
    private const val PATCH_STEP = 1_000_000L

    /** Null for any other name; upstream's own parser reads those. */
    fun parse(name: String): SemanticVersion? {
        val match = PATTERN.matchEntire(name) ?: return null
        val upstream = VersionUtils.parse(match.groupValues[1]) ?: return null
        val ours = match.groupValues.drop(2).map { it.ifEmpty { "0" }.toLong() }
        return if (upstream.prerelease.isEmpty()) {
            upstream.copy(patch = upstream.patch * PATCH_STEP + ours[0] * 10_000 + ours[1] * 100 + ours[2])
        } else {
            // The "0" keeps our numbers apart from upstream's: "beta" with xr 3.0 is still older than "beta.2".
            upstream.copy(patch = upstream.patch * PATCH_STEP, prerelease = upstream.prerelease + "0" + ours.map(Long::toString))
        }
    }
}
