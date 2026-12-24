package com.nuvio.tv.xr.debug

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendation
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.switchToEpisodeStream
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Debug builds only (P2.11 device check): puts the open player into the states around the end of a stream, which a raw
 * test URL cannot reach (it has no series, no next episode and no recommendations). `--es state <name>` of
 * [XrHandoffDebugReceiver]: `card` (next episode, countdown text), `searching`, `still`, `ask` (the end question comes
 * when the stream ends; use with a stream near its end), `recommend`, `error`, `episodes`, `sources`, `speed`, `nearEnd` (seek to 8 s
 * before the end), `clear`;
 * `--es nextUrl <url>` switches to that stream the way the next episode does. Nothing here asks an addon.
 */
internal object XrPlayerStateDebug {
    private val next = NextEpisodeInfo(
        videoId = "xr-debug:1:2", season = 1, episode = 2, title = "Debug episode", thumbnail = null, overview = null,
        released = "2020-01-01", hasAired = true, unairedMessage = null,
    )

    private val main = Handler(Looper.getMainLooper())

    private val page = PostPlayRecommendationUiState(
        recommendation = PostPlayRecommendation(
            id = "xr-debug", contentType = "movie", title = "Debug film", poster = null, backdrop = null, logo = null,
            description = "A page without a source.", releaseInfo = "2020", rating = null, genres = listOf("Drama"),
            runtime = null,
        ),
        recommendationCount = 1, isVisible = true,
    )

    fun set(name: String) {
        val vm = XrPlayerControlsLink.current?.viewModel ?: return Unit.also { Log.w("NuvioXR", "state debug: no player") }
        fun ui(change: (PlayerUiState) -> PlayerUiState) = vm.controller._uiState.update(change)
        when (name) {
            "card" -> ui { it.copy(nextEpisode = next, postPlayMode = PostPlayMode.AutoPlay(next, sourceName = "Local", countdownSec = 3)) }
            "searching" -> ui { it.copy(nextEpisode = next, postPlayMode = PostPlayMode.AutoPlay(next, searching = true)) }
            "still" -> ui { it.copy(nextEpisode = next, postPlayMode = PostPlayMode.StillWatching(next, countdownSec = 42)) }
            "ask" -> ui {
                it.copy(nextEpisode = next, streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM, streamAutoPlayNextEpisodeEnabled = false)
            }
            // Paused first: upstream clears a page of a title without a type at every timeline tick.
            "recommend" -> vm.exoPlayer?.pause().also { main.postDelayed({ recommendations(vm)?.value = page }, 1_500) }
            "error" -> ui { it.copy(error = "Debug error") }
            "episodes" -> ui { it.copy(showEpisodesPanel = true) }
            "sources" -> ui { it.copy(showSourcesPanel = true) }
            "speed" -> vm.onEvent(PlayerEvent.OnShowSpeedDialog)
            "audio" -> vm.onEvent(PlayerEvent.OnSelectAudioTrack((vm.uiState.value.selectedAudioTrackIndex + 1) % vm.uiState.value.audioTracks.size.coerceAtLeast(1)))  // HF23: the next one
            "nearEnd" -> vm.exoPlayer?.let { it.seekTo((it.duration - 8_000).coerceAtLeast(0)) }
            "clear" -> {
                ui { it.copy(nextEpisode = null, postPlayMode = null, error = null, showEpisodesPanel = false, showSourcesPanel = false, showSpeedDialog = false) }
                recommendations(vm)?.value = PostPlayRecommendationUiState()
            }
            else -> return Unit.also { Log.w("NuvioXR", "state debug: unknown '$name'") }
        }
        Log.i("NuvioXR", "state debug: $name")
    }

    fun switchTo(url: String) {
        val vm = XrPlayerControlsLink.current?.viewModel ?: return
        val stream = Stream(
            name = "XR debug", title = "Episode 2", description = null, url = url, ytId = null, infoHash = null, fileIdx = null,
            externalUrl = null, behaviorHints = null, addonName = "XR debug", addonLogo = null,
        )
        val video = Video(id = next.videoId, title = next.title, released = null, thumbnail = null, season = 1, episode = 2, overview = null)
        vm.controller.switchToEpisodeStream(stream, forcedTargetVideo = video, isAutoPlay = true)
        Log.i("NuvioXR", "state debug: switched to the next episode")
    }

    /** The controller's own state flow (private upstream; reflection is fine in a debug tool). */
    @Suppress("UNCHECKED_CAST")
    private fun recommendations(vm: Any): MutableStateFlow<PostPlayRecommendationUiState>? = runCatching {
        val controller = vm.javaClass.getDeclaredField("postPlayRecommendationController").apply { isAccessible = true }.get(vm)!!
        controller.javaClass.getDeclaredField("_uiState").apply { isAccessible = true }.get(controller) as MutableStateFlow<PostPlayRecommendationUiState>
    }.onFailure { Log.w("NuvioXR", "state debug: no recommendation state", it) }.getOrNull()
}
