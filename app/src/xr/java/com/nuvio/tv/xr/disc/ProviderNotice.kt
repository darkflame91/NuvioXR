package com.nuvio.tv.xr.disc

/**
 * Recognizes the short notice videos that stream providers send in place of a film they cannot deliver (HF18), such as
 * `/videos/failed_opening_v3.mp4`. No Android types, so it is unit-tested on the JVM.
 *
 * A notice is only assumed for an answer that came by a redirect or was promised to be something else, and that is
 * too small to be a film: a stream that is merely short, or has an odd name, plays.
 */
internal enum class ProviderNotice {
    /** The provider cannot open the file. */
    FAILED,

    /** The provider is still fetching the file. */
    PREPARING,

    /** The account may not, or not now. */
    REFUSED;

    companion object {
        private const val MAX_NOTICE_BYTES = 10L shl 20
        private const val MAX_REPLACEMENT_BYTES = 20L shl 20
        private const val MIN_PROMISED_BYTES = 200L shl 20

        private val FAILED_WORDS = setOf("failed", "failure", "error", "unavailable", "infringement")
        private val PREPARING_WORDS = setOf("downloading", "uncached", "queued", "caching")
        private val REFUSED_WORDS = setOf("blocked", "exceeded", "denied", "unauthorized", "forbidden")

        /** For an ordinary stream: asked for [requested], got [size] bytes from [answered]. [promised]: the size the addon told. */
        fun of(requested: String, answered: String?, size: Long, contentType: String?, promised: Long?): ProviderNotice? {
            if (answered == null || size <= 0) return null
            val name = fileName(answered)
            if (fileName(requested) == name) return null
            named(name)?.let { if (size <= MAX_NOTICE_BYTES) return it }
            val video = contentType?.trim()?.lowercase()?.let { it.startsWith("video/") && "mpegurl" !in it } == true
            return FAILED.takeIf { video && promised != null && promised >= MIN_PROMISED_BYTES && size <= MAX_REPLACEMENT_BYTES }
        }

        /** For a stream named as a disc image, whose answer starts with [head] and is no image. */
        fun insteadOfImage(answered: String?, head: ByteArray, size: Long): ProviderNotice? {
            val isVideo = head.size >= 12 && (String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" ||
                head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte())
            if (!isVideo || size !in 1..MAX_REPLACEMENT_BYTES) return null
            return answered?.let { named(fileName(it)) } ?: FAILED
        }

        private fun fileName(url: String) = url.substringBefore('#').substringBefore('?').substringAfterLast('/').lowercase()

        private fun named(fileName: String): ProviderNotice? {
            if (fileName.substringAfterLast('.', "") !in setOf("mp4", "mkv", "webm")) return null
            val words = fileName.substringBeforeLast('.').split('_', '-').toSet()
            // At most a few words: a release name has more, and dots between them.
            if (words.size !in 1..6) return null
            return when {
                words.any { it in PREPARING_WORDS } -> PREPARING
                words.any { it in REFUSED_WORDS } || "failed" in words && "access" in words -> REFUSED
                words.any { it in FAILED_WORDS } -> FAILED
                else -> null
            }
        }
    }
}
