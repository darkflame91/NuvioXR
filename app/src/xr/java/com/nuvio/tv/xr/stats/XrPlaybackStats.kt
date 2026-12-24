package com.nuvio.tv.xr.stats

/**
 * Live playback numbers of the player shown in the theater, for the stats overlay and the periodic log line.
 *
 * Writers are the playback, loader and render threads; readers may poll from any thread. Every value is a plain
 * volatile field: a write or a read allocates nothing and takes no lock, and the fields are not a consistent snapshot.
 * [NONE] means "not measured (yet)".
 */
object XrPlaybackStats {
    const val NONE = -1

    /** True while a player feeds the theater; the other fields are stale or [NONE] otherwise. */
    @Volatile @JvmField var active: Boolean = false

    /** Media buffered ahead of the playback position. */
    @Volatile @JvmField var bufferedMs: Long = NONE.toLong()

    /** Measured network throughput while data was being transferred, bits per second. */
    @Volatile @JvmField var bandwidthBps: Long = NONE.toLong()

    /** Pictures the video decoder put out per second (both eyes counted, so 48 for 24 fps 3D). */
    @Volatile @JvmField var decodedFps: Float = NONE.toFloat()

    /** Pictures per second the content needs from the decoder's output at normal speed (0 or less: unknown). */
    @Volatile @JvmField var neededFps: Float = NONE.toFloat()

    /** Frames dropped or skipped by the player since the theater took the video. */
    @Volatile @JvmField var droppedFrames: Int = 0

    /** HF22: pictures that reached the theater but were never shown, since it took the video. */
    @Volatile @JvmField var lostPictures: Int = 0

    /** HF22: percent of the pictures of the last seconds that stayed on screen too short or too long; [NONE] = not measured. */
    @Volatile @JvmField var unevenPct: Float = NONE.toFloat()

    /** Stalls (playing, then waiting for data or the decoder) since the theater took the video; seeks do not count. */
    @Volatile @JvmField var rebufferCount: Int = 0

    /** Average CPU time of our own 3D rewrite per access unit (one picture for both eyes), milliseconds. */
    @Volatile @JvmField var loaderMsPerAu: Float = NONE.toFloat()

    /** Back to "nothing measured"; called when the theater takes or releases a player's video. */
    fun reset() {
        active = false
        bufferedMs = NONE.toLong()
        bandwidthBps = NONE.toLong()
        decodedFps = NONE.toFloat()
        neededFps = NONE.toFloat()
        droppedFrames = 0
        lostPictures = 0
        unevenPct = NONE.toFloat()
        rebufferCount = 0
        loaderMsPerAu = NONE.toFloat()
    }
}
