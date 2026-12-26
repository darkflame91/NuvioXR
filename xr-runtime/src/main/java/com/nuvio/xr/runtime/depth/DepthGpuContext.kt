package com.nuvio.xr.runtime.depth

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface

/**
 * BL52 b: the GL context the depth model runs in, current on the calling thread until [close]. Its own, not shared with
 * the renderer's, and of low priority: the headset's compositor and our own frames go first, and the model gets what
 * they leave over. LiteRT takes the context that is current when the model is compiled.
 */
internal class DepthGpuContext private constructor(
    private val display: EGLDisplay,
    private val surface: EGLSurface,
    private val context: EGLContext,
    /** What the driver gave: `low`, `medium`, `high`, or `none` without the extension. */
    val priority: String,
) {
    /** False once somebody else's context is current here. */
    fun isCurrent(): Boolean = EGL14.eglGetCurrentContext() == context

    /** The display is not terminated: the whole app uses it. */
    fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    companion object {
        // EGL_IMG_context_priority
        private const val EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100
        private const val EGL_CONTEXT_PRIORITY_HIGH_IMG = 0x3101
        private const val EGL_CONTEXT_PRIORITY_MEDIUM_IMG = 0x3102
        private const val EGL_CONTEXT_PRIORITY_LOW_IMG = 0x3103

        /** Null when there is no OpenGL ES 3 here. */
        fun create(lowPriority: Boolean = true): DepthGpuContext? {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) return null
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            val wanted = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE)
            if (!EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) || count[0] == 0) return null
            val priorities = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty().contains("EGL_IMG_context_priority")
            val attributes = if (priorities) {
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL_CONTEXT_PRIORITY_LEVEL_IMG,
                    if (lowPriority) EGL_CONTEXT_PRIORITY_LOW_IMG else EGL_CONTEXT_PRIORITY_MEDIUM_IMG, EGL14.EGL_NONE)
            } else {
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            }
            val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, attributes, 0)
            if (context == null || context == EGL14.EGL_NO_CONTEXT) return null
            val surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            if (surface == null || surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) {
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                return null
            }
            val level = IntArray(1)
            val priority = if (!priorities || !EGL14.eglQueryContext(display, context, EGL_CONTEXT_PRIORITY_LEVEL_IMG, level, 0)) "none"
            else when (level[0]) {
                EGL_CONTEXT_PRIORITY_LOW_IMG -> "low"
                EGL_CONTEXT_PRIORITY_MEDIUM_IMG -> "medium"
                EGL_CONTEXT_PRIORITY_HIGH_IMG -> "high"
                else -> "0x${level[0].toString(16)}"
            }
            return DepthGpuContext(display, surface, context, priority)
        }
    }
}
