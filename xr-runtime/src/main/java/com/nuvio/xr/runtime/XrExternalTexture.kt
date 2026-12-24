package com.nuvio.xr.runtime

import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.nuvio.xr.runtime.color.XrVideoColor
import java.util.concurrent.atomic.AtomicInteger

/**
 * A `GL_TEXTURE_EXTERNAL_OES` texture owned by the render thread, exposed as a [Surface] that any producer can draw
 * into: MediaCodec/ExoPlayer video, mpv, or a VirtualDisplay hosting a UI panel. Created with
 * [XrImmersiveSession.createExternalTexture]; show it with an [XrQuad] of [XrQuad.Content.EXTERNAL_TEXTURE].
 *
 * Frame flow: the producer queues a buffer → [onFrameAvailable] fires on the shared "NuvioXR-tex" thread → at the
 * start of a render-thread frame the buffer is latched (`updateTexImage`) and, when [pacing] says it is due, released
 * for display (one copy pass on the layer path) and reported as a [Latch] in [XrImmersiveSession.FrameListener].
 * [pacing] (P2.2, [LatchPacer]): IMMEDIATE (default; panels) acquires every queued buffer and shows the newest
 * ([Latch.framesConsumed] > 1 means buffers were never shown); VIDEO acquires one buffer per display frame and shows it
 * on the display frame nearest its timestamp (the player's release time), so every decoded frame is shown once and
 * at the right time. Duplicate latches (same timestamp again) are never shown twice.
 *
 * While the session runs no frames (not running: headset asleep, app in the background, READY before begin) the render
 * thread drains queued buffers instead ([drain], P2.6c): acquired and dropped, so the producer never stalls on a full
 * queue; nothing is shown and no layer is submitted.
 *
 * Colour (P2.2): [videoColor] (set by the player glue, e.g. from Media3 `Format.colorInfo`) or, if unset, the
 * buffer's dataspace (API 33+) selects the shader's transfer / tone mapping / YUV handling ([effectiveColor]).
 *
 * Released on the render thread when the session ends: producers must detach (e.g. `player.clearVideoSurface`)
 * before the session closes.
 */
class XrExternalTexture internal constructor(val id: Int, glName: Int, width: Int, height: Int) {

    /** A frame latched on the render thread. Times are System.nanoTime() / CLOCK_MONOTONIC. */
    data class Latch(
        val textureId: Int,
        /** SurfaceTexture timestamp of the latched buffer (for MediaCodec: the release time ExoPlayer scheduled). */
        val timestampNs: Long,
        /** When the producer's newest buffer arrived (onFrameAvailable). */
        val arrivalNs: Long,
        val latchNs: Long,
        /** Predicted display time of the XR frame that will show it. */
        val displayNs: Long,
        val framesConsumed: Int,
        /** Latched on an earlier frame and held until its timestamp was due ([Pacing.VIDEO]). */
        val held: Boolean = false,
    )

    val surfaceTexture: SurfaceTexture = SurfaceTexture(glName)
    val surface: Surface
    private val pending = AtomicInteger(0)
    @Volatile private var lastArrivalNs = 0L
    @Volatile var released: Boolean = false
        private set

    /** Optional: called on the "NuvioXR-tex" thread whenever the producer queues a buffer. */
    @Volatile var onFrameAvailable: ((arrivalNs: Long) -> Unit)? = null

    /** Total buffers consumed by the render thread. */
    @Volatile var framesLatched: Long = 0
        private set

    /** Frames released for display (one copy pass each on the layer path). */
    @Volatile var framesShown: Long = 0
        private set

    private val pacer = LatchPacer()

    /** Buffers dropped by [drain] (session not running). */
    val drainedBuffers: Long get() = pacer.drained

    /** Latch pacing (P2.2), any thread; see the class comment. */
    var pacing: LatchPacer.Pacing
        get() = pacer.pacing
        set(value) {
            pacer.pacing = value
            colorDirty = true  // isVideoSource may change
        }

