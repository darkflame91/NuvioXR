package com.nuvio.tv.xr.disc

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import com.nuvio.tv.ui.screens.player.PlayerPlaybackNetworking
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.SkippedData
import com.nuvio.xr.bitstream.disc.UdfException
import com.nuvio.xr.bitstream.disc.UdfFile
import com.nuvio.xr.bitstream.disc.UdfImage
import com.nuvio.xr.runtime.XrLog
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** The second view of a 3D title's clip (P4.5d). [skipped] is where the base view's reader leaves what it passes of it. */
internal class StereoClip(val dependentPath: String, val baseIsRight: Boolean, val durationMs: Long) {
    val skipped = SkippedData()
}

/** An opened disc image. [file] serves any path on the disc. */
@UnstableApi
internal class IsoDisc(val id: String, val address: ImageAddress, val cache: BlockCache, private val image: UdfImage, private val stereo: Map<String, StereoClip> = emptyMap()) {
    private val files = HashMap<String, UdfFile>()

    /** For the path of a base view clip in 3D. */
    fun stereo(path: String): StereoClip? = stereo[path.trimStart('/')]

    fun file(path: String): UdfFile? {
        synchronized(files) { files[path] }?.let { return it }
        return image.file(path)?.also { synchronized(files) { files[path] = it } }
    }
}

/**
 * Blu-ray disc images for the player (P4.5b, hooks H35 to H37, notes:ARCHITECTURE-iso I7). Keeps the few discs
 * opened last, so that a retry or a source rebuilt for the same stream reads nothing again.
 */
@UnstableApi
internal class XrDisc(private val context: Context) : XrDiscHooks.DiscImages {
    private class Opened(val disc: IsoDisc, val layout: RemoteLayout.Playlist)

