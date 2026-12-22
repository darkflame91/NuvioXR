package com.nuvio.tv.xr.disc

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.nuvio.xr.bitstream.disc.RangeOpener
import com.nuvio.xr.bitstream.disc.UdfFileStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** Byte ranges of the image at [uri] through the player's own data sources, so with its client, headers and errors. */
@UnstableApi
internal class ImageRangeOpener(
    private val uri: Uri,
    private val sources: DataSource.Factory,
    private val listeners: List<TransferListener> = emptyList()
) : RangeOpener {
    private val isHttp = uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)

    @Volatile
    override var imageSize = -1L
        private set

    /** False once the server answered with something else than the range it was asked for. */
    @Volatile
    var supportsRanges = true
        private set

    @Volatile
    var requests = 0
        private set

    override fun open(offset: Long, length: Long): InputStream {
        // Without ranges, a request further in would download everything before it first.
        if (!supportsRanges && offset > 0) throw IOException("The server ignores range requests")
        val source = sources.createDataSource()
        listeners.forEach(source::addTransferListener)
        val http = HeaderListener().also(source::addTransferListener)
        requests++
        try {
            source.open(DataSpec.Builder().setUri(uri).setPosition(offset).setLength(length).build())
            if (isHttp) {
                val range = ContentRange.parse(http.header("Content-Range"))
                if (range?.start != offset) supportsRanges = false else if (range.total > 0) imageSize = range.total
                if (!supportsRanges && offset > 0) throw IOException("The server ignores range requests")
            }
        } catch (e: Throwable) {
            runCatching { source.close() }
            throw e
        }
        return object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
            override fun read(buffer: ByteArray, off: Int, len: Int): Int =
                source.read(buffer, off, len).let { if (it == C.RESULT_END_OF_INPUT) -1 else it }
            override fun close() = source.close()
        }
    }
}

/**
 * The response headers of the source that did the transfer. Asking the outer source is not enough: upstream's
 * `LoggingDataSource` delegates [DataSource] with `by`, which leaves out Java default methods such as this getter.
 */
@UnstableApi
private class HeaderListener : TransferListener {
    private var headers: Map<String, List<String>> = emptyMap()

    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        headers = source.responseHeaders
    }
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
}

/** `Content-Range: bytes <start>-<end>/<total or *>`; [total] is -1 when the server doesn't say. */
internal class ContentRange(val start: Long, val total: Long) {
    companion object {
        private val PATTERN = Regex("\\s*bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)\\s*", RegexOption.IGNORE_CASE)

        fun parse(value: String?): ContentRange? {
            val (start, _, total) = PATTERN.matchEntire(value ?: return null)?.destructured ?: return null
            return ContentRange(start.toLongOrNull() ?: return null, total.toLongOrNull() ?: -1L)
        }
    }
}

/**
 * Opens `nuvioiso://<disc>/<path on the disc>` (P4.5b, hook H37) and leaves every other address to [upstream], through
 * which it also reads the image. A refused disc fails here with its reason, without retries.
 */
@UnstableApi
internal class IsoFileDataSource(
    private val upstream: DataSource.Factory,
    private val discs: (String) -> IsoDisc?,
    private val refusalMessage: (IsoRefusal) -> String
) : DataSource {
    private val listeners = ArrayList<TransferListener>()
    private var other: DataSource? = null
    private var stream: UdfFileStream? = null
    private var openedUri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun getUri(): Uri? = other?.uri ?: openedUri

    override fun getResponseHeaders(): Map<String, List<String>> = other?.responseHeaders ?: emptyMap()

    override fun open(dataSpec: DataSpec): Long {
        close()
        val uri = dataSpec.uri
        if (uri.scheme != XrDisc.SCHEME) {
            val source = upstream.createDataSource()
            listeners.forEach(source::addTransferListener)
            other = source
            return source.open(dataSpec)
        }
        if (uri.host == XrDisc.REFUSED_HOST) throw refusal(uri)
        val disc = discs(uri.host.orEmpty()) ?: throw FileNotFoundException("Disc image ${uri.host} is not open")
        val path = uri.path.orEmpty()
        val file = disc.file(path) ?: throw FileNotFoundException("No $path on the disc")
        if (dataSpec.position > file.length) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        val opener = ImageRangeOpener(Uri.parse(disc.imageUrl), upstream, listeners)
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else dataSpec.length
        val opened = UdfFileStream(file, disc.cache, opener, dataSpec.position, length, skipped = disc.stereo(path)?.skipped)
        stream = opened
        openedUri = uri
        return opened.remaining
    }

    /** Neither the loader nor the player retries this: the code is not one of theirs, the cause stops the loader. */
    private fun refusal(uri: Uri): IOException {
        val refusal = IsoRefusal.entries.firstOrNull { it.name == uri.lastPathSegment } ?: IsoRefusal.UNREADABLE
        return DataSourceException(
            refusalMessage(refusal),
            DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE),
            PlaybackException.ERROR_CODE_NOT_SUPPORTED
        )
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        other?.let { return it.read(buffer, offset, length) }
        val opened = stream ?: throw IOException("Not open")
        val read = opened.read(buffer, offset, length)
        return if (read < 0) C.RESULT_END_OF_INPUT else read
    }

    override fun close() {
        val source = other
        val opened = stream
        other = null
        stream = null
        openedUri = null
        try {
            opened?.close()
        } finally {
            source?.close()
        }
    }
}