    /**
     * Whether this texture carries decoded video (YUV buffers): [pacing] is VIDEO or the player glue set [videoColor].
     * Panels (RGBA VirtualDisplay, IMMEDIATE pacing, no video colour) are never sampled through GL_EXT_YUV_target.
     */
    val isVideoSource: Boolean get() = pacer.pacing == LatchPacer.Pacing.VIDEO || videoColor != null

    /**
     * Colour description of the producer's frames (P2.2), any thread; null = use the buffer dataspace (API 33+), else
     * SDR BT.709. Takes effect on the next render frame (a paused frame is re-copied).
     */
    @Volatile var videoColor: XrVideoColor? = null
        set(value) {
            field = value
            colorDirty = true
        }

    /** Last buffer dataspace (android.hardware.DataSpace; 0 = unknown or API < 33). */
    @Volatile var dataSpace: Int = 0
        private set
    @Volatile private var dataSpaceColor: XrVideoColor? = null

    /** What the shader uses: [videoColor], else the dataspace's description, else SDR BT.709 limited. */
    val effectiveColor: XrVideoColor get() = videoColor ?: dataSpaceColor ?: XrVideoColor.SDR_DEFAULT

    /** Set when the colour inputs changed; the session pushes new uniforms on the render thread. */
    @Volatile internal var colorDirty = true

    /**
     * P4.3 (ARCHITECTURE-render-mvstereo.md MV3/MV4): eye tags of frame-sequential stereo video (MV-HEVC / MVC
     * rewritten to alternating eye frames), written by the player glue right before each frame is released.
     */
    val eyeTags = EyeTagRing()

    /**
     * P4.3, any thread: true while the quad showing this texture is `StereoPacking.FRAME_SEQUENTIAL`. Tagged buffers
     * are then latched as left / right pairs (both eyes updated in the same display frame); false: right-tagged buffers
     * are dropped, so a mono (or frame-packed) quad shows the left view only. Untagged buffers are not affected.
     */
    @Volatile var stereoFrames: Boolean = false

    /** P4.3: right-tagged buffers dropped in mono. */
    @Volatile var rightEyeDropped: Long = 0
        private set
    private var heldEye = EyeTagRing.NONE

    /** HF12: which source picture each eye shows per display frame (evidence for [latchStats]). */
    private val eyeTrace = EyePairTrace()
    private val port = PairPort()
    private val pairs = EyePairSequencer(port)
    private var pairing = false

    /** HF22: pictures per second of the playing video (one per eye pair), 0 = unknown, and its playback speed. Any thread. */
    @Volatile var pictureFps: Float = 0f
    @Volatile var pictureSpeed: Float = 1f
    private val cadence = PictureCadence()

    /** HF22, any thread: video pictures that reached the theater but were never shown. */
    val lostPictures: Long get() = pairs.lost + pacer.skipped
    /** HF22: picture changes judged by [PictureCadence], and those that came too early or too late. */
    val pictureChanges: Long get() = cadence.pictures
    val unevenPictures: Long get() = cadence.uneven

    /** Latch counters for probes: shown, latched, duplicates, skipped, holds, max hold. */
    fun latchStats(): Map<String, Any?> = linkedMapOf(
        "pacing" to pacer.pacing.name,
        "buffersLatched" to framesLatched,
        "framesShown" to framesShown,
        "duplicateLatches" to pacer.duplicates,
        "skippedBuffers" to pacer.skipped,
        "heldFrames" to pacer.holds,
        "maxHoldMs" to "%.1f".format(pacer.maxHoldNs / 1e6),
        "drainedBuffers" to pacer.drained,
        "eyeSeq" to "pairs=${pairs.pairs} orphans=${pairs.orphans} solos=${pairs.solos} skipped=${pairs.skipped}",
        "eyeTrace" to eyeTrace.summary(),
        "pictures" to "changes=$pictureChanges uneven=$unevenPictures lost=$lostPictures",
        "rightEyeDropped" to rightEyeDropped,
        "dataSpace" to "0x%08x".format(dataSpace),
        "color" to effectiveColor.describe(),
    )

    private val transform = FloatArray(16)

