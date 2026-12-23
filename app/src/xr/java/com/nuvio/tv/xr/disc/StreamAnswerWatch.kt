package com.nuvio.tv.xr.disc

import androidx.media3.common.ByteBufferDataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.nuvio.xr.runtime.XrLog
import java.nio.ByteBuffer

/**
 * Looks at how the server answers an ordinary stream (HF18, hook H46): the log gets one line per answer without its
 * addresses, and a provider's notice video fails with a message instead of being played as the film.
 */
@UnstableApi
internal class StreamAnswerWatch private constructor(
    private val upstream: DataSource,
    private val url: String,
    private val promisedSize: Long?,
    private val message: (ProviderNotice) -> String
) : DataSource by upstream, ByteBufferDataReader {
    private val answer = AnswerListener().also(upstream::addTransferListener)

    override fun supportsByteBufferRead(): Boolean = upstream is ByteBufferDataReader && upstream.supportsByteBufferRead()
    override fun read(buffer: ByteBuffer, length: Int): Int = (upstream as ByteBufferDataReader).read(buffer, length)
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        val length = upstream.open(dataSpec)
        if (dataSpec.uri.toString() != url) return length // A subtitle file on the same chain.
        val answered = upstream.uri?.toString()
        val size = ContentRange.parse(answer.header("Content-Range"))?.total?.takeIf { it > 0 }
            ?: if (length >= 0 && dataSpec.length < 0) dataSpec.position + length else -1L
        val type = answer.header("Content-Type")
        val notice = ProviderNotice.of(url, answered, size, type, promisedSize)
        XrLog.i(
            "stream", "answer", "host" to hostTag(url), "from" to if (answered == url) "same" else hostTag(answered),
            "status" to answer.status, "position" to dataSpec.position, "type" to type, "size" to size,
            "promised" to promisedSize, "notice" to notice
        )
        if (notice != null) throw finalFailure(message(notice))
        return length
    }

    class Factory(
        private val upstream: DataSource.Factory,
        private val url: String,
        private val promisedSize: Long?,
        private val message: (ProviderNotice) -> String
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = StreamAnswerWatch(upstream.createDataSource(), url, promisedSize, message)
    }
}
