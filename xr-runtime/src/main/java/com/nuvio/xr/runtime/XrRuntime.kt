package com.nuvio.xr.runtime

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

    /**
     * Serializes everything that creates an XrInstance outside an immersive session (probe, capability report)
     * against immersive session start. Meta Quest allows only one XrInstance per process: a probe while
     * [XrImmersiveSession] runs fails with XR_ERROR_LIMIT_REACHED, and a session started during a probe could too.
     */
    private val instanceLock = Any()
    private var activeImmersiveSessions = 0

    /** True while an [XrImmersiveSession] exists in this process; OpenXR probes are skipped then. */
    val isImmersiveSessionActive: Boolean get() = synchronized(instanceLock) { activeImmersiveSessions > 0 }

    /** Reason reported when a probe is skipped because of an immersive session. */
    const val SKIPPED_IMMERSIVE_SESSION =
        "skipped: an immersive OpenXR session is open in this process (Meta Quest allows one XrInstance per process)"

    internal fun immersiveSessionStarting() = synchronized(instanceLock) { activeImmersiveSessions++ }

    internal fun immersiveSessionClosed() = synchronized(instanceLock) {
        if (activeImmersiveSessions > 0) activeImmersiveSessions--
    }

    /** Runs [block] holding the instance lock unless an immersive session is open (then returns null). */
    private inline fun <T> withoutImmersiveSession(block: () -> T): T? = synchronized(instanceLock) {
        if (activeImmersiveSessions > 0) null else block()
    }

    /** True once `libnuvio_xr.so` (and with it `libopenxr_loader.so`) is loaded. */
    val isNativeLoaded: Boolean get() = nativeState == true

    /**
     * HF10, HF17: makes the producer of [surface] (a SurfaceTexture of this app) wait up to a second for a free buffer while
     * its frames still wait to be shown. By default it does not wait, with two bad effects:
     * - a GL producer replaces the waiting frame, which loses single eyes of frame-sequential stereo;
     * - a decoder (MediaCodec on the Quest 2: "ACodec: dequeueBuffer failed: WOULD_BLOCK") gives the buffer up. Each time it
     *   goes on with one buffer less, until it delivers a few pictures per second or none; only a flush ends that. It took
     *   no more than some late pictures released at once, or a few slow display frames when the theater opens.
     * Set it before the producer connects. False when the device cannot do it.
     */
    fun keepQueuedFrames(surface: android.view.Surface): Boolean =
        loadNative() && runCatching { XrNative.nativeSetDequeueTimeout(surface, 1_000_000_000L) }.getOrDefault(false)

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
            withoutImmersiveSession { XrProbeResult.fromNative(XrNative.nativeProbe(context)) }
                ?: XrProbeResult.skipped(SKIPPED_IMMERSIVE_SESSION)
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

    /**
     * Full OpenXR capability collection for the diagnostics report (raw JSON from native code, parsed by
     * [com.nuvio.xr.runtime.diag.OpenXrCapsParser]). Blocking, off the main thread. Never throws. Returns
     * `{"skipped": reason}` while an immersive session is open, `{"nativeUnavailable": reason}` without native code.
     * [withSession] also creates (never begins) a short-lived XrSession for swapchain formats, reference spaces and
     * display refresh rates.
     */
    fun collectOpenXrCapabilitiesJson(context: Context, withSession: Boolean): String {
        if (!loadNative()) return jsonReason("nativeUnavailable", nativeError ?: "native library unavailable")
        return try {
            withoutImmersiveSession {
                XrNative.nativeCollectCapabilities(context, withSession)?.toString(Charsets.UTF_8)
                    ?: jsonReason("error", "native returned null")
            } ?: jsonReason("skipped", SKIPPED_IMMERSIVE_SESSION)
        } catch (error: Throwable) {
            XrLog.e(COMPONENT, "capability collection crashed", throwable = error)
            jsonReason("error", "${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun jsonReason(key: String, reason: String): String = buildJsonObject { put(key, reason) }.toString()
}
