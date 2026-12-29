package com.nuvio.tv.xr.disc

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.BlurayClipInfo
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.DiscProbe
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.RemoteLayout
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import com.nuvio.tv.ui.screens.player.PlayerPlaybackNetworking
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.SkippedData
import com.nuvio.xr.bitstream.disc.UdfException
import com.nuvio.xr.bitstream.disc.UdfFile
import com.nuvio.xr.bitstream.disc.UdfImage
import com.nuvio.xr.bitstream.h264.OffsetTimeline
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** The second view of a 3D title's clip. [skipped] is where the base view's reader leaves what it passes of it. */
internal class StereoClip(
    val dependentPath: String, val baseIsRight: Boolean, val durationMs: Long,
    /** The clip's depth values by PGS PID; null when the playlist has no such table. */
    val subtitleOffsets: Map<Int, OffsetTimeline.PgOffset>? = null
) {
    val skipped = SkippedData()
}

/** An opened disc image. [file] serves any path on the disc. */
@UnstableApi
internal class IsoDisc(val id: String, val address: ImageAddress, val cache: BlockCache, private val image: UdfImage, private val stereo: Map<String, StereoClip> = emptyMap()) {
    private val files = HashMap<String, UdfFile>()

    /** By playlist name, for the titles that can be played. Set once, before the disc is shared. */
    var chapterStartsMs: Map<String, List<Long>> = emptyMap()

    /** Set once the menu type is being logged. */
    val menuLogged = AtomicBoolean()

    /** See [DiscMenu.describe]. Blocking. */
    fun menuLine(): String? = DiscMenu.describe(image, cache)

    /** A whole small file of the disc, such as a clip's information. Blocking. */
    fun bytes(path: String, limit: Int): ByteArray? = file(path)?.let { image.readBytes(it, limit) }

    /** For the path of a base view clip in 3D. */
    fun stereo(path: String): StereoClip? = stereo[path.trimStart('/')]

    fun file(path: String): UdfFile? {
        synchronized(files) { files[path] }?.let { return it }
        return image.file(path)?.also { synchronized(files) { files[path] = it } }
    }
}

/**
 * Blu-ray disc images for the player (hooks H35 to H37). Keeps the few discs opened last, so that a retry or a source
 * rebuilt for the same stream reads nothing again.
 */
@UnstableApi
internal class XrDisc(private val context: Context) : XrDiscHooks.DiscImages {
    private class Opened(val disc: IsoDisc, val layout: RemoteLayout.Playlist, val titles: DiscProbe?)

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

    override fun titles(layout: RemoteLayout): DiscProbe? {
        val first = (layout as? RemoteLayout.Playlist)?.segmentUrls?.firstOrNull() ?: return null
        if (!first.startsWith("$SCHEME://")) return null
        val id = Uri.parse(first).host.orEmpty()
        return synchronized(opened) { opened.values.firstOrNull { it.disc.id == id }?.titles }
    }

    override fun menuLog(layout: RemoteLayout): (() -> Unit)? {
        val first = (layout as? RemoteLayout.Playlist)?.segmentUrls?.firstOrNull() ?: return null
        if (!first.startsWith("$SCHEME://")) return null
        val disc = disc(Uri.parse(first).host.orEmpty())?.takeIf { it.menuLogged.compareAndSet(false, true) } ?: return null
        // The class of a failure only: a network error's message can hold the address.
        return {
            runCatching { disc.menuLine() }
                .onSuccess { if (it != null) XrLog.i("iso", it) else XrLog.w("iso", "menu type not read: index.bdmv not understood") }
                .onFailure { XrLog.w("iso", "menu type not read: ${it.javaClass.simpleName}") }
        }
    }

