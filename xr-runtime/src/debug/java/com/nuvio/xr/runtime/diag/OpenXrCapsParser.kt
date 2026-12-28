package com.nuvio.xr.runtime.diag

import com.nuvio.xr.runtime.XrProbeResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Turns the JSON produced by the native capability collector (`xr_capabilities.cpp`, via
 * `XrRuntime.collectOpenXrCapabilitiesJson`) into [OpenXrInfo]. Lenient: missing or malformed fields become
 * null/empty, never an exception.
 */
object OpenXrCapsParser {

    fun parse(json: String): OpenXrInfo {
        val root = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()
            ?: return OpenXrInfo.unavailable(XrProbeResult.Status.ERROR.name, "malformed OpenXR capability JSON")

        root.str("skipped")?.let { return OpenXrInfo.unavailable(XrProbeResult.Status.SKIPPED.name, it) }
        root.str("nativeUnavailable")?.let {
            return OpenXrInfo.unavailable(
                XrProbeResult.Status.NATIVE_UNAVAILABLE.name, "NuvioXR native library unavailable: $it",
            )
        }
        root.str("error")?.let { return OpenXrInfo.unavailable(XrProbeResult.Status.ERROR.name, it) }

        val result = root.int("result") ?: XrProbeResult.XR_ERROR_RUNTIME_FAILURE
        val resultName = root.str("resultName")
        val stage = root.str("stage") ?: ""
        val status = XrProbeResult.statusFor(result, stage)
        val detail = when (status) {
            XrProbeResult.Status.AVAILABLE -> "OpenXR runtime and HMD available"
            XrProbeResult.Status.NO_RUNTIME -> "no OpenXR runtime on this device ($resultName at stage $stage)"
            XrProbeResult.Status.NO_HMD -> "OpenXR runtime present but no head-mounted display ($resultName)"
            else -> "OpenXR error $resultName at stage $stage"
        }

        val session = root.obj("session")?.let { s ->
            OpenXrSessionCaps(
                created = s.bool("created") ?: false,
                xrResult = s.int("result"),
                xrResultName = s.str("resultName"),
                error = s.str("error"),
                referenceSpaces = s.arr("referenceSpaces").mapNotNull { it.prim()?.content },
                swapchainFormats = s.arr("swapchainFormats").mapNotNull { it.prim()?.longOrNull },
                displayRefreshRates = s.arr("displayRefreshRates").mapNotNull { it.prim()?.doubleOrNull?.toFloat() },
                currentDisplayRefreshRate = s.double("currentDisplayRefreshRate")?.toFloat(),
            )
        }

        return OpenXrInfo(
            status = status.name,
            statusDetail = detail,
            xrResult = result,
            xrResultName = resultName,
            stage = stage,
            loaderHeaderVersion = root.str("loaderHeaderVersion"),
            runtimeName = root.str("runtimeName"),
            runtimeVersion = root.str("runtimeVersion"),
            instanceApiVersion = root.str("instanceApiVersion"),
            apiLayers = root.arr("apiLayers").mapNotNull { it as? JsonObject }.map {
                OpenXrApiLayer(
                    name = it.str("name").orEmpty(),
                    specVersion = it.str("specVersion").orEmpty(),
                    layerVersion = it.int("layerVersion") ?: 0,
                    description = it.str("description").orEmpty(),
                )
            },
            instanceExtensions = root.arr("instanceExtensions").mapNotNull { it as? JsonObject }.map {
                OpenXrExtension(it.str("name").orEmpty(), it.int("version") ?: 0)
            },
            enabledExtensions = root.arr("enabledExtensions").mapNotNull { it.prim()?.content },
            system = root.obj("system")?.let {
                OpenXrSystem(
                    name = it.str("name").orEmpty(),
                    vendorId = it.long("vendorId") ?: 0,
                    maxLayerCount = it.int("maxLayerCount") ?: 0,
                    maxSwapchainImageWidth = it.int("maxSwapchainImageWidth") ?: 0,
                    maxSwapchainImageHeight = it.int("maxSwapchainImageHeight") ?: 0,
                    orientationTracking = it.bool("orientationTracking") ?: false,
                    positionTracking = it.bool("positionTracking") ?: false,
                )
            },
            passthrough = root.obj("passthrough")?.let {
                OpenXrPassthrough(
                    fbExtensionVersion = it.int("fbExtensionVersion") ?: 0,
                    supportsPassthrough = it.bool("supportsPassthrough"),
                    capabilities = it.arr("capabilities").mapNotNull { c -> c.prim()?.content },
                )
            },
            glesMin = root.obj("glesRequirements")?.str("min"),
            glesMax = root.obj("glesRequirements")?.str("max"),
            viewConfigurations = root.arr("viewConfigurations").mapNotNull { it as? JsonObject }.map { config ->
                OpenXrViewConfiguration(
                    type = config.str("type").orEmpty(),
                    fovMutable = config.bool("fovMutable"),
                    views = config.arr("views").mapNotNull { it as? JsonObject }.map {
                        OpenXrView(
                            recommendedWidth = it.int("recommendedWidth") ?: 0,
                            recommendedHeight = it.int("recommendedHeight") ?: 0,
                            maxWidth = it.int("maxWidth") ?: 0,
                            maxHeight = it.int("maxHeight") ?: 0,
                            recommendedSamples = it.int("recommendedSamples") ?: 0,
                            maxSamples = it.int("maxSamples") ?: 0,
                        )
                    },
                    blendModes = config.arr("blendModes").mapNotNull { it.prim()?.content },
                )
            },
            session = session,
            sessionSkipped = root.str("sessionSkipped"),
        )
    }

    private fun JsonElement.prim(): JsonPrimitive? = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }
    private fun JsonObject.str(key: String): String? = this[key]?.prim()?.takeIf { it.isString }?.content
    private fun JsonObject.int(key: String): Int? = this[key]?.prim()?.intOrNull
    private fun JsonObject.long(key: String): Long? = this[key]?.prim()?.longOrNull
    private fun JsonObject.double(key: String): Double? = this[key]?.prim()?.doubleOrNull
    private fun JsonObject.bool(key: String): Boolean? = this[key]?.prim()?.booleanOrNull
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()
}