    init {
        if (width > 0 && height > 0) surfaceTexture.setDefaultBufferSize(width, height)
        surfaceTexture.setOnFrameAvailableListener({
            val now = System.nanoTime()
            lastArrivalNs = now
            pending.incrementAndGet()
            onFrameAvailable?.invoke(now)
        }, frameHandler)
        surface = Surface(surfaceTexture)
    }

    /**
     * Render thread, once per display frame: shows a held frame that became due, or latches queued buffers per
     * [pacing]. [apply] hands a frame to native code for display (eye tag: [EyeTagRing.NONE] for untagged buffers);
     * returns that frame as a [Latch], or null. With [stereoFrames] and tagged frames [EyePairSequencer] decides instead:
     * both eyes of a source picture are shown in the same display frame ([flushEye] copies the first one into its
     * swapchain before the second buffer is acquired).
     */
    internal fun latch(
        displayNs: Long,
        periodNs: Long,
        flushEye: () -> Unit = {},
        apply: (transform: FloatArray, timestampNs: Long, eye: Int) -> Unit,
    ): Latch? {
        if (released) return null
        val latch = latchFrame(displayNs, periodNs, flushEye, apply)
        if (stereoFrames && eyeTags.hasTags) eyeTrace.endFrame()
        // RV11: the late eye of a picture already on screen is not a picture change.
        if (latch != null && isVideoSource && !(pairing && pairs.completedOnly)) cadence.onPicture(displayNs, periodNs, pictureFps * pictureSpeed)
        return latch
    }

    private fun latchFrame(
        displayNs: Long,
        periodNs: Long,
        flushEye: () -> Unit,
        apply: (transform: FloatArray, timestampNs: Long, eye: Int) -> Unit,
    ): Latch? {
        val now = System.nanoTime()
        if (stereoFrames && eyeTags.hasTags) {
            if (!pairing) {
                pacer.reset()
                heldEye = EyeTagRing.NONE
                pairing = true
            }
            port.apply = apply
            port.flushEye = flushEye
            port.displayNs = displayNs
            port.latch = null
            pairs.step(displayNs, periodNs, now, pairLeadEye)
            return port.latch
        }
        if (pairing) {
            pairing = false
            pairs.reset()
        }
        pacer.takeDueHeld(displayNs, periodNs, now)?.let { held ->
            val eye = heldEye
            heldEye = EyeTagRing.NONE
            return show(held.timestampNs, held.latchNs, held.framesConsumed, displayNs, true, eye, apply)
        }
        val count = pacer.buffersToAcquire(pending.get())
        if (count <= 0) return null
        var timestamp = acquire(count) ?: return null
        var eye = if (eyeTags.hasTags) eyeTags.eyeOf(timestamp) else EyeTagRing.NONE
        if (eye == EyeTagRing.RIGHT && !stereoFrames) {
            // Mono view of frame-sequential stereo: the left view only (the right one would alternate with it).
            rightEyeDropped++
            pacer.onSeen(timestamp)
            if (pending.get() <= 0) return null
            timestamp = acquire(1) ?: return null
            eye = eyeTags.eyeOf(timestamp)
            if (eye == EyeTagRing.RIGHT) {
                rightEyeDropped++
                pacer.onSeen(timestamp)
                return null
            }
        }
        return when (pacer.onAcquired(timestamp, count, displayNs, periodNs, now)) {
            LatchPacer.Decision.SHOW -> show(timestamp, now, count, displayNs, false, eye, apply)
            LatchPacer.Decision.HOLD -> {
                heldEye = eye
                null
            }
            LatchPacer.Decision.DUPLICATE -> null
        }
    }

    /** P4.3: the eye of the base view, which leads every pair; set from the stream's metadata (MV3). Any thread. */
    @Volatile var pairLeadEye: Int = EyeTagRing.LEFT

