package com.nuvio.tv.xr.disc

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest

/** One answer of the server that holds an image. [length] is what is left to read, -1 when the server doesn't say. */
internal class RangeAnswer(
    val finalUrl: String?,
    val status: Int,
    val contentRange: String?,
    val contentType: String?,
    val length: Long,
    val body: InputStream
)

internal class HttpStatusException(val status: Int, val retryAfter: String?, cause: Throwable? = null) : IOException("HTTP $status", cause)

/** The server sent another file than the image that was opened. */
internal class ImageReplacedException(message: String) : IOException(message)

internal fun interface RangeTransport {
    /** One request that follows redirects. [length] -1 asks for everything from [offset]. */
    @Throws(IOException::class)
    fun open(url: String, offset: Long, length: Long): RangeAnswer
}

/**
 * Where the image is, shared by all readers of a disc (HF18). An addon's address looks the debrid link up again on every
 * request and may refuse or answer with a notice video when asked too often. So the address it redirected to is kept
 * and asked directly until that one stops working.
 */
internal class ImageAddress(val original: String) {
    @Volatile var resolved: String? = null
        private set
    @Volatile private var resolvedWorked = false
    /** Some links work only once: then every request has to start at [original]. */
    @Volatile private var reusable = true

    @Volatile var imageSize = -1L
    /** False once the server answered with something else than the range it was asked for. */
    @Volatile var supportsRanges = true
    /** The server refused ranges with an end; ask as a player does, from a position on. */
    @Volatile var openEnded = false
    @Volatile var requests = 0
    @Volatile var lastAnswer: Summary? = null

    /** An answer without its addresses, for the log and to judge a file that is no image. */
    class Summary(val status: Int, val redirected: Boolean, val contentType: String?, val size: Long)

    @Synchronized
    fun worked(asked: String, finalUrl: String?) {
        if (asked != original) resolvedWorked = true
        if (reusable && finalUrl != null && finalUrl != original) resolved = finalUrl
    }

    @Synchronized
    fun forget(asked: String) {
        if (!resolvedWorked) reusable = false
        if (resolved == asked) resolved = null
        resolvedWorked = false
    }
}

/** Opens ranges of the image at [address] through [transport]. No Android types, so it is unit-tested on the JVM. */
internal class ImageRequests(
    private val address: ImageAddress,
    private val transport: RangeTransport,
    private val log: (String) -> Unit = {},
    private val pause: (Long) -> Unit = ::sleep
) {
    fun open(offset: Long, length: Long): InputStream {
        // Without ranges, a request further in would download everything before it first.
        if (!address.supportsRanges && offset > 0) throw IOException("The server ignores range requests")
        var waits = 0
        while (true) {
            val url = address.resolved ?: address.original
            val direct = url != address.original
            val openEnded = address.openEnded
            address.requests++
            val answer = try {
                transport.open(url, offset, if (openEnded) -1L else length)
            } catch (e: HttpStatusException) {
                log("${describe(url, offset, length, direct)} status=${e.status}")
                // Past the end of what answered, but not of the image: something short took its place.
                val replaced = e.status == 416 && offset < address.imageSize
                when {
                    direct && (e.status in EXPIRED || replaced) -> address.forget(url)
                    replaced -> throw ImageReplacedException("The server sent another, shorter file")
                    e.status in BUSY && waits < MAX_WAITS -> pause(waitMs(e.retryAfter, waits++))
                    !openEnded && (e.status == 400 || e.status == 501 || e.status == 416 && offset == 0L) -> address.openEnded = true
                    else -> throw e
                }
                continue
            } catch (e: IOException) {
                log("${describe(url, offset, length, direct)} failed=${e.javaClass.simpleName}")
                if (direct && !interrupted(e)) address.forget(url) // The next attempt looks the link up again.
                throw e
            }
            val range = ContentRange.parse(answer.contentRange)
            val size = range?.total?.takeIf { it > 0 } ?: if (offset == 0L && range == null) answer.length else -1L
            val redirected = answer.finalUrl != null && answer.finalUrl != url
            address.lastAnswer = ImageAddress.Summary(answer.status, direct || redirected, answer.contentType, size)
            log(
                "${describe(url, offset, length, direct)} status=${answer.status} type=${answer.contentType} size=$size " +
                    "left=${answer.length} redirect=${if (redirected) hostTag(answer.finalUrl) else "none"}"
            )
            val known = address.imageSize
            val problem = when {
                known > 0 && size > 0 && size != known -> ImageReplacedException("The server sent another file ($size bytes instead of $known)")
                offset > 0 && range?.start != offset || range != null && range.start != offset -> IOException("The server ignores range requests")
                else -> null
            }
            if (problem != null) {
                runCatching { answer.body.close() }
                if (direct) {
                    address.forget(url)
                    continue
                }
                if (problem !is ImageReplacedException && known <= 0) address.supportsRanges = false
                throw problem
            }
            if (range == null) {
                if (known <= 0) address.supportsRanges = false
            } else if (range.total > 0) {
                address.imageSize = range.total
            }
            address.worked(url, answer.finalUrl)
            return if (openEnded) Limited(answer.body, length) else answer.body
        }
    }

    private fun describe(url: String, offset: Long, length: Long, direct: Boolean) =
        "request #${address.requests} host=${hostTag(url)}${if (direct) " (kept)" else ""} range=$offset+${if (address.openEnded) "" else length.toString()}"

    /** An answer that goes on after the range that was asked for. */
    private class Limited(private val body: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            return body.read(buffer, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
        override fun close() = body.close()
    }

    companion object {
        private val EXPIRED = setOf(401, 403, 404, 410)
        private val BUSY = setOf(429, 503)
        private const val MAX_WAITS = 2
        private const val MAX_WAIT_MS = 15_000L

        fun waitMs(retryAfter: String?, waits: Int): Long =
            retryAfter?.trim()?.toLongOrNull()?.let { (it * 1000).coerceIn(1_000L, MAX_WAIT_MS) } ?: if (waits == 0) 2_000L else 5_000L

        /** The reader gave up (a seek), which says nothing about the link. Media3 wraps it; a timeout is a subclass, but a real failure. */
        private fun interrupted(e: Throwable) =
            generateSequence(e) { it.cause }.take(8).any { it is InterruptedIOException && it !is SocketTimeoutException }

        private fun sleep(ms: Long) = try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }
}

/** Tells hosts apart in a log without naming them. */
internal fun hostTag(url: String?): String {
    val host = url?.substringAfter("://", "")?.substringBefore('/')?.substringBefore('?')?.substringAfterLast('@')?.lowercase()
    if (host.isNullOrEmpty()) return "none"
    return MessageDigest.getInstance("SHA-256").digest(host.toByteArray()).take(3).joinToString("") { "%02x".format(it) }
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
