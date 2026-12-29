package com.nuvio.tv.xr.disc

import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.ParsedMpls
import com.nuvio.xr.bitstream.disc.BdavScrambling
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.DependentViewDemuxer
import com.nuvio.xr.bitstream.disc.StereoPlaylist
import com.nuvio.xr.bitstream.disc.SubtitleOffsetTable
import com.nuvio.xr.bitstream.disc.UdfEntry
import com.nuvio.xr.bitstream.disc.UdfException
import com.nuvio.xr.bitstream.disc.UdfFile
import com.nuvio.xr.bitstream.disc.UdfFileStream
import com.nuvio.xr.bitstream.disc.UdfImage
import com.nuvio.xr.bitstream.disc.RangeOpener
import com.nuvio.xr.bitstream.h264.OffsetTimeline

/** ".iso" at the end of a name in the text: a path, a query value or a header can hold it. */
internal fun isDiscImageName(text: String): Boolean = IMAGE_NAME.containsMatchIn(text)

private val IMAGE_NAME = Regex("\\.iso(?![\\p{L}\\p{N}._-])", RegexOption.IGNORE_CASE)

/** The audio and subtitle languages of a clip's information, by the PID ranges of a Blu-ray. */
internal fun trackLanguages(byPid: Map<Int, String>): Pair<List<String>, List<String>> {
    fun among(vararg pids: IntRange) = byPid.filterKeys { pid -> pids.any { pid in it } }.toSortedMap().values.distinct()
    return among(0x1100..0x111F) to among(0x1200..0x12FF, 0x1800..0x181F)
}

/** Why a disc image is not played. */
internal enum class IsoRefusal { NO_RANGES, NOT_BLURAY, ENCRYPTED, UNREADABLE, REPLACED, PREPARING, REFUSED }

internal class IsoRefusedException(val refusal: IsoRefusal, message: String) : java.io.IOException(message)

/**
 * A title of the disc: its playlist, and the clips of it that the disc has, with the time each is shown. For the film,
 * [titles] is what the title list offers, the film's own entry among them; empty when the disc has nothing else.
 * [chapterStartsMs]: the playlist's chapter marks as times of the title.
 */
internal class IsoTitle(
    val playlist: String, val clips: List<Clip>, val baseIsRight: Boolean = false, val titles: List<IsoTitle> = emptyList(),
    val chapterStartsMs: List<Long> = emptyList()
) {
    /**
     * [dependent]: the clip with the second view of a 3D title, null for 2D. [subtitleOffsets]: [SubtitleOffsetTable].
     */
    class Clip(val fileName: String, val durationMs: Long, val dependent: String? = null, val subtitleOffsets: Map<Int, OffsetTimeline.PgOffset>? = null)
}

/**
 * Finds the main title of a Blu-ray image. Upstream's playlist code picks it, as for a Blu-ray folder. No Android
 * types.
 */
internal object IsoTitleFinder {
    private const val MAX_PLAYLISTS = 2_000
    private const val MAX_PLAYLIST_BYTES = 1 shl 20
    private const val MAX_CLIP_INFO_BYTES = 1L shl 20

    /** Clips, chapter marks and subtitle depths of all playlists together: a disc full of long playlists has a tenth. */
    private const val MAX_PLAYLIST_ENTRIES = 1_000_000

    /** Enough of a clip for the encryption check and for the player to find its tracks. */
    private const val CLIP_HEAD_BYTES = 1L shl 20

    /** The program map comes every tenth of a second. */
    private const val STREAM_TYPE_BYTES = 256 * 1024

    /** Playlists and clip information up to this size are fetched together: they lie next to each other on most discs. */
    private const val SMALL_FILES_BYTES = 4L shl 20