    /** HF12: [EyePairSequencer]'s view of this texture; the per-frame arguments are set before each step. */
    private inner class PairPort : EyePairSequencer.Port {
        var apply: (transform: FloatArray, timestampNs: Long, eye: Int) -> Unit = { _, _, _ -> }
        var flushEye: () -> Unit = {}
        var displayNs = 0L
        var latch: Latch? = null

        override fun queued(): Int = pending.get()
        override fun acquire(): Long? = this@XrExternalTexture.acquire(1)?.also(pacer::onSeen)
        override fun tagOf(timestampNs: Long) = eyeTags.tagOf(timestampNs)
        override fun tagAfter(timestampNs: Long) = eyeTags.tagAfter(timestampNs)
        override fun hide() = apply(transform, surfaceTexture.timestamp, EYE_HELD)
        override fun flush() = flushEye()
        override fun show(timestampNs: Long, eye: Int, pair: Long, acquiredNs: Long) {
            val shown = show(timestampNs, acquiredNs, 1, displayNs, false, eye, apply)
            if (latch == null) latch = shown
        }
    }

    /** Acquires [count] queued buffers (the newest stays in the texture); its timestamp, or null on failure. */
    private fun acquire(count: Int): Long? {
        try {
            repeat(count) { surfaceTexture.updateTexImage() }
        } catch (error: RuntimeException) {
            XrLog.w("texture", "updateTexImage failed", "id" to id, throwable = error)
            return null
        }
        pending.updateAndGet { (it - count).coerceAtLeast(0) }
        framesLatched += count
        surfaceTexture.getTransformMatrix(transform)
        readDataSpace()
        return surfaceTexture.timestamp
    }

    /**
     * Render thread, while the session runs no frames: acquires every queued buffer and drops it (nothing is shown).
     * Returns the number of buffers drained.
     */
    internal fun drain(): Int {
        if (released) return 0
        val count = pending.get()
        if (count <= 0) return 0
        try {
            repeat(count) { surfaceTexture.updateTexImage() }
        } catch (error: RuntimeException) {
            XrLog.w("texture", "updateTexImage failed (drain)", "id" to id, throwable = error)
            return 0
        }
        pending.updateAndGet { (it - count).coerceAtLeast(0) }
        framesLatched += count
        heldEye = EyeTagRing.NONE
        pairs.reset()
        pacer.onDrained(surfaceTexture.timestamp, count)
        readDataSpace()
        return count
    }

    private fun show(
        timestampNs: Long,
        latchNs: Long,
        framesConsumed: Int,
        displayNs: Long,
        held: Boolean,
        eye: Int,
        apply: (transform: FloatArray, timestampNs: Long, eye: Int) -> Unit,
    ): Latch {
        apply(transform, timestampNs, eye)
        framesShown++
        if (stereoFrames && eyeTags.hasTags) eyeTrace.onShown(eye, eyeTags.tagOf(timestampNs)?.pair ?: EyeTagRing.NO_PAIR)
        return Latch(id, timestampNs, lastArrivalNs, latchNs, displayNs, framesConsumed, held)
    }

    private fun readDataSpace() {
        if (Build.VERSION.SDK_INT < 33) return
        val value = try {
            surfaceTexture.dataSpace
        } catch (error: RuntimeException) {
            return
        }
        if (value == dataSpace) return
        dataSpace = value
        dataSpaceColor = XrVideoColor.fromDataSpace(value)
        colorDirty = true
        XrLog.i("texture", "dataspace changed", "id" to id, "dataSpace" to "0x%08x".format(value),
            "color" to dataSpaceColor?.describe())
    }

    /** Render thread, at session end. */
    internal fun release() {
        if (released) return
        released = true
        surfaceTexture.setOnFrameAvailableListener(null)
        surface.release()
        surfaceTexture.release()
    }

    private companion object {
        /** Native eye tag: the texture holds a frame that is not shown yet (kEyeHeld in quad_renderer.h). */
        const val EYE_HELD = 2

        /** Frame-available callbacks on their own thread: precise arrival times, independent of a busy main thread. */
        val frameHandler: Handler by lazy {
            val thread = HandlerThread("NuvioXR-tex").apply { start() }
            Handler(thread.looper)
        }
    }
}
