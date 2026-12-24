package com.nuvio.tv.xr.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ts.TsPayloadReader
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.DiscProbe
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import com.nuvio.tv.ui.screens.player.PlayerChapter
import com.nuvio.tv.ui.screens.player.PlayerChapters
import com.nuvio.tv.ui.screens.player.PlayerRuntimeController
import com.nuvio.tv.ui.screens.player.clearChapterSkipState
import com.nuvio.tv.ui.screens.player.recomputeMergedSkipIntervals
import com.nuvio.tv.ui.screens.player.showDiscTitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * NuvioXR hooks H35 to H38, H45, H46, H56, H57, H59 and H60 (notes:UPSTREAM_HOOKS): Blu-ray disc images as a stream (P4.5b,
 * notes:ARCHITECTURE-iso I7).
 *
 * A disc image is presented to the player as what it already plays: a [RemoteLayout.Playlist] of the main title's
 * clips, with addresses that point inside the image. Without [images], that is outside the xr build, every function
 * leaves upstream behaviour alone.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal object XrDiscHooks {
    interface DiscImages {
        /** Whether [name], a url or a file name, says that it is a disc image. */
        fun isImageName(name: String): Boolean

        /**
         * The main title of the image at [url], a title that fails with the reason, or null when it is no image.
         * [named]: the stream says that it is one.
         */
        suspend fun probe(url: String, headers: Map<String, String>, named: Boolean): RemoteLayout?

        /** Whether [layout] is a title from the image at [url] that can still be read; null when it is no image title. */
        fun belongsTo(layout: RemoteLayout, url: String): Boolean?

        /** The titles of the disc [layout] is from, its film named as the current one; null when there is nothing to choose. */
        fun titles(layout: RemoteLayout): DiscProbe?

        /** The first time for the disc of [layout]: what logs its menu type (BL41a), blocking. Null otherwise. */
        fun menuLog(layout: RemoteLayout): (() -> Unit)? = null

        /** A title's audio and subtitle languages; null when it is no image title. Blocking. */
        fun titleLanguages(title: RemoteLayout.Playlist): Pair<List<String>, List<String>>?

        /** Where a title's chapters start (P4.5g); null when it is no image title. */
        fun chapterStartsMs(title: RemoteLayout.Playlist): List<Long>? = null

        /** Adds the addresses inside images to what [upstream] can open. */
        fun wrap(upstream: DataSource.Factory): DataSource.Factory

        /** Fails the stream at [url] with a message when its provider sends a notice video instead ([promisedSize]: what the addon told). */
        fun watch(upstream: DataSource.Factory, url: String, promisedSize: Long?): DataSource.Factory

        /** For one extractor of the Blu-ray clip at [uri], which [sources] can open. */
        fun clipStereo(uri: Uri, sources: DataSource.Factory): ClipStereo
    }

    /** Joins the second view of an MVC clip to its base view (P4.5d). */
    interface ClipStereo {
        /** The clip's payload readers, with one for a second view in the same clip. */
        fun payloadReaders(delegate: TsPayloadReader.Factory): TsPayloadReader.Factory

        fun wrap(extractor: Extractor): Extractor
    }

    /** Set once by the xr flavor; null everywhere else. */
    @Volatile
    var images: DiscImages? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    /** The stream being started and its size in bytes, when the addon told it. */
    @Volatile
    private var promised: Pair<String, Long?>? = null

    /**
     * H35: before a start. Reads the image at once when [url], [filename] or the response headers name one, as it can
     * never play any other way. Everything else returns [current] without a request.
     */
    suspend fun beforeStart(
        url: String,
        headers: Map<String, String>,
        filename: String?,
        responseHeaders: Map<String, String>,
        current: RemoteLayout?,
        videoSize: Long? = null
    ): RemoteLayout? {
        val images = images ?: return current
        promised = url to videoSize
        if (current != null && images.belongsTo(current, url) != false) return current
        val disposition = responseHeaders.entries.firstOrNull { it.key.equals("Content-Disposition", ignoreCase = true) }?.value
        // A title of another address, as after a refreshed link, is an image whatever this address is called.
        val named = current != null || listOfNotNull(url, filename, disposition).any(images::isImageName)
        return if (named) guarded { images.probe(url, headers, named) } else null
    }

    /** H36: after a stream failed to parse, for images whose address does not say what they are. */
    suspend fun afterParsingError(url: String, headers: Map<String, String>): RemoteLayout? =
        images?.let { guarded { it.probe(url, headers, named = false) } }

    /**
     * H56: after H35, offers the titles of the image that [PlayerRuntimeController.currentStreamBluray] is from in
     * upstream's title list, once per disc: a later start, of a title picked there, leaves the list and the film's
     * position alone.
     */
    fun showTitles(controller: PlayerRuntimeController) {
        val images = images ?: return
        val layout = controller.currentStreamBluray ?: return
        // BL41a: only once the picture runs, so that the start never waits for it.
        images.menuLog(layout)?.let { log ->
            controller.scope.launch {
                controller.uiState.first { it.isPlaying }
                withContext(Dispatchers.IO) { log() }
            }
        }
        val disc = images.titles(layout) ?: return
        val first = disc.titles.firstOrNull() ?: return
        if (controller.discTitlePlaylists[first.name] == first) return
        controller.showDiscTitles(disc)
    }

    /** H57: the languages of an image's title; null for any other title. Blocking. */
    @JvmStatic
    fun titleLanguages(title: RemoteLayout.Playlist): Pair<List<String>, List<String>>? = images?.titleLanguages(title)

    /**
     * H59: the chapters of the image title [layout], for upstream's chapter list, without names as discs have none
     * (the list then numbers them); empty for fewer than two. Null for anything else.
     */
    fun chapters(layout: RemoteLayout?): List<PlayerChapter>? {
        val starts = images?.chapterStartsMs(layout as? RemoteLayout.Playlist ?: return null) ?: return null
        return PlayerChapters.normalize(starts.map { PlayerChapter(it, null) })
    }

    /** H60: another title of the disc starts; the chapters of the last one go. */
    fun clearChapters(controller: PlayerRuntimeController) {
        if (images == null) return
        controller.clearChapterSkipState()
        controller.recomputeMergedSkipIntervals()
        controller._uiState.update { it.copy(chapters = emptyList(), showChaptersPanel = false) }
    }

    /** H37: the data source of a playlist's clips. */
    @JvmStatic
    fun wrapClipDataSource(upstream: DataSource.Factory): DataSource.Factory = images?.wrap(upstream) ?: upstream

    /** H38: on the loading thread, for each extractor of a Blu-ray clip, in an image or not. Null outside the xr build. */
    @JvmStatic
    fun clipStereo(uri: Uri, sources: DataSource.Factory): ClipStereo? = images?.clipStereo(uri, sources)

    /** H46: the network source of an ordinary stream. */
    @JvmStatic
    fun watchStream(upstream: DataSource.Factory, url: String): DataSource.Factory =
        images?.watch(upstream, url, promised?.takeIf { it.first == url }?.second) ?: upstream

    /** H45: whether a file of a debrid account can be played although it is no video file. False outside the xr build. */
    @JvmStatic
    fun isPlayableImage(fileName: String): Boolean = images?.isImageName(fileName.trim().substringAfterLast('/')) == true

    /**
     * H45: the image to play from a release without a single video file. By [names], else the only one; with several
     * and no name that fits, the largest, but not for an episode, which could be on any of them.
     */
    fun <T> pickImage(files: List<T>, names: List<String?>, isEpisode: Boolean, path: (T) -> String, size: (T) -> Long): T? {
        val candidates = files.filter { isPlayableImage(path(it)) }
        val wanted = names.mapNotNull { it?.substringAfterLast('/')?.lowercase()?.removeSuffix(".iso")?.takeIf(String::isNotBlank) }
        return candidates.firstOrNull { path(it).substringAfterLast('/').lowercase().removeSuffix(".iso") in wanted }
            ?: candidates.singleOrNull()
            ?: if (isEpisode) null else candidates.maxByOrNull(size)
    }

    private suspend fun guarded(probe: suspend () -> RemoteLayout?): RemoteLayout? = try {
        probe()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("XrDisc", "disc image probe failed: ${e.javaClass.simpleName}")
        null
    }
}