    override fun titleLanguages(title: RemoteLayout.Playlist): Pair<List<String>, List<String>>? {
        val uri = Uri.parse(title.segmentUrls.firstOrNull() ?: return null)
        if (uri.scheme != SCHEME) return null
        val none = emptyList<String>() to emptyList<String>()
        val info = BlurayClipInfo.clipInfoPath(uri.path.orEmpty()) ?: return none
        val bytes = runCatching { disc(uri.host.orEmpty())?.bytes(info, BlurayClipInfo.MAX_BYTES) }.getOrNull() ?: return none
        return trackLanguages(BlurayClipInfo.parseLanguages(bytes))
    }

    override fun chapterStartsMs(title: RemoteLayout.Playlist): List<Long>? {
        val uri = Uri.parse(title.segmentUrls.firstOrNull() ?: return null)
        if (uri.scheme != SCHEME) return null
        return disc(uri.host.orEmpty())?.chapterStartsMs?.get(title.name).orEmpty()
    }

    override fun clipStereo(uri: Uri, sources: DataSource.Factory): XrDiscHooks.ClipStereo {
        val disc = if (uri.scheme == SCHEME) disc(uri.host.orEmpty()) else null
        val clip = disc?.stereo(uri.path.orEmpty()) ?: return ClipStereo(null)
        return ClipStereo(runCatching { SeparateView.open(uri, disc, clip, sources) }.getOrElse { e ->
            // An exception's message can hold the address: the class only.
            Log.w(TAG, "no second view for ${uri.lastPathSegment}: ${e.javaClass.simpleName}")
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
            // The second views by base clip, for all titles; where two titles share a clip the film's wins.
            val stereo = HashMap<String, StereoClip>()
            for (each in listOf(title) + title.titles) for (clip in each.clips) {
                val dependent = clip.dependent ?: continue
                stereo.getOrPut("$STREAMS/${clip.fileName}") { StereoClip("$STREAMS/$dependent", each.baseIsRight, clip.durationMs, clip.subtitleOffsets) }
            }
            val disc = IsoDisc("d${nextId.incrementAndGet()}", address, cache, image, stereo)
            disc.chapterStartsMs = (title.titles + title).associate { it.playlist to it.chapterStartsMs }
            fun playlist(of: IsoTitle) = RemoteLayout.Playlist(
                name = of.playlist,
                segmentUrls = of.clips.map { "$SCHEME://${disc.id}/$STREAMS/${Uri.encode(it.fileName)}" },
                durationsMs = of.clips.map { it.durationMs }
            )
            val layout = playlist(title)
            val titles = title.titles.takeIf { it.isNotEmpty() }?.let { all -> DiscProbe(layout, title.playlist, all.map(::playlist)) }
            synchronized(opened) { opened[key] = Opened(disc, layout, titles) }
            XrLog.i(
                "iso",
                "opened ${disc.id}: size=${opener.imageSize} title=${title.playlist} clips=${title.clips.size} " +
                    "stereo=${title.clips.count { it.dependent != null }}${if (title.baseIsRight) " (base view right)" else ""} " +
                    "extents=${disc.file("$STREAMS/${title.clips.first().fileName}")?.extents?.size} " +
                    "durationMs=${layout.durationsMs.sum()} titles=${titles?.titles?.size ?: 1} requests=${address.requests} ms=${android.os.SystemClock.elapsedRealtime() - startedAt}"
            )
            layout
        } catch (e: IsoRefusedException) {
            refused(e.refusal, e)
        } catch (e: UdfException) {
            refused(IsoRefusal.UNREADABLE, e)
        } catch (e: EOFException) {
            refused(IsoRefusal.UNREADABLE, e)
        } catch (e: OutOfMemoryError) {
            // No real disc needs that much; one made to must not take the app down.
            refused(IsoRefusal.UNREADABLE, e)
        }
    }

    /** A title that fails when it is opened: the reason then takes the player's own way to the user, or to the next source. */
    private fun refused(refusal: IsoRefusal, cause: Throwable): RemoteLayout.Playlist {
        // Messages can hold addresses or names; debug builds only.
        XrLog.w("iso", "refused: $refusal: ${if (XrDiag.verbose) cause.message else cause.javaClass.simpleName}")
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
