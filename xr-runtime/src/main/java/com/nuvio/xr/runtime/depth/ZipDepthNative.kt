package com.nuvio.xr.runtime.depth

import android.content.res.AssetManager

/**
 * P3.5b JNI of `zipdepth_ort.cpp` (ZipDepth through the ONNX Runtime C API, ARCHITECTURE-render-zipdepth.md ZD-3b).
 * Lives in libnuvio_xr.so (loaded by XrRuntime before any session). One handle per worker thread.
 */
internal object ZipDepthNative {
    /**
     * Reads [assetPath] from the APK and creates the session; 0 on failure (logged natively). BL52: [cpuMask] limits the
     * calling thread and the pool it creates to those CPUs (0 = all), [spin] = the pool waits actively.
     */
    @JvmStatic external fun nativeCreate(assets: AssetManager, assetPath: String, threads: Int, xnnpack: Boolean, cpuMask: Long, spin: Boolean): Long

    /** {height, width} of the model input. */
    @JvmStatic external fun nativeInputSize(handle: Long): IntArray?

    /** "XNNPACK" or "CPU" (always "CPU" with the ONNX Runtime the app ships). */
    @JvmStatic external fun nativeProvider(handle: Long): String

    /** [input] 3 × H × W planar RGB in 0 … 1 → [output] H × W relative inverse depth; µs, or -1 on failure. */
    @JvmStatic external fun nativeRun(handle: Long, input: FloatArray, output: FloatArray): Long

    @JvmStatic external fun nativeDestroy(handle: Long)
}
