package com.nuvio.tv.xr.view

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import java.security.MessageDigest
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * P3.3a: the key a per-title override is remembered under (ARCHITECTURE.md §9; decision D75). Pure; JVM-tested.
 *
 * Key = meta id + video id (episode) + the release: the stereo layout belongs to the file, not to the title (the same
 * film can have a 2D and an HSBS stream), so the release name is part of it: `currentFilename`, else (P3.3b) the
 * filename taken from the URL path here, the same way upstream's `streamFilenameFromUrl` does it (the player derives
 * it on some stream paths but not on others, so the key must not depend on which path set the stream). Only when the
 * URL path has no filename either: the stream URL without query and fragment (debrid tokens rotate there). The result
 * is a SHA-256 prefix, so the store holds no names or URLs.
 */
object XrTitleKey {

    /** Null when nothing identifies the stream. */
    fun of(contentId: String?, videoId: String?, filename: String?, streamUrl: String?): String? {
        val release = filename?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: streamUrl?.let(::filenameFromUrl)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: streamUrl?.let(::urlWithoutQuery)?.lowercase()?.takeIf { it.isNotEmpty() }
        val content = contentId?.trim()?.takeIf { it.isNotEmpty() }
        if (release == null && content == null) return null
        val episode = videoId?.trim()?.takeIf { it.isNotEmpty() && it != content }
        return hash(listOf(content.orEmpty(), episode.orEmpty(), release.orEmpty()).joinToString("\u0000"))
    }

    internal fun urlWithoutQuery(url: String): String = url.trim().substringBefore('#').substringBefore('?')

    /**
     * Mirror of upstream's `streamFilenameFromUrl` (`PlayerRuntimeControllerStreams.kt`; check at upstream merges): the
     * last path segment before the query, if it has a dot.
     */
    internal fun filenameFromUrl(url: String): String? =
        url.trim().substringBefore('?').substringAfterLast('/', "").takeIf { it.isNotBlank() && it.contains('.') }

    private fun hash(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(KEY_BYTES).joinToString("") { "%02x".format(it) }
    }

    private const val KEY_BYTES = 12
}

/** P3.3a recenter: the screen's yaw that puts it in front of where the head looks (ARCHITECTURE-render.md §3.9 yaw). */
object XrRecenter {

    /** Yaw in degrees (+ = left, CCW from above), or null when the head looks (almost) straight up or down. */
    fun yawDegFor(head: Pose): Float? {
        val f = head.transformDirection(Vec3(0f, 0f, -1f))
        val horizontal = sqrt(f.x * f.x + f.z * f.z)
        if (!horizontal.isFinite() || horizontal < MIN_HORIZONTAL) return null
        return Math.toDegrees(atan2(-f.x, -f.z).toDouble()).toFloat()
    }

    private const val MIN_HORIZONTAL = 0.05f
}