    fun find(image: UdfImage, cache: BlockCache, opener: RangeOpener): IsoTitle {
        val playlistFiles = image.list("BDMV/PLAYLIST").orEmpty().filesWith(".mpls").take(MAX_PLAYLISTS)
        val streams = image.list("BDMV/STREAM").orEmpty().filesWith(".m2ts").associateBy { it.clipId() }
        if (playlistFiles.isEmpty() || streams.isEmpty()) throw IsoRefusedException(IsoRefusal.NOT_BLURAY, "No BDMV playlists or streams")

        val clipInfo = image.list("BDMV/CLIPINF").orEmpty().filesWith(".clpi").associateBy { it.clipId() }
        val stereo = HashMap<String, StereoPlaylist>()
        val marks = HashMap<String, List<PlaylistChapters.Mark>>()
        val subtitleOffsets = HashMap<String, Map<Int, Map<Int, OffsetTimeline.PgOffset>>>()
        val playlists = readPlaylists(image, cache, playlistFiles, clipInfo.values) { name, data ->
            val views = StereoPlaylist.parse(data).also { stereo[name] = it }
            val chapters = PlaylistChapters.parse(data).also { marks[name] = it }
            val offsets = if (views.dependentClips.isEmpty()) emptyMap() else SubtitleOffsetTable.parse(data).also { subtitleOffsets[name] = it }
            views.dependentClips.size + chapters.size + offsets.values.sumOf { it.size }
        }
        // Discs with decoy playlists name clips that are not there; a complete playlist wins over any of those.
        val complete = playlists.filter { list -> list.clipIds.all { it in streams } }
        val main = selectMain(complete) { list -> list.dependentShare { stereo[list.name]?.dependentClips?.get(it)?.takeIf(streams::containsKey) } }
            ?: BlurayPlaylistResolver.selectMainPlaylist(playlists.filter { list -> list.clipIds.any { it in streams } })
            ?: throw IsoRefusedException(IsoRefusal.NOT_BLURAY, "None of ${playlistFiles.size} playlists is a title")

        val present = main.clipIds.withIndex().mapNotNull { (index, id) -> streams[id]?.let { index to it } }
        checkReadable(image, cache, opener, present.map { it.second }.distinct())
        val used = playlists.flatMapTo(HashSet()) { it.clipIds }
        fun named(list: ParsedMpls) = stereo[list.name]?.dependentClips.orEmpty().filterValues { it in streams }
        fun clipsOf(list: ParsedMpls, guess: Boolean): List<IsoTitle.Clip> {
            val named = named(list)
            return list.clipIds.withIndex().mapNotNull { (index, id) ->
                val entry = streams[id] ?: return@mapNotNull null
                val dependent = if (named.isNotEmpty()) named[index] else if (guess) guessDependent(image, cache, entry, streams, used) else null
                IsoTitle.Clip(entry.name, list.itemDurationMs(index), dependent?.let { streams.getValue(it).name }, subtitleOffsets[list.name]?.get(index))
            }
        }
        fun chaptersOf(list: ParsedMpls) =
            PlaylistChapters.startsMs(marks[list.name].orEmpty(), List(list.clipIds.size, list::itemDurationMs)) { list.clipIds[it] in streams }
        val clips = clipsOf(main, guess = true)
        val baseIsRight = stereo[main.name]?.baseIsRight == true
        // Guessing can cost a read: for the other titles only on a disc whose playlists leave the film's second view out.
        val guess = named(main).isEmpty() && clips.any { it.dependent != null }
        val offered = menuTitles(main, complete)
        val titles = if (offered.size < 2) emptyList() else offered.map { list ->
            if (list === main) IsoTitle(main.name, clips, baseIsRight, chapterStartsMs = chaptersOf(main))
            else IsoTitle(list.name, clipsOf(list, guess), stereo[list.name]?.baseIsRight == true, chapterStartsMs = chaptersOf(list))
        }
        // The player asks for each clip's information as it reaches the clip: with it here, that takes no request.
        val clipIds = main.clipIds + clips.mapNotNull { it.dependent?.substringBeforeLast('.') }
        prefetch(cache, clipIds.distinct().mapNotNull { clipInfo[it] }.mapNotNull { image.fileOrNull(it) }, MAX_CLIP_INFO_BYTES)
        return IsoTitle(main.name, clips, baseIsRight, titles, chaptersOf(main))
    }

    /**
     * Upstream's rule for a Blu-ray folder's titles ([BlurayPlaylistResolver.selectTitles]: no loops, a minute or longer,
     * one per run of clips, longest first), with [main] always among them and in place of its duplicates.
     */
    fun menuTitles(main: ParsedMpls, complete: List<ParsedMpls>): List<ParsedMpls> {
        fun ParsedMpls.content() = clipIds to durationMs / 1000
        val others = BlurayPlaylistResolver.selectTitles(complete.filter { it.content() != main.content() })
        return (others + main).sortedWith(compareByDescending<ParsedMpls> { it.duration90kHz }.thenBy { it.name })
    }

    /**
     * The longest playlist, unless one that is about as long is in 3D for at least half of its time: discs can carry
     * the film twice. A short 3D extra doesn't win over a film in 2D.
     */
    private fun selectMain(playlists: List<ParsedMpls>, stereoShare: (ParsedMpls) -> Double): ParsedMpls? {
        val longest = BlurayPlaylistResolver.selectMainPlaylist(playlists) ?: return null
        val stereo = BlurayPlaylistResolver.selectMainPlaylist(playlists.filter { stereoShare(it) >= 0.5 }) ?: return longest
        return if (stereo.durationMs >= longest.durationMs * 0.8) stereo else longest
    }

    private fun ParsedMpls.dependentShare(dependent: (Int) -> String?): Double {
        val total = clipIds.indices.sumOf { itemDurationMs(it) }
        return if (total <= 0) 0.0 else clipIds.indices.filter { dependent(it) != null }.sumOf { itemDurationMs(it) }.toDouble() / total
    }

