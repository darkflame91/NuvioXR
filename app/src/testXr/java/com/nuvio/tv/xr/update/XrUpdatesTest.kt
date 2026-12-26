package com.nuvio.tv.xr.update

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.remote.api.GitHubReleaseApi
import com.nuvio.tv.data.remote.dto.GitHubAssetDto
import com.nuvio.tv.data.remote.dto.GitHubReleaseDto
import com.nuvio.tv.updater.NoEligibleUpdateException
import com.nuvio.tv.updater.UpdateChannel
import com.nuvio.tv.updater.UpdateRepository
import com.nuvio.tv.updater.VersionUtils
import com.nuvio.tv.xr.XrUpdates
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response

/** Upstream's update check with the fork's coordinates (P6.5). */
class XrUpdatesTest {
    @Test
    fun `the updater looks at our releases only`() {
        assertEquals("darkflame91/NuvioXR", "${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}")
        assertTrue(Regex(".+-xr-\\d\\.\\d+(\\.\\d+)?").matches(BuildConfig.VERSION_NAME), BuildConfig.VERSION_NAME)
        assertTrue(BuildConfig.VERSION_CODE > 108_800_000)
    }

    // NoEligibleUpdateException is what upstream's screens show as "up to date" and its job doesn't retry.
    @Test
    fun `no repo or no release means no update, after one request`() = runTest {
        UpdateChannel.entries.forEach { channel ->
            val api = FakeApi(code = 404)
            val error = UpdateRepository(XrUpdates.releases(api)).getLatestUpdate(channel).exceptionOrNull()
            assertIs<NoEligibleUpdateException>(error)
            assertEquals(1, api.requests)
        }
    }

    @Test
    fun `other errors stay errors`() = runTest {
        val result = UpdateRepository(XrUpdates.releases(FakeApi(code = 500))).getLatestUpdate(UpdateChannel.BETA)
        assertEquals("GitHub API error: 500", result.exceptionOrNull()?.message)
    }

    @Test
    fun `the newest release is found by its tag`() = runTest {
        val api = FakeApi(listOf(release("1.2.0-beta.99-xr-1.0"), release("1.2.0-beta.100-xr-1.0"), release("1.2.0-beta.100-xr-1.1")))
        val update = UpdateRepository(XrUpdates.releases(api)).getLatestUpdate(UpdateChannel.BETA).getOrThrow()
        assertEquals("1.2.0-beta.100-xr-1.1", update.tag)
        assertEquals("NuvioXR-1.2.0-beta.100-xr-1.1-arm64-v8a.apk", update.assetName)
        assertTrue(VersionUtils.isRemoteNewer(update.tag, "1.2.0-beta.10-xr-1.0"))
    }

    private fun release(tag: String) = GitHubReleaseDto(
        tagName = tag,
        prerelease = true,
        assets = listOf(GitHubAssetDto("NuvioXR-$tag-arm64-v8a.apk", "https://example.invalid/$tag")),
    )

    private class FakeApi(private val releases: List<GitHubReleaseDto> = emptyList(), private val code: Int = 200) : GitHubReleaseApi {
        var requests = 0

        override suspend fun getLatestRelease(owner: String, repo: String) = answer(releases.firstOrNull() ?: GitHubReleaseDto())

        override suspend fun getReleases(owner: String, repo: String, perPage: Int) = answer(releases)

        private fun <T> answer(body: T): Response<T> {
            requests++
            return if (code == 200) Response.success(body) else Response.error(code, "".toResponseBody())
        }
    }
}
