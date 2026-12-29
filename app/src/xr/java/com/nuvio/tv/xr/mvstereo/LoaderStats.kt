package com.nuvio.tv.xr.mvstereo

/**
 * What the loader thread of the playing video does, to tell a slow network from slow work of our own and from a file
 * whose tracks lie far apart. Written by the loader thread only; read (as rates over time) by
 * [com.nuvio.tv.xr.theater.TheaterPlaybackMeter].
 */
internal class LoaderStats {
    /** Video samples (access units) read from the container, and their bytes. */
    @Volatile var accessUnits = 0L
    @Volatile var videoBytes = 0L

    /** The time of the video's first frame, 0 = at the start or unknown (from the seek map; [NativeFrameSequential]). */
    @Volatile var firstFrameUs = 0L

    /** Time inside `Extractor.read`: waiting for the network, parsing and rewriting. The rest is the load control's pause. */
    @Volatile var readNs = 0L

    /** The part of [readNs] spent in the MV-HEVC / MVC rewrite. */
    @Volatile var rewriteNs = 0L

    /** Times the extractor jumped so far that the stream had to be opened again (a new HTTP request that never ends). */
    @Volatile var reopens = 0

    /** Jumps answered without that: short ranges of their own ([ScatteredReads]), and the time they took. */
    @Volatile var rangeRequests = 0
    @Volatile var rangeBytes = 0L
    @Volatile var rangeNs = 0L

    /**
     * Of [rangeBytes], what the extractor read or skipped over, and what had been fetched before and thrown away
     * unread.
     */
    @Volatile var rangeBytesRead = 0L
    @Volatile var rangeBytesAgain = 0L

    /** The file's tracks lie far apart: short ranges took a large share of the loading time. */
    val scattered: Boolean get() = rangeNs > readNs * 4 / 10

    companion object {
        /** The stats of the extractor that opened a video track last (the playing stream). */
        @Volatile var current: LoaderStats? = null
    }
}
