package com.nuvio.tv.xr

import com.nuvio.tv.data.remote.dto.GitHubReleaseDto
import com.nuvio.tv.updater.ReleaseSelector
import com.nuvio.tv.updater.UpdateChannel
import com.nuvio.tv.updater.VersionUtils
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Through upstream's own functions, so it also fails when hook H69 is lost. The same order is tested in test_upstream_sync.py. */
class XrVersionTest {
    private val ascending = listOf(
        "1.1.0-xr-9.99.99",
        "1.2.0-beta-xr-3.0",
        "1.2.0-beta.9", // builds from before our own version
        "1.2.0-beta.9-xr-1.0",
        "1.2.0-beta.10-xr-1.0",
        "1.2.0-beta.10-xr-1.0.1",
        "1.2.0-beta.10-xr-1.1",
        "1.2.0-beta.10-xr-1.2",
        "1.2.0-beta.10-xr-1.10",
        "1.2.0-beta.10-xr-2.0",
        "1.2.0-beta.11-xr-1.1",
        "1.2.0-rc.1-xr-1.1",
        "1.2.0-xr-1.1",
        "1.2.0-xr-1.10",
        "1.2.1-beta.1-xr-1.0",
        "1.2.1-xr-1.0",
        "1.10.0-beta.1-xr-1.0",
    )

    @Test
    fun `every later version is newer than every earlier one`() {
        ascending.forEachIndexed { i, older ->
            assertFalse(VersionUtils.isRemoteNewer(older, older), older)
            ascending.drop(i + 1).forEach { newer ->
                assertTrue(VersionUtils.isRemoteNewer(newer, older), "$newer > $older")
                assertFalse(VersionUtils.isRemoteNewer(older, newer), "$older < $newer")
            }
        }
    }

    @Test
    fun `only the upstream part decides about a pre-release`() {
        assertTrue(VersionUtils.isPrerelease("1.2.0-beta.10-xr-1.0"))
        assertFalse(VersionUtils.isPrerelease("1.2.0-xr-1.0"))
        assertEquals(UpdateChannel.BETA, UpdateChannel.defaultForVersion("1.2.0-beta.10-xr-1.0"))
        assertEquals(UpdateChannel.STABLE, UpdateChannel.defaultForVersion("1.2.0-xr-1.0"))
    }

    @Test
    fun `channels, drafts and pre-releases follow upstream's rules`() {
        val releases = listOf(
            release("1.2.0-beta.9-xr-1.1", prerelease = true),
            release("1.2.0-beta.10-xr-1.1", prerelease = true),
            release("1.1.1-xr-1.0"),
            release("1.3.0-xr-1.2", draft = true),
        )
        fun tags(channel: UpdateChannel) = ReleaseSelector.eligibleReleases(releases, channel).map { it.tagName }
        assertEquals(listOf<String?>("1.1.1-xr-1.0"), tags(UpdateChannel.STABLE))
        assertEquals(listOf<String?>("1.2.0-beta.10-xr-1.1", "1.2.0-beta.9-xr-1.1", "1.1.1-xr-1.0"), tags(UpdateChannel.BETA))
    }

    @Test
    fun `other names are left to upstream`() {
        listOf("1.2.0-beta.10", "1.2.0", "nightly", "nightly-xr-1.0", "1.2.0-xr-1", "").forEach { assertNull(XrVersion.parse(it), it) }
        assertNotNull(VersionUtils.parse("v1.2.0-beta.10-xr-1.0"))
    }

    private fun release(tag: String, draft: Boolean = false, prerelease: Boolean = false) =
        GitHubReleaseDto(tagName = tag, name = "NuvioXR $tag", draft = draft, prerelease = prerelease)
}
