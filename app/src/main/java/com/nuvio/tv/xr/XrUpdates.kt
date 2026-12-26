package com.nuvio.tv.xr

import com.nuvio.tv.data.remote.api.GitHubReleaseApi
import com.nuvio.tv.data.remote.dto.GitHubReleaseDto
import retrofit2.Response

/**
 * The updater's view of our releases (hook H70, `NetworkModule.kt`). GitHub answers 404 while the fork's repo doesn't exist,
 * and on the stable channel while it has only betas. Upstream shows that as an error and its background job tries again and
 * again; here it means "no release", which upstream handles as "up to date".
 */
object XrUpdates {
    fun releases(api: GitHubReleaseApi, isXr: Boolean = XrFeaturePolicy.isXr): GitHubReleaseApi =
        if (isXr) NoReleaseIsNoError(api) else api

    private class NoReleaseIsNoError(private val api: GitHubReleaseApi) : GitHubReleaseApi {
        // A draft is never offered, so this stands for "none".
        override suspend fun getLatestRelease(owner: String, repo: String): Response<GitHubReleaseDto> =
            api.getLatestRelease(owner, repo).ifNotFound(GitHubReleaseDto(draft = true))

        override suspend fun getReleases(owner: String, repo: String, perPage: Int): Response<List<GitHubReleaseDto>> =
            api.getReleases(owner, repo, perPage).ifNotFound(emptyList())

        private fun <T> Response<T>.ifNotFound(none: T): Response<T> = if (code() == 404) Response.success(none) else this
    }
}
