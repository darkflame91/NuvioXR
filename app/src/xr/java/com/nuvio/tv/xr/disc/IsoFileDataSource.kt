package com.nuvio.tv.xr.disc

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.nuvio.xr.bitstream.disc.RangeOpener
import com.nuvio.xr.bitstream.disc.UdfFileStream
import com.nuvio.xr.runtime.XrLog
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** Byte ranges of the image at [address] through the player's own data sources, so with its client, headers and errors. */
@UnstableApi
internal class ImageRangeOpener(
    private val address: ImageAddress,
    private val sources: DataSource.Factory,
    private val listeners: List<TransferListener> = emptyList()
) : RangeOpener {
    private val isHttp = isHttp(address.original)
    private val http = ImageRequests(address, ::request, ::logRequest)

    override val imageSize: Long get() = address.imageSize

    override fun open(offset: Long, length: Long): InputStream =
        if (isHttp) http.open(offset, length) else source(address.original, offset, length).let { (source, _) -> SourceStream(source) }

    private fun source(url: String, offset: Long, length: Long): Pair<DataSource, AnswerListener> {
        val source = sources.createDataSource()
        listeners.forEach(source::addTransferListener)
        val answer = AnswerListener().also(source::addTransferListener)
        val spec = DataSpec.Builder().setUri(url).setPosition(offset).setLength(if (length < 0) C.LENGTH_UNSET.toLong() else length)
        // The source leaves this one out, and a server may then answer without ranges.
        if (isHttp && offset == 0L && length < 0) spec.setHttpRequestHeaders(mapOf("Range" to "bytes=0-"))
        try {
            answer.length = source.open(spec.build())
        } catch (e: Throwable) {
            runCatching { source.close() }
            throw e
        }
        return source to answer
    }

    private fun request(url: String, offset: Long, length: Long): RangeAnswer {
        val (source, answer) = try {
            source(url, offset, length)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            throw HttpStatusException(e.responseCode, e.headerFields.header("Retry-After"), e)
        }
        return RangeAnswer(
            finalUrl = source.uri?.toString(),
            status = answer.status,
            contentRange = answer.header("Content-Range"),
            contentType = answer.header("Content-Type"),
            // For a whole file the source tells the length that was asked for.
            length = if (answer.status == 200) answer.header("Content-Length")?.toLongOrNull() ?: -1L else answer.length,
            body = SourceStream(source)
        )
    }

    private fun logRequest(line: String) {
        // A film with two far apart views asks often; the first requests tell what the server does.
        if (address.requests <= MAX_LOGGED_REQUESTS || "status=20" !in line) XrLog.i("iso", line)
    }

    private class SourceStream(private val source: DataSource) : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(buffer: ByteArray, off: Int, len: Int): Int =
            source.read(buffer, off, len).let { if (it == C.RESULT_END_OF_INPUT) -1 else it }
        override fun close() = source.close()
    }

    private companion object {
        const val MAX_LOGGED_REQUESTS = 40
    }
}

internal fun isHttp(url: String) = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

internal fun Map<String, List<String>>.header(name: String): String? =
    entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

/**
 * The answer of the source that did the transfer. Asking the outer source is not enough: upstream's
 * `LoggingDataSource` delegates [DataSource] with `by`, which leaves out Java default methods such as its headers.
 */
@UnstableApi
internal class AnswerListener : TransferListener {
    private var headers: Map<String, List<String>> = emptyMap()
    var status = -1
        private set
    var length = -1L

    fun header(name: String): String? = headers.header(name)

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        headers = source.responseHeaders
        status = (source as? HttpDataSource)?.responseCode ?: -1
    }
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
}

/** Fails a stream with [message] for the user. Neither the loader nor the player retries it: see [IsoFileDataSource]. */
@UnstableApi
internal fun finalFailure(message: String): IOException = DataSourceException(
    message,
    DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE),
    PlaybackException.ERROR_CODE_NOT_SUPPORTED
)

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
        val opener = ImageRangeOpener(disc.address, upstream, listeners)
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else dataSpec.length
        val opened = UdfFileStream(file, disc.cache, opener, dataSpec.position, length, skipped = disc.stereo(path)?.skipped)
        stream = opened
        openedUri = uri
        return opened.remaining
    }

    /** Neither the loader nor the player retries this: the code is not one of theirs, the cause stops the loader. */
    private fun refusal(uri: Uri): IOException =
        finalFailure(refusalMessage(IsoRefusal.entries.firstOrNull { it.name == uri.lastPathSegment } ?: IsoRefusal.UNREADABLE))

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        other?.let { return it.read(buffer, offset, length) }
        val opened = stream ?: throw IOException("Not open")
        val read = try {
            opened.read(buffer, offset, length)
        } catch (e: ImageReplacedException) {
            // The provider may have been asked too often, so the loader may try again.
            throw DataSourceException(refusalMessage(IsoRefusal.REPLACED), e, PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE)
        }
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
