package com.nuvio.tv.xr.dovi

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.nuvio.xr.bitstream.dovi.DoviRpu
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The GL side of [DoviVideoStage] on its own thread. [input] receives the decoder's pictures; each one is drawn with
 * its RPU ([putRpu], keyed by the release time, which is also the picture's SurfaceTexture timestamp) to the output
 * surface, at that surface's own buffer size and with the same presentation time.
 */
class DoviGlStage private constructor(private val thread: HandlerThread, private val handler: Handler) {
    lateinit var input: Surface
        private set

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null

    private var texName = 0
    private val shader = DoviShader()
    private val matrix = FloatArray(16)
    private val rpus = LinkedHashMap<Long, DoviRpu>()  // guarded by itself
    private var current: DoviRpu? = null
    private val size = IntArray(2)
    private val pixel = java.nio.ByteBuffer.allocateDirect(4)

    private var frames = 0L
    private var drawn = 0L
    private var unmatched = 0L
    private var drawNs = 0L
    private var reportedAt = 0L

    /** Any thread: the RPU of the picture released with [releaseTimeNs]. */
    fun putRpu(releaseTimeNs: Long, rpu: DoviRpu) = synchronized(rpus) {
        rpus[releaseTimeNs] = rpu
        if (rpus.size > MAX_RPUS) rpus.remove(rpus.keys.first())
    }

    /** Points the stage at [output] (null: pictures are only consumed); the old surface is free when this returns. */
    fun setOutput(output: Surface?) = run("setOutput") {
        makeIdle()
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
        window = EGL14.EGL_NO_SURFACE
        if (output == null || !output.isValid) return@run
        window = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        if (window == null || window == EGL14.EGL_NO_SURFACE) {
            window = EGL14.EGL_NO_SURFACE
            XrLog.w(COMPONENT, "no EGL surface for the output", "egl" to "0x%x".format(EGL14.eglGetError()))
            return@run
        }
        // After every connect. The theater's queue forgets the setting once another producer (the decoder, before the
        // stage is on) was connected to it; then waiting pictures were replaced, and in 3D many reached one eye only.
        if (output === theaterSurface && !XrRuntime.keepQueuedFrames(output)) {
            XrLog.w(COMPONENT, "the theater may lose pictures: no dequeue timeout")
        }
        drawn = 0
        drawNs = 0
        reportedAt = 0
    }

    fun release() {
        drawMs = Float.NaN
        run("release") {
            texture?.setOnFrameAvailableListener(null)
            if (::input.isInitialized) input.release()
            texture?.release()
            texture = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                makeIdle()
                shader.release()
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
                if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idle)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
            window = EGL14.EGL_NO_SURFACE
        }
        thread.quitSafely()
    }

    private fun init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, IntArray(1), 0) && configs[0] != null) { "eglChooseConfig" }
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeIdle()
        shader.init()
        val names = IntArray(1)
        GLES30.glGenTextures(1, names, 0)
        texName = names[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texName)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(texName)
        st.setOnFrameAvailableListener({ onFrame() }, handler)
        texture = st
        input = Surface(st)
        if (!XrRuntime.keepQueuedFrames(input)) XrLog.w(COMPONENT, "the decoder may lose buffers: no dequeue timeout")
    }

    private fun makeIdle() {
        EGL14.eglMakeCurrent(display, idle, idle, context)
    }

    private fun onFrame() {
        val st = texture ?: return
        val from = System.nanoTime()
        st.updateTexImage()
        frames++
        val time = st.timestamp
        val rpu = synchronized(rpus) { rpus.remove(time) }
        if (rpu == null) unmatched++ else current = rpu
        val r = current ?: return
        if (window == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(display, window, window, context)) return
        EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1)
        st.getTransformMatrix(matrix)
        shader.draw(r, texName, matrix, size[0], size[1])
        val sample = drawn + 1 == FIRST_SAMPLE || (drawn + 1) % STATS_EVERY == 0L
        val report = drawn == 0L || sample
        // Debug builds only, and not for the first picture. Reading pixels waits for the GPU (over 100 ms while the theater starts), and the
        // decoder waits with it.
        val pixels = if (sample && com.nuvio.tv.BuildConfig.DEBUG) samplePixels() else null
        val error = GLES30.glGetError()
        EGLExt.eglPresentationTimeANDROID(display, window, time)
        val swapped = EGL14.eglSwapBuffers(display, window)
        makeIdle()
        drawn++
        drawNs += System.nanoTime() - from
        if (error != GLES30.GL_NO_ERROR || !swapped) {
            XrLog.w(COMPONENT, "draw failed", "gl" to "0x%x".format(error), "swapped" to swapped, "frame" to drawn)
        } else if (report) {
            XrLog.i(COMPONENT, "IPT to SDR stage", "frames" to frames, "drawnOnSurface" to drawn, "unmatchedRpu" to unmatched,
                "output" to "${size[0]}x${size[1]}", "avgMs" to "%.1f".format(drawNs / 1e6 / (drawn - reportedAt)),
                "glError" to 0, "rgb" to pixels, "rpu" to r.describe())
            if (sample) drawMs = (drawNs / 1e6 / (drawn - reportedAt)).toFloat()
            drawNs = 0
            reportedAt = drawn
        }
    }

    /** Eight pixels across the drawn picture at 40 % of its height, as hex RGB, for the log. */
    private fun samplePixels(): String = (0 until 8).joinToString(" ") { i ->
        pixel.clear()
        GLES30.glReadPixels(size[0] * (2 * i + 1) / 16, size[1] * 2 / 5, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixel)
        "%02x%02x%02x".format(pixel.get(0), pixel.get(1), pixel.get(2))
    }

    /** Runs [block] on the GL thread and waits for it; a stuck GL thread is given up on after a while. */
    private fun run(what: String, block: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        val posted = handler.post {
            runCatching(block).onFailure { failure = it }
            done.countDown()
        }
        val ok = posted && done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS) && failure == null
        if (!ok) XrLog.w(COMPONENT, "stage call failed", "call" to what, "posted" to posted, throwable = failure)
        return ok
    }

    companion object {
        private const val COMPONENT = "dovi"
        private const val TIMEOUT_MS = 2_000L
        private const val MAX_RPUS = 32
        private const val STATS_EVERY = 480L
        private const val FIRST_SAMPLE = 240L

        /** For the stats overlay: the average time per picture of the last logged interval; NaN until measured. */
        @Volatile var drawMs = Float.NaN
            private set

        /** The theater's surface, an app-owned queue whose waiting pictures must not be replaced; null outside it. */
        @Volatile var theaterSurface: Surface? = null

        /** Null when the GPU or driver cannot do it (logged). */
        fun create(): DoviGlStage? {
            val thread = HandlerThread("NuvioXR-dovi", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            val stage = DoviGlStage(thread, Handler(thread.looper))
            if (stage.run("init") { stage.init() }) return stage
            stage.release()
            return null
        }
    }
}
