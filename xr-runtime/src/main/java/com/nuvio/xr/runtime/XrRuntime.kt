package com.nuvio.xr.runtime

import android.content.Context
import android.content.pm.PackageManager

/**
 * Entry point of the NuvioXR runtime. Everything here is safe to call on any device: on phones, TVs, emulators and
 * unsupported ABIs it reports "not available" instead of throwing.
 */
object XrRuntime {
    private const val COMPONENT = "runtime"
    private const val NATIVE_LIBRARY = "nuvio_xr"

    /**
     * System features that indicate an XR headset: Android XR (xr.api.openxr), Meta Quest (oculus.hardware.standalone_vr;
     * Quest 2 on Horizon OS does not declare vr.headtracking), and the generic vr.headtracking (other headsets).
     */
    val XR_SYSTEM_FEATURES = listOf(
        "android.software.xr.api.openxr",
        "oculus.hardware.standalone_vr",
        "android.hardware.vr.headtracking",
    )

    @Volatile private var nativeState: Boolean? = null
    private var nativeError: String? = null

    /** True once `libnuvio_xr.so` (and with it `libopenxr_loader.so`) is loaded. */
    val isNativeLoaded: Boolean get() = nativeState == true

    /** Loads the native libraries once. Returns false (and logs why) if they are missing for this ABI. */
    @Synchronized
    fun loadNative(): Boolean {
        nativeState?.let { return it }
        val loaded = try {
            // libnuvio_xr.so depends on libopenxr_loader.so; load it first explicitly for clearer errors.
            System.loadLibrary("openxr_loader")
            System.loadLibrary(NATIVE_LIBRARY)
            true
        } catch (error: UnsatisfiedLinkError) {
            nativeError = error.message ?: error.javaClass.simpleName
            XrLog.w(COMPONENT, "native library unavailable", "error" to nativeError)
            false
        } catch (error: SecurityException) {
            nativeError = error.message ?: error.javaClass.simpleName
            XrLog.w(COMPONENT, "native library blocked", "error" to nativeError)
            false
        }
        nativeState = loaded
        if (loaded) XrLog.i(COMPONENT, "native library loaded")
        return loaded
    }

    /** Cheap check without loading native code: does the device declare an XR headset feature? */
    fun hasXrSystemFeature(packageManager: PackageManager): Boolean =
        XR_SYSTEM_FEATURES.any { feature ->
            runCatching { packageManager.hasSystemFeature(feature) }.getOrDefault(false)
        }

    /**
     * Full availability check: loader init, instance creation and HMD lookup (no session). Blocking (tens of ms,
     * IPC to the runtime): call it off the main thread. Pass an Activity where possible (some runtimes want one).
     */
    fun probe(context: Context): XrProbeResult {
        if (!loadNative()) return XrProbeResult.nativeUnavailable(nativeError ?: "native library unavailable")
        val result = try {
            XrProbeResult.fromNative(XrNative.nativeProbe(context))
        } catch (error: Throwable) {
            XrLog.e(COMPONENT, "probe crashed", throwable = error)
            XrProbeResult.nativeUnavailable(error.javaClass.simpleName)
        }
        XrLog.i(
            COMPONENT, "probe",
            "status" to result.status, "result" to result.xrResultName, "stage" to result.stage,
            "runtime" to result.runtimeName, "runtimeVersion" to result.runtimeVersion,
            "system" to result.systemName, "extensions" to result.extensionCount,
        )
        return result
    }
}
