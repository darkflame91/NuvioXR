package com.nuvio.xr.runtime.diag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * [CapabilityReport] -> JSON (schema `nuvioxr.capabilities` v1). Raw numbers are kept next to names so nothing is
 * lost to a missing name table. Top level: schema, schemaVersion, generatedAt, runId, app, device, displays,
 * codecs {decoderCount, summary{mime: [...]}, multiviewTypes, decoders[...]}, audio, openxr, errors.
 */
object CapabilityReportJson {

    private val pretty = Json { prettyPrint = true }

    fun encode(report: CapabilityReport): String = pretty.encodeToString(JsonElement.serializer(), toJson(report))

    fun toJson(report: CapabilityReport): JsonObject = buildJsonObject {
        put("schema", CapabilityReport.SCHEMA)
        put("schemaVersion", CapabilityReport.SCHEMA_VERSION)
        put("generatedAt", report.generatedAt)
        put("runId", report.runId)
        put("app", app(report.app))
        put("device", report.device?.let(::device) ?: JsonNull)
        put("displays", JsonArray(report.displays.map(::display)))
        putJsonObject("codecs") {
            put("decoderCount", report.decoders.size)
            putJsonObject("summary") {
                CodecSummary.summarize(report.decoders).forEach { (mime, list) ->
                    put(mime, JsonArray(list.map(::decoderSummary)))
                }
            }
            put("multiviewTypes", strings(CodecSummary.multiviewTypes(report.decoders)))
            put("decoders", JsonArray(report.decoders.map(::codec)))
        }
        put("audio", report.audio?.let(::audio) ?: JsonNull)
        put("openxr", openXr(report.openXr))
        putJsonArray("errors") {
            report.errors.forEach { add(buildJsonObject { put("section", it.section); put("message", it.message) }) }
        }
    }

    private fun app(a: AppInfo) = buildJsonObject {
        put("packageName", a.packageName)
        put("versionName", a.versionName)
        put("versionCode", a.versionCode)
        put("debuggable", a.debuggable)
    }

    private fun device(d: DeviceInfo) = buildJsonObject {
        put("manufacturer", d.manufacturer)
        put("brand", d.brand)
        put("model", d.model)
        put("device", d.device)
        put("product", d.product)
        put("hardware", d.hardware)
        put("socManufacturer", d.socManufacturer)
        put("socModel", d.socModel)
        put("androidRelease", d.androidRelease)
        put("sdkInt", d.sdkInt)
        put("securityPatch", d.securityPatch)
        put("fingerprint", d.fingerprint)
        put("supportedAbis", strings(d.supportedAbis))
        put("glEsVersion", d.glEsVersion)
        put("totalRamMb", d.totalRamMb)
        putJsonObject("xrSystemFeatures") { d.xrSystemFeatures.forEach { (k, v) -> put(k, v) } }
        put("relatedSystemFeatures", strings(d.relatedSystemFeatures))
    }

    private fun display(d: DisplayInfo) = buildJsonObject {
        put("id", d.id)
        put("name", d.name)
        put("isDefault", d.isDefault)
        put("state", d.state)
        put("width", d.width)
        put("height", d.height)
        put("densityDpi", d.densityDpi)
        put("refreshRate", d.refreshRate)
        put("currentModeId", d.currentModeId)
        putJsonArray("modes") {
            d.modes.forEach { m ->
                add(buildJsonObject {
                    put("id", m.id)
                    put("width", m.width)
                    put("height", m.height)
                    put("refreshRate", m.refreshRate)
                    put("alternativeRefreshRates", JsonArray(m.alternativeRefreshRates.map { JsonPrimitive(it) }))
                })
            }
        }
        put("supportedRefreshRates", JsonArray(d.modes.map { it.refreshRate }.distinct().sorted().map { JsonPrimitive(it) }))
        putJsonObject("hdr") {
            put("types", strings(d.hdrTypes))
            put("maxLuminance", d.maxLuminance)
            put("maxAverageLuminance", d.maxAverageLuminance)
            put("minLuminance", d.minLuminance)
            put("isHdr", d.isHdr)
        }
        put("isWideColorGamut", d.isWideColorGamut)
    }