    /**
     * The second view when the playlist doesn't name it, as authoring tools and copied folders can leave it: the clip
     * numbered next, if no playlist plays it, it is smaller than the base view, and it holds nothing but a second view.
     * Only a disc with such a clip costs the read that finds out.
     */
    private fun guessDependent(image: UdfImage, cache: BlockCache, base: UdfEntry, streams: Map<String, UdfEntry>, used: Set<String>): String? {
        val id = base.clipId().toIntOrNull()?.let { (it + 1).toString().padStart(5, '0') } ?: return null
        val entry = streams[id]?.takeIf { id !in used } ?: return null
        val file = image.fileOrNull(entry) ?: return null
        val baseLength = image.fileOrNull(base)?.length ?: return null
        if (file.length < baseLength / 20 || file.length > baseLength) return null
        val head = try {
            image.readBytes(file, STREAM_TYPE_BYTES)
        } catch (_: java.io.EOFException) {
            return null
        }
        val types = DependentViewDemuxer().apply { push(head, 0, head.size) }.streamTypes
        return id.takeIf { DependentViewDemuxer.STREAM_TYPE_MVC in types && DependentViewDemuxer.STREAM_TYPE_AVC !in types }
    }

    private fun readPlaylists(
        image: UdfImage, cache: BlockCache, entries: List<UdfEntry>, clipInfo: Collection<UdfEntry>, onData: (String, ByteArray) -> Int
    ): List<ParsedMpls> {
        val files = entries.mapNotNull { entry -> image.fileOrNull(entry)?.takeIf { it.length in 1..MAX_PLAYLIST_BYTES } }
            .sortedBy { it.extents.firstOrNull()?.imageOffset ?: 0L }
        val related = clipInfo.take(MAX_PLAYLISTS).mapNotNull { entry -> image.fileOrNull(entry)?.takeIf { it.length <= MAX_CLIP_INFO_BYTES } }
        if ((files + related).sumOf { it.length } <= SMALL_FILES_BYTES) prefetch(cache, files + related, MAX_CLIP_INFO_BYTES)

        val parsed = ArrayList<ParsedMpls>()
        var next = 0
        var entriesRead = 0
        while (next < files.size) {
            // In portions that fit in the cache together: a disc can carry a thousand playlists.
            var bytes = 0L
            val portion = files.drop(next).takeWhile { file -> (bytes == 0L || bytes + file.length <= cache.prefetchLimit).also { bytes += file.length } }
            prefetch(cache, portion, MAX_PLAYLIST_BYTES.toLong())
            for (file in portion) {
                val data = image.readBytes(file, MAX_PLAYLIST_BYTES)
                // Upstream's parser trusts its offsets in a few places; a broken playlist is skipped, not fatal.
                val list = runCatching { BlurayPlaylistResolver.parseMpls(file.name, data) }.getOrNull() ?: continue
                parsed += list
                entriesRead += list.clipIds.size + onData(list.name, data)
                if (entriesRead > MAX_PLAYLIST_ENTRIES) return parsed
            }
            next += portion.size
        }
        return parsed
    }

    /** Refuses a title that is still encrypted: checks its first clip, which plays first, and its longest one. */
    private fun checkReadable(image: UdfImage, cache: BlockCache, opener: RangeOpener, clips: List<UdfEntry>) {
        // One at a time: the block list of a clip can be large.
        val first = clips.firstOrNull()?.let(image::file) ?: return
        val longest = clips.fold(first) { best, clip -> image.file(clip).let { if (it.length > best.length) it else best } }
        for (file in listOf(first, longest).distinct()) {
            // Reads through the cache first, so the start of the first clip is already there when the player opens it.
            file.extents.firstOrNull()?.takeIf { it.imageOffset >= 0 }?.let { cache.prefetch(listOf(it.imageOffset to minOf(it.length, CLIP_HEAD_BYTES))) }
            val head = ByteArray(minOf(file.length, BdavScrambling.CHECK_BYTES.toLong()).toInt())
            UdfFileStream(file, cache, opener, 0L, head.size.toLong()).use { stream ->
                var done = 0
                while (done < head.size) done += stream.read(head, done, head.size - done).also { if (it < 0) return@use }
            }
            when (BdavScrambling.check(head)) {
                BdavScrambling.State.CLEAR -> Unit
                BdavScrambling.State.ENCRYPTED -> throw IsoRefusedException(IsoRefusal.ENCRYPTED, "${file.name} is encrypted")
                BdavScrambling.State.NOT_BDAV -> throw IsoRefusedException(IsoRefusal.UNREADABLE, "${file.name} is not a Blu-ray clip")
            }
        }
    }

    private fun prefetch(cache: BlockCache, files: List<UdfFile>, maxPerFile: Long) = cache.prefetch(
        files.filter { it.length <= maxPerFile }.flatMap { file -> file.extents.filter { it.imageOffset >= 0 }.map { it.imageOffset to it.length } }
    )

    /** One damaged small file does not take the disc down; a clip of the title that is damaged does. */
    private fun UdfImage.fileOrNull(entry: UdfEntry): UdfFile? = try {
        file(entry)
    } catch (_: UdfException) {
        null
    }

    private fun List<UdfEntry>.filesWith(extension: String) = filter { !it.isDirectory && it.name.endsWith(extension, ignoreCase = true) }
    private fun UdfEntry.clipId() = name.substringBeforeLast('.')
}
