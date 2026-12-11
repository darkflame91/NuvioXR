package com.nuvio.tv.xr.debug

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** Where `xr-scripts/serve_test_media.py` is reached from the headset (through `adb reverse tcp:8765 tcp:8765`). */
const val XR_TEST_SERVER_BASE = "http://127.0.0.1:8765"

data class XrTestItem(
    val id: String,
    val title: String,
    val group: String,
    val path: String,
    /** Absolute playback URL, or null when the file is missing on the server. */
    val url: String?,
    val size: Long?,
    /** One line describing the expected detection result, e.g. `SBS_HALF / FLAT (metadata)`. */
    val format: String,
    /** What the file really is when the expected detection is a fallback (nometa files), e.g. `SBS_HALF, LR`. */
    val truth: String?,
    val notes: String?
) {
    val missing: Boolean get() = url == null
}

data class XrTestManifest(val items: List<XrTestItem>) {
    /** Items by group, in manifest order. */
    val groups: List<Pair<String, List<XrTestItem>>>
        get() = items.groupBy { it.group }.toList()
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.formatLine(): String {
    val expect = this["expect"] as? JsonObject ?: return "unknown"
    val parts = listOfNotNull(expect.string("layout"), expect.string("projection"))
    val hdr = expect.string("hdr")?.takeIf { it != "SDR" }
    val audio = expect.string("audio")?.takeIf { it != "STEREO" }
    val source = expect.string("source")
    return buildString {
        append(parts.joinToString(" / "))
        listOfNotNull(hdr, audio).forEach { append(" / ").append(it) }
        if (source != null) append(" (").append(source).append(')')
    }
}

/** Parses the server's `/manifest.json`; relative item URLs are resolved against [baseUrl]. Throws on invalid JSON. */
fun parseTestManifest(text: String, baseUrl: String = XR_TEST_SERVER_BASE): XrTestManifest {
    val root = Json.parseToJsonElement(text).jsonObject
    val items = (root["items"] as? JsonArray).orEmpty().mapNotNull { element ->
        val o = element as? JsonObject ?: return@mapNotNull null
        val id = o.string("id") ?: return@mapNotNull null
        val missingFlag = (o["missing"] as? JsonPrimitive)?.let { runCatching { it.boolean }.getOrDefault(false) } ?: false
        val rel = o.string("url")
        val truth = (o["truth"] as? JsonObject)?.entries
            ?.mapNotNull { (_, v) -> (v as? JsonPrimitive)?.contentOrNull }
            ?.joinToString(", ")
            ?.takeIf { it.isNotEmpty() }
        XrTestItem(
            id = id,
            title = o.string("title") ?: id,
            group = o.string("group") ?: "other",
            path = o.string("path") ?: "",
            url = if (missingFlag || rel == null) null else baseUrl.trimEnd('/') + "/" + rel.trimStart('/'),
            size = (o["size"] as? JsonPrimitive)?.longOrNull,
            format = o.formatLine(),
            truth = truth,
            notes = o.string("notes")
        )
    }
    return XrTestManifest(items)
}

/** Blocking fetch of `/manifest.json`; call off the main thread. */
fun fetchTestManifest(baseUrl: String = XR_TEST_SERVER_BASE, timeoutMs: Int = 4000): XrTestManifest {
    val conn = URL(baseUrl.trimEnd('/') + "/manifest.json").openConnection() as HttpURLConnection
    try {
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        val code = conn.responseCode
        if (code != 200) error("HTTP $code from $baseUrl/manifest.json")
        return parseTestManifest(conn.inputStream.bufferedReader().use { it.readText() }, baseUrl)
    } finally {
        conn.disconnect()
    }
}