    private fun codec(c: CodecInfo) = buildJsonObject {
        put("name", c.name)
        put("canonicalName", c.canonicalName)
        put("hardwareAccelerated", c.hardwareAccelerated)
        put("softwareOnly", c.softwareOnly)
        put("vendor", c.vendor)
        put("alias", c.alias)
        put("hardware", CodecSummary.hardware(c))
        putJsonArray("types") { c.types.forEach { add(codecType(it)) } }
    }

    private fun codecType(t: CodecTypeInfo) = buildJsonObject {
        put("mime", t.mime)
        put("maxSupportedInstances", t.maxSupportedInstances)
        put("features", strings(t.features))
        put("requiredFeatures", strings(t.requiredFeatures))
        put("hdrProfiles", strings(CapabilityNames.hdrProfiles(t.mime, t.profileLevels)))
        putJsonArray("profileLevels") {
            t.profileLevels.forEach { pl ->
                add(buildJsonObject {
                    put("profile", pl.profile)
                    put("profileName", CapabilityNames.profileName(t.mime, pl.profile))
                    put("level", pl.level)
                    put("levelName", CapabilityNames.levelName(t.mime, pl.level))
                })
            }
        }
        t.video?.let { v ->
            putJsonObject("video") {
                put("widths", range(v.widths))
                put("heights", range(v.heights))
                put("widthAlignment", v.widthAlignment)
                put("heightAlignment", v.heightAlignment)
                put("bitrate", range(v.bitrate))
                put("frameRates", range(v.frameRates))
                putJsonArray("sizes") {
                    v.sizes.forEach { s ->
                        add(buildJsonObject {
                            put("size", "${s.width}x${s.height}")
                            put("supported", s.supported)
                            put("maxFps", s.maxFps)
                            put("achievableFpsLower", s.achievableFpsLower)
                            put("achievableFpsUpper", s.achievableFpsUpper)
                        })
                    }
                }
            }
        }
        t.audio?.let { a ->
            putJsonObject("audio") {
                put("maxInputChannelCount", a.maxInputChannelCount)
                put("sampleRates", JsonArray(a.sampleRates.map { JsonPrimitive(it) }))
                put("bitrate", a.bitrate?.let(::range) ?: JsonNull)
            }
        }
    }

    private fun decoderSummary(s: DecoderSummary) = buildJsonObject {
        put("name", s.name)
        put("hardware", s.hardware)
        put("maxSize", if (s.maxWidth != null && s.maxHeight != null) "${s.maxWidth}x${s.maxHeight}" else null)
        put("profiles", strings(s.profiles))
        put("maxLevel", s.maxLevel)
        put("hdrProfiles", strings(s.hdrProfiles))
        put("maxFps1080p", s.fps1080p)
        put("maxFps4k", s.fps4k)
        put("maxFps8k", s.fps8k)
        put("achievableFps4k", s.achievable4k)
        put("secure", s.secure)
        put("tunneled", s.tunneled)
        put("maxInstances", s.maxInstances)
    }

    private fun audio(a: AudioInfo) = buildJsonObject {
        put("outputSampleRate", a.outputSampleRate)
        put("outputFramesPerBuffer", a.outputFramesPerBuffer)
        putJsonArray("outputDevices") {
            a.outputDevices.forEach { d ->
                add(buildJsonObject {
                    put("id", d.id)
                    put("type", d.type)
                    put("productName", d.productName)
                    put("channelCounts", JsonArray(d.channelCounts.map { JsonPrimitive(it) }))
                    put("channelMasks", strings(d.channelMasks.map(CapabilityNames::channelMaskName)))
                    put("encodings", strings(d.encodings.map(CapabilityNames::encodingName)))
                    put("sampleRates", JsonArray(d.sampleRates.map { JsonPrimitive(it) }))
                })
            }
        }
        putJsonObject("spatializer") {
            val s = a.spatializer
            put("apiPresent", s.apiPresent)
            put("immersiveAudioLevel", s.immersiveAudioLevel)
            put("available", s.available)
            put("enabled", s.enabled)
            put("headTrackerAvailable", s.headTrackerAvailable)
            putJsonObject("canSpatialize") { s.canSpatialize.forEach { (k, v) -> put(k, v) } }
        }
        putJsonObject("directPlayback") { a.directPlayback.forEach { (k, v) -> put(k, v) } }
    }

