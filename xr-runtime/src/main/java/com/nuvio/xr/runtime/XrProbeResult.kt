package com.nuvio.xr.runtime

/** Result of [XrRuntime.probe]: whether an OpenXR runtime and a head-mounted display are usable. */
data class XrProbeResult(
    val status: Status,
    /** Raw `XrResult` of the last OpenXR call (0 = XR_SUCCESS). */
    val xrResult: Int,
    val xrResultName: String,
    /** Last stage reached: native, loader, extensions, instance, system, done. */
    val stage: String,
    val runtimeName: String?,
    val runtimeVersion: String?,
    val systemName: String?,
    val extensionCount: Int,
) {
    enum class Status {
        /** Runtime present and an HMD system was found. */
        AVAILABLE,
        /** No OpenXR runtime on this device (normal on phones, TVs, emulators without XR). */
        NO_RUNTIME,
        /** Runtime present but no HMD right now (form factor unsupported/unavailable). */
        NO_HMD,
        /** Our native library is not available on this ABI/device. */
        NATIVE_UNAVAILABLE,
        /** Not run: an immersive session is open in this process (one XrInstance per process on Quest). */
        SKIPPED,
        /** Anything else; see [xrResultName]. */
        ERROR,
    }

    val isAvailable: Boolean get() = status == Status.AVAILABLE

    companion object {
        internal const val XR_ERROR_RUNTIME_FAILURE = -2
        internal const val XR_ERROR_FORM_FACTOR_UNSUPPORTED = -34
        internal const val XR_ERROR_FORM_FACTOR_UNAVAILABLE = -35
        internal const val XR_ERROR_RUNTIME_UNAVAILABLE = -51

        fun nativeUnavailable(reason: String) = XrProbeResult(
            status = Status.NATIVE_UNAVAILABLE,
            xrResult = XR_ERROR_RUNTIME_FAILURE,
            xrResultName = reason,
            stage = "native",
            runtimeName = null,
            runtimeVersion = null,
            systemName = null,
            extensionCount = 0,
        )

        /** Classifies a native probe outcome (last XrResult + last stage reached). */
        fun statusFor(result: Int, stage: String): Status = when {
            result >= 0 && stage == "done" -> Status.AVAILABLE
            result == XR_ERROR_RUNTIME_UNAVAILABLE -> Status.NO_RUNTIME
            // The loader reports a missing runtime before an instance exists.
            result < 0 && (stage == "loader" || stage == "extensions") -> Status.NO_RUNTIME
            result == XR_ERROR_FORM_FACTOR_UNSUPPORTED || result == XR_ERROR_FORM_FACTOR_UNAVAILABLE -> Status.NO_HMD
            else -> Status.ERROR
        }

        fun skipped(reason: String) = XrProbeResult(
            status = Status.SKIPPED,
            xrResult = 0,
            xrResultName = reason,
            stage = "skipped",
            runtimeName = null,
            runtimeVersion = null,
            systemName = null,
            extensionCount = 0,
        )

        /**
         * Parses the array returned by the native probe:
         * `[xrResult, xrResultName, stage, runtimeName, runtimeVersion, systemName, extensionCount]`.
         */
        fun fromNative(fields: Array<String?>?): XrProbeResult {
            if (fields == null || fields.size < 7) return nativeUnavailable("malformed native probe result")
            val result = fields[0]?.toIntOrNull() ?: XR_ERROR_RUNTIME_FAILURE
            val stage = fields[2].orEmpty()
            val status = statusFor(result, stage)
            return XrProbeResult(
                status = status,
                xrResult = result,
                xrResultName = fields[1].orEmpty(),
                stage = stage,
                runtimeName = fields[3]?.takeIf { it.isNotEmpty() },
                runtimeVersion = fields[4]?.takeIf { it.isNotEmpty() },
                systemName = fields[5]?.takeIf { it.isNotEmpty() },
                extensionCount = fields[6]?.toIntOrNull() ?: 0,
            )
        }
    }
}
