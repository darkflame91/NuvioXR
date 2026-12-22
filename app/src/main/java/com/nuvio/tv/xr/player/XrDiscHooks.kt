package com.nuvio.tv.xr.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import kotlinx.coroutines.CancellationException

/**
 * NuvioXR hooks H35 to H37 (notes:UPSTREAM_HOOKS): Blu-ray disc images as a stream (P4.5b,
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

        /** The main title of the image at [url], a title that fails with the reason, or null when it is no image. */
        suspend fun probe(url: String, headers: Map<String, String>): RemoteLayout?

        /** Whether [layout] is a title from the image at [url] that can still be read; null when it is no image title. */
        fun belongsTo(layout: RemoteLayout, url: String): Boolean?

        /** Adds the addresses inside images to what [upstream] can open. */
        fun wrap(upstream: DataSource.Factory): DataSource.Factory
    }

    /** Set once by the xr flavor; null everywhere else. */
    @Volatile
    var images: DiscImages? = null
        set(value) {
            if (BuildConfig.IS_XR_BUILD) field = value
        }

    /**
     * H35: before a start. Reads the image at once when [url], [filename] or the response headers name one, as it can
     * never play any other way. Everything else returns [current] without a request.
     */
    suspend fun beforeStart(
        url: String,
        headers: Map<String, String>,
        filename: String?,
        responseHeaders: Map<String, String>,
        current: RemoteLayout?
    ): RemoteLayout? {
        val images = images ?: return current
        if (current != null && images.belongsTo(current, url) != false) return current
        val disposition = responseHeaders.entries.firstOrNull { it.key.equals("Content-Disposition", ignoreCase = true) }?.value
        // A title of another address, as after a refreshed link, is an image whatever this address is called.
        val named = current != null || listOfNotNull(url, filename, disposition).any(images::isImageName)
        return if (named) guarded { images.probe(url, headers) } else null
    }

    /** H36: after a stream failed to parse, for images whose address does not say what they are. */
    suspend fun afterParsingError(url: String, headers: Map<String, String>): RemoteLayout? =
        images?.let { guarded { it.probe(url, headers) } }

    /** H37: the data source of a playlist's clips. */
    @JvmStatic
    fun wrapClipDataSource(upstream: DataSource.Factory): DataSource.Factory = images?.wrap(upstream) ?: upstream

    private suspend fun guarded(probe: suspend () -> RemoteLayout?): RemoteLayout? = try {
        probe()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("XrDisc", "disc image probe failed: ${e.javaClass.simpleName}: ${e.message}")
        null
    }
}
