package com.nuvio.xr.runtime.diag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * [ProbeReport] → JSON, schema `nuvioxr.probe` v1:
 * `{schema, schemaVersion, probe, title, runId, generatedAt, status, summary, metrics{...}, checks[{name,status,detail}],
 * needsUser[...], events[{tMs,name,detail}], errors[...]}`.
 * Index (`probes-latest.json`, schema `nuvioxr.probes` v1): `{schema, schemaVersion, generatedAt,
 * probes{<id>: {title, status, summary, runId, generatedAt, file}}}`.
 */
object ProbeReportJson {

    private val pretty = Json { prettyPrint = true }

    fun encode(report: ProbeReport): String = pretty.encodeToString(JsonElement.serializer(), toJson(report))

    fun toJson(report: ProbeReport): JsonObject = buildJsonObject {
        put("schema", ProbeReport.SCHEMA)
        put("schemaVersion", ProbeReport.SCHEMA_VERSION)
        put("probe", report.probe)
        put("title", report.title)
        put("runId", report.runId)
        put("generatedAt", report.generatedAt)
        put("status", report.status.name)
        put("summary", report.summary)
        put("metrics", value(report.metrics))
        putJsonArray("checks") {
            report.checks.forEach { c ->
                add(buildJsonObject { put("name", c.name); put("status", c.status.name); put("detail", c.detail) })
            }
        }
        put("needsUser", JsonArray(report.needsUser.map { JsonPrimitive(it) }))
        putJsonArray("events") {
            report.events.forEach { e ->
                add(buildJsonObject { put("tMs", e.tMs); put("name", e.name); put("detail", e.detail) })
            }
        }
        put("errors", JsonArray(report.errors.map { JsonPrimitive(it) }))
    }

    /** Converts metric values to JSON; unknown types become their toString(). Non-finite numbers become null. */
    fun value(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Double -> if (v.isFinite()) JsonPrimitive(round(v)) else JsonNull
        is Float -> if (v.isFinite()) JsonPrimitive(round(v.toDouble())) else JsonNull
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Enum<*> -> JsonPrimitive(v.name)
        is Map<*, *> -> JsonObject(v.entries.associate { (k, item) -> k.toString() to value(item) })
        is Collection<*> -> JsonArray(v.map(::value))
        is FloatArray -> JsonArray(v.map { value(it) })
        is Distribution -> buildJsonObject {
            put("count", v.count)
            put("mean", value(v.mean)); put("min", value(v.min)); put("p50", value(v.p50))
            put("p95", value(v.p95)); put("p99", value(v.p99)); put("max", value(v.max))
        }
        is FrameStatsSummary -> buildJsonObject {
            put("frames", v.frames)
            put("durationMs", value(v.durationMs))
            put("displayPeriodMs", value(v.displayPeriodMs))
            put("refreshHz", value(v.refreshHz))
            put("measuredFps", value(v.measuredFps))
            put("cpuMs", value(v.cpuMs))
            put("waitMs", value(v.waitMs))
            put("missedFrames", v.missedFrames)
            put("missedPercent", value(v.missedPercent))
            put("maxGapPeriods", v.maxGapPeriods)
            put("notRenderedFrames", v.notRenderedFrames)
            put("discardedFrames", v.discardedFrames)
            put("displayTimeRegressions", v.displayTimeRegressions)
            put("cpuOverBudgetFrames", v.cpuOverBudgetFrames)
            put("pauses", v.pauses)
            put("pausedMs", value(v.pausedMs))
            put("intervals", v.intervals)
        }
        else -> JsonPrimitive(v.toString())
    }

    /** 3 decimals keep reports readable without losing anything meaningful for ms/fps values. */
    private fun round(d: Double): Double = Math.round(d * 1000.0) / 1000.0

    /** Index of the latest report per probe, from their parsed JSON objects (keyed by the file name they came from). */
    fun index(generatedAt: String, latest: Map<String, JsonObject>): JsonObject = buildJsonObject {
        put("schema", ProbeReport.INDEX_SCHEMA)
        put("schemaVersion", ProbeReport.INDEX_SCHEMA_VERSION)
        put("generatedAt", generatedAt)
        putJsonObject("probes") {
            latest.entries
                .mapNotNull { (file, json) -> (json["probe"] as? JsonPrimitive)?.content?.let { Triple(it, file, json) } }
                .sortedBy { it.first }
                .forEach { (id, file, json) ->
                    putJsonObject(id) {
                        for (key in listOf("title", "status", "summary", "runId", "generatedAt")) {
                            put(key, json[key] ?: JsonNull)
                        }
                        put("file", file)
                    }
                }
        }
    }

    fun encodeIndex(index: JsonObject): String = pretty.encodeToString(JsonElement.serializer(), index)

    /** Parses a probe report file's text; null if it is not a `nuvioxr.probe` object. */
    fun parseOrNull(text: String): JsonObject? = runCatching {
        val json = Json.parseToJsonElement(text).jsonObject
        json.takeIf { it["schema"]?.jsonPrimitive?.content == ProbeReport.SCHEMA }
    }.getOrNull()
}
