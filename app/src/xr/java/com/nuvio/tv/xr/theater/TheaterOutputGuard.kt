package com.nuvio.tv.xr.theater

import androidx.media3.common.C

/**
 * When the theater puts its texture back as the ExoPlayer output (P2.6c, M1; ARCHITECTURE-handoff.md §2.2), pure so the rules
 * are JVM-tested.
 *
 * While the theater shows, the 2D window can stay RESUMED behind it and recompose. For a new player instance upstream's
 * `remember(context, player) { PlayerView(…).apply { this.player = player } }` then calls `setVideoSurfaceView(…)`,
 * which takes the output off the texture. ExoPlayer reports every output change as a surface size:
 * `setVideoSurface(Surface)` reports [C.LENGTH_UNSET] × [C.LENGTH_UNSET], a SurfaceView / TextureView its size (0 × 0 if
 * its surface is gone). So any other size while attached means the output was taken: re-assert the texture.
 *
 * At most [maxPerWindow] re-asserts within [windowMs] (a guard against a ping-pong with another binder); later ones are
 * counted in [suppressed] (the first of a burst asks for one delayed retry, [takeSuppressionNotice]).
 */
internal class TheaterOutputGuard(
    private val maxPerWindow: Int = 10,
    val windowMs: Long = 5_000L,
) {
    private val recent = ArrayDeque<Long>()
    private var noticePending = false
    private var noticed = false

    var reasserts = 0
        private set
    var suppressed = 0
        private set

    /** `onSurfaceSizeChanged` while the texture should be the output: true = re-assert it now. */
    fun onSurfaceSize(width: Int, height: Int, nowMs: Long): Boolean =
        !isTextureSize(width, height) && allow(nowMs)

    /** `onRenderedFirstFrame` while attached; [onTexture]: the output is the texture surface. True = re-assert. */
    fun onFirstFrame(onTexture: Boolean, nowMs: Long): Boolean = !onTexture && allow(nowMs)

    /** A new bind (instance change or attach): the re-assert budget starts again. */
    fun reset() {
        recent.clear()
        noticePending = false
        noticed = false
    }

    /**
     * True once per suppression burst (after a call that returned false because of the cap): the caller warns and
     * schedules one retry after [windowMs], so a suppressed takeover is not left on the other view for good.
     */
    fun takeSuppressionNotice(): Boolean = noticePending.also { noticePending = false }

    private fun allow(nowMs: Long): Boolean {
        while (recent.isNotEmpty() && nowMs - recent.first() >= windowMs) recent.removeFirst()
        if (recent.size >= maxPerWindow) {
            suppressed++
            if (!noticed) {
                noticed = true
                noticePending = true
            }
            return false
        }
        noticed = false
        recent.addLast(nowMs)
        reasserts++
        return true
    }

    companion object {
        /** The size ExoPlayer reports for `setVideoSurface(Surface)`, i.e. our texture. */
        fun isTextureSize(width: Int, height: Int): Boolean = width == C.LENGTH_UNSET && height == C.LENGTH_UNSET
    }
}
