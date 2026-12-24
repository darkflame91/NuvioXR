package com.nuvio.tv.xr.disc

import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.UdfEntry
import com.nuvio.xr.bitstream.disc.UdfImage

/*
 * Which kind of menu a disc has (BL41a, notes:research-disc-menus DM9), for the log only. index.bdmv layout from
 * libbluray's index_parse.c (LGPL-2.1-or-later), read as a reference.
 */

/** What index.bdmv says: what First Play, the Top Menu and each title run on. */
internal class DiscIndex(val firstPlay: Kind, val topMenu: Kind, val hdmvTitles: Int, val bdjTitles: Int, val has3d: Boolean) {
    enum class Kind { NONE, HDMV, BDJ }

    companion object {
        private const val OBJECT_BYTES = 12

        /** Null when [data] is not a whole index.bdmv. */
        fun parse(data: ByteArray): DiscIndex? {
            fun u8(at: Int) = data[at].toInt() and 0xFF
            fun u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
            fun kind(at: Int) = when (u8(at) ushr 6) {
                1 -> Kind.HDMV
                2 -> Kind.BDJ
                else -> Kind.NONE
            }
            if (data.size < 45 || String(data, 0, 4, Charsets.US_ASCII) != "INDX") return null
            val indexes = (u16(8).toLong() shl 16) or u16(10).toLong()
            // Length, First Play, Top Menu, title count.
            if (indexes < 40 || indexes + 4 + 2 * OBJECT_BYTES + 2 > data.size) return null
            val firstPlay = indexes.toInt() + 4
            val topMenu = firstPlay + OBJECT_BYTES
            val count = u16(topMenu + OBJECT_BYTES)
            val titles = topMenu + OBJECT_BYTES + 2
            if (titles + count.toLong() * OBJECT_BYTES > data.size) return null
            val kinds = List(count) { kind(titles + it * OBJECT_BYTES) }
            return DiscIndex(kind(firstPlay), kind(topMenu), kinds.count { it == Kind.HDMV }, kinds.count { it == Kind.BDJ }, u8(44) and 0x20 != 0)
        }
    }
}

/** Whether a clip's information lists an Interactive Graphics stream (type 0x91), which HDMV menus are drawn with. */
internal fun hasInteractiveGraphics(clpi: ByteArray): Boolean {
    fun u8(at: Int) = clpi[at].toInt() and 0xFF
    if (clpi.size < 40 || String(clpi, 0, 4, Charsets.US_ASCII) != "HDMV") return false
    var at = (((u8(12).toLong() shl 24) or (u8(13).toLong() shl 16) or (u8(14).toLong() shl 8) or u8(15).toLong()) + 5)
        .takeIf { it in 40 until clpi.size }?.toInt() ?: return false
    var sequences = u8(at++)
    while (sequences-- > 0 && at + 8 <= clpi.size) {
        var streams = u8(at + 6)
        at += 8
        while (streams-- > 0 && at + 3 <= clpi.size) {
            val length = u8(at + 2)
            if (length >= 1 && at + 3 < clpi.size && u8(at + 3) == 0x91) return true
            at += 3 + length
        }
    }
    return false
}

/** The log line of a disc's menu type. */
internal object DiscMenu {
    private const val MAX_INDEX_BYTES = 1 shl 20
    private const val MAX_CLIP_INFO_BYTES = 1 shl 20
    private const val MAX_CLIPS = 2_000

    /**
     * `menu=none|hdmv|bdj firstPlay=… top=… titles=…h/…j ig=… bdjo=… jar=… 3d=…`, with at most one request: for
     * index.bdmv. Everything else counts only as far as [cache] holds it from the opening; "?" is what it doesn't hold.
     * BD-J when First Play or the Top Menu is; HDMV only with an Interactive Graphics stream, as authoring tools name
     * HDMV on discs without a menu too. Null when index.bdmv cannot be understood. Blocking.
     */
    fun describe(image: UdfImage, cache: BlockCache): String? = cache.limited(requests = 1) {
        val entry = image.list("BDMV")?.firstOrNull { !it.isDirectory && it.name.equals("index.bdmv", ignoreCase = true) }
        val index = if (entry == null) null else DiscIndex.parse(image.readBytes(image.file(entry), MAX_INDEX_BYTES)) ?: return@limited null
        cache.limited(requests = 0) {
            val ig = interactiveGraphics(image)
            val firstPlay = index?.firstPlay ?: DiscIndex.Kind.NONE
            val topMenu = index?.topMenu ?: DiscIndex.Kind.NONE
            val menu = when {
                DiscIndex.Kind.BDJ in listOf(firstPlay, topMenu) -> "bdj"
                DiscIndex.Kind.HDMV in listOf(firstPlay, topMenu) && ig == true -> "hdmv"
                else -> "none"
            }
            "menu=$menu firstPlay=${firstPlay.name.lowercase()} top=${topMenu.name.lowercase()} " +
                "titles=${index?.hdmvTitles ?: 0}h/${index?.bdjTitles ?: 0}j ig=${ig?.let { if (it) "yes" else "no" } ?: "?"} " +
                "bdjo=${files(image, "BDMV/BDJO") ?: "?"} jar=${files(image, "BDMV/JAR") ?: "?"} 3d=${if (index?.has3d == true) "yes" else "no"}"
        }
    }

    /** Null when none of the clip information at hand lists one, and not all of it is at hand. */
    private fun interactiveGraphics(image: UdfImage): Boolean? {
        val entries = runCatching { image.list("BDMV/CLIPINF") }.getOrElse { return null }.orEmpty()
            .filter { !it.isDirectory && it.name.endsWith(".clpi", ignoreCase = true) }
        var all = entries.size <= MAX_CLIPS
        for (entry: UdfEntry in entries.take(MAX_CLIPS)) {
            val data = runCatching { image.readBytes(image.file(entry), MAX_CLIP_INFO_BYTES) }.getOrNull()
            if (data == null) all = false else if (hasInteractiveGraphics(data)) return true
        }
        return if (all) false else null
    }

    private fun files(image: UdfImage, path: String): Int? = runCatching { image.list(path).orEmpty().count { !it.isDirectory } }.getOrNull()
}