    private val nextId = AtomicInteger()
    private val opened = object : LinkedHashMap<String, Opened>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Opened>) = size > MAX_OPEN_DISCS
    }

    fun disc(id: String): IsoDisc? = synchronized(opened) { opened.values.firstOrNull { it.disc.id == id } }?.disc

    override fun isImageName(name: String): Boolean = isDiscImageName(name)

    override suspend fun probe(url: String, headers: Map<String, String>, named: Boolean): RemoteLayout? =
        withTimeoutOrNull(PROBE_TIMEOUT_MS) { runInterruptible(Dispatchers.IO) { open(url, headers, named) } }

    override fun watch(upstream: DataSource.Factory, url: String, promisedSize: Long?): DataSource.Factory =
        if (isHttp(url)) StreamAnswerWatch.Factory(upstream, url, promisedSize) { refusalMessage(it.refusal()) } else upstream

    private fun ProviderNotice.refusal() = when (this) {
        ProviderNotice.FAILED -> IsoRefusal.REPLACED
        ProviderNotice.PREPARING -> IsoRefusal.PREPARING
        ProviderNotice.REFUSED -> IsoRefusal.REFUSED
    }

    override fun belongsTo(layout: RemoteLayout, url: String): Boolean? {
        val first = (layout as? RemoteLayout.Playlist)?.segmentUrls?.firstOrNull() ?: return null
        if (!first.startsWith("$SCHEME://")) return null
        // A refusal has no disc: asked again on the next start, the server may answer differently.
        return disc(Uri.parse(first).host.orEmpty())?.address?.original == url
    }

    override fun clipStereo(uri: Uri, sources: DataSource.Factory): XrDiscHooks.ClipStereo {
        val disc = if (uri.scheme == SCHEME) disc(uri.host.orEmpty()) else null
        val clip = disc?.stereo(uri.path.orEmpty()) ?: return ClipStereo(null)
        return ClipStereo(runCatching { SeparateView.open(uri, disc, clip, sources) }.getOrElse { e ->
            Log.w(TAG, "no second view for ${uri.lastPathSegment}: $e")
            null
        })
    }

    override fun wrap(upstream: DataSource.Factory): DataSource.Factory =
        DataSource.Factory { IsoFileDataSource(upstream, ::disc, ::refusalMessage) }

    /** Blocking. Null when there is no disc image at [url]; network errors are thrown. */
    private fun open(url: String, headers: Map<String, String>, named: Boolean): RemoteLayout.Playlist? {
        val cleanHeaders = PlayerMediaSourceFactory.sanitizeHeaders(headers)
        val key = "$url\n${cleanHeaders.toSortedMap()}"
        synchronized(opened) { opened[key] }?.let { return it.layout }

        val startedAt = android.os.SystemClock.elapsedRealtime()
        val http = PlayerPlaybackNetworking.createHttpDataSourceFactory(cleanHeaders, useLongReadTimeout = PlayerMediaSourceFactory.isLoopbackUrl(url))
        val address = ImageAddress(url)
        val opener = ImageRangeOpener(address, DefaultDataSource.Factory(context, http))
        val cache = BlockCache(opener)
        return try {
            var kind = UdfImage.Kind.NONE
            var start = ByteArray(0)
            val isImage = cache.readHead(HEAD_BYTES) { head -> start = head; UdfImage.recognize(head).also { kind = it } != UdfImage.Kind.NONE }
            if (!isImage) {
                val answer = address.lastAnswer
                XrLog.i(
                    "iso", "not a disc image", "named" to named, "requests" to address.requests, "status" to answer?.status,
                    "type" to answer?.contentType, "size" to answer?.size, "redirected" to answer?.redirected
                )
                val notice = if (named) ProviderNotice.insteadOfImage(address.resolved, start, answer?.size ?: -1) else null
                return notice?.let { refused(it.refusal(), IOException("a notice video instead of the image")) }
            }
            if (!address.supportsRanges) throw IsoRefusedException(IsoRefusal.NO_RANGES, "The server ignores range requests")
            if (kind != UdfImage.Kind.UDF) throw IsoRefusedException(IsoRefusal.NOT_BLURAY, "ISO 9660 only")
            val image = UdfImage.open(cache)
            val title = IsoTitleFinder.find(image, cache, opener)
            val stereo = title.clips.mapNotNull { clip ->
                clip.dependent?.let { "$STREAMS/${clip.fileName}" to StereoClip("$STREAMS/$it", title.baseIsRight, clip.durationMs) }
            }.toMap()
            val disc = IsoDisc("d${nextId.incrementAndGet()}", address, cache, image, stereo)
            val layout = RemoteLayout.Playlist(
                name = title.playlist,
                segmentUrls = title.clips.map { "$SCHEME://${disc.id}/$STREAMS/${Uri.encode(it.fileName)}" },
                durationsMs = title.clips.map { it.durationMs }
            )
            synchronized(opened) { opened[key] = Opened(disc, layout) }
            XrLog.i(
                "iso",
                "opened ${disc.id}: size=${opener.imageSize} title=${title.playlist} clips=${title.clips.size} " +
                    "stereo=${title.clips.count { it.dependent != null }}${if (title.baseIsRight) " (base view right)" else ""} " +
                    "extents=${disc.file("$STREAMS/${title.clips.first().fileName}")?.extents?.size} " +
                    "durationMs=${layout.durationsMs.sum()} requests=${address.requests} ms=${android.os.SystemClock.elapsedRealtime() - startedAt}"
            )
            layout
        } catch (e: IsoRefusedException) {
            refused(e.refusal, e)
        } catch (e: UdfException) {
            refused(IsoRefusal.UNREADABLE, e)
        } catch (e: EOFException) {
            refused(IsoRefusal.UNREADABLE, e)
        }
    }

    /** A title that fails when it is opened: the reason then takes the player's own way to the user, or to the next source. */
    private fun refused(refusal: IsoRefusal, cause: Exception): RemoteLayout.Playlist {
        XrLog.w("iso", "refused: $refusal: ${cause.message}")
        return RemoteLayout.Playlist(name = refusal.name, segmentUrls = listOf("$SCHEME://$REFUSED_HOST/${refusal.name}"))
    }

    private fun refusalMessage(refusal: IsoRefusal): String = context.getString(messageOf(refusal))

    @StringRes
    private fun messageOf(refusal: IsoRefusal): Int = when (refusal) {
        IsoRefusal.NO_RANGES -> R.string.xr_iso_error_no_ranges
        IsoRefusal.NOT_BLURAY -> R.string.xr_iso_error_not_bluray
        IsoRefusal.ENCRYPTED -> R.string.xr_iso_error_encrypted
        IsoRefusal.UNREADABLE -> R.string.xr_iso_error_unreadable
        IsoRefusal.REPLACED -> R.string.xr_notice_error_failed
        IsoRefusal.PREPARING -> R.string.xr_notice_error_preparing
        IsoRefusal.REFUSED -> R.string.xr_notice_error_refused
    }

    companion object {
        const val TAG = "XrDisc"
        const val SCHEME = "nuvioiso"
        private const val STREAMS = "BDMV/STREAM"
        const val REFUSED_HOST = "refused"
        private const val MAX_OPEN_DISCS = 3
        private const val PROBE_TIMEOUT_MS = 45_000L

        /** On a Blu-ray the volume structures and most or all of the directories lie in the first megabyte. */
        private const val HEAD_BYTES = 1 shl 20
    }
}