    private fun openXr(x: OpenXrInfo) = buildJsonObject {
        put("status", x.status)
        put("statusDetail", x.statusDetail)
        put("xrResult", x.xrResult)
        put("xrResultName", x.xrResultName)
        put("stage", x.stage)
        put("loaderHeaderVersion", x.loaderHeaderVersion)
        put("runtimeName", x.runtimeName)
        put("runtimeVersion", x.runtimeVersion)
        put("instanceApiVersion", x.instanceApiVersion)
        putJsonArray("apiLayers") {
            x.apiLayers.forEach { l ->
                add(buildJsonObject {
                    put("name", l.name)
                    put("specVersion", l.specVersion)
                    put("layerVersion", l.layerVersion)
                    put("description", l.description)
                })
            }
        }
        put("instanceExtensionCount", x.instanceExtensions.size)
        put("notableExtensions", strings(x.instanceExtensions.map { it.name }.filter(CapabilityNames::isNotableExtension)))
        putJsonArray("instanceExtensions") {
            x.instanceExtensions.forEach { add(buildJsonObject { put("name", it.name); put("version", it.version) }) }
        }
        put("enabledExtensions", strings(x.enabledExtensions))
        put("system", x.system?.let { s ->
            buildJsonObject {
                put("name", s.name)
                put("vendorId", s.vendorId)
                put("maxLayerCount", s.maxLayerCount)
                put("maxSwapchainImageWidth", s.maxSwapchainImageWidth)
                put("maxSwapchainImageHeight", s.maxSwapchainImageHeight)
                put("orientationTracking", s.orientationTracking)
                put("positionTracking", s.positionTracking)
            }
        } ?: JsonNull)
        put("passthrough", x.passthrough?.let { p ->
            buildJsonObject {
                put("fbExtensionVersion", p.fbExtensionVersion)
                put("supportsPassthrough", p.supportsPassthrough)
                put("capabilities", strings(p.capabilities))
                put("blendModes", strings(x.viewConfigurations.flatMap { it.blendModes }.distinct()
                    .filter { it != "XR_ENVIRONMENT_BLEND_MODE_OPAQUE" }))
            }
        } ?: JsonNull)
        put("glesRequirements", if (x.glesMin != null || x.glesMax != null) buildJsonObject {
            put("min", x.glesMin)
            put("max", x.glesMax)
        } else JsonNull)
        putJsonArray("viewConfigurations") {
            x.viewConfigurations.forEach { c ->
                add(buildJsonObject {
                    put("type", c.type)
                    put("fovMutable", c.fovMutable)
                    putJsonArray("views") {
                        c.views.forEach { v ->
                            add(buildJsonObject {
                                put("recommendedWidth", v.recommendedWidth)
                                put("recommendedHeight", v.recommendedHeight)
                                put("maxWidth", v.maxWidth)
                                put("maxHeight", v.maxHeight)
                                put("recommendedSamples", v.recommendedSamples)
                                put("maxSamples", v.maxSamples)
                            })
                        }
                    }
                    put("blendModes", strings(c.blendModes))
                })
            }
        }
        put("session", x.session?.let { s ->
            buildJsonObject {
                put("created", s.created)
                put("xrResult", s.xrResult)
                put("xrResultName", s.xrResultName)
                put("error", s.error)
                put("referenceSpaces", strings(s.referenceSpaces))
                put("swapchainFormats", strings(s.swapchainFormats.map(CapabilityNames::glFormatName)))
                put("displayRefreshRates", JsonArray(s.displayRefreshRates.map { JsonPrimitive(it) }))
                put("currentDisplayRefreshRate", s.currentDisplayRefreshRate)
            }
        } ?: JsonNull)
        put("sessionSkipped", x.sessionSkipped)
    }

    private fun range(r: IntRangeInfo) = buildJsonArray { add(JsonPrimitive(r.lower)); add(JsonPrimitive(r.upper)) }

    private fun strings(values: List<String>) = JsonArray(values.map { JsonPrimitive(it) })

    // kotlinx `put` has String?/Number?/Boolean? overloads; these keep call sites uniform for nullable Int/Long/Float.
    private fun JsonObjectBuilder.put(key: String, value: Int?) = put(key, value as Number?)
    private fun JsonObjectBuilder.put(key: String, value: Long?) = put(key, value as Number?)
    private fun JsonObjectBuilder.put(key: String, value: Float?) = put(key, value as Number?)
    private fun JsonObjectBuilder.put(key: String, value: Double?) = put(key, value as Number?)
}
