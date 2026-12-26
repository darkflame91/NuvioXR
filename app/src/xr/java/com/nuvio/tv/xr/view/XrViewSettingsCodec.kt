package com.nuvio.tv.xr.view

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.xr.theater.DepthStrength
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.ScreenRigSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * P3.3a: [XrViewSettings] / [XrTitleOverride] <-> the per-profile `xr_view` Preferences store (ARCHITECTURE.md §9).
 * Pure (DataStore Preferences only); JVM-tested.
 *
 * - Defaults: flat keys; the rig ones are [ScreenRigSettings]' `rig.*` names. Missing keys keep the defaults, unknown
 *   enum names too, and the result is clamped (read-time), so old or hand-edited stores never reach the rig unclamped.
 * - Title overrides: one JSON string `title.overrides` = `{ "<XrTitleKey>": { "s": "<XrStereoMode>", "w": <swap>, "p": "<XrProjectionMode>", "t": <ms> } }`,
 *   (a former "f", the film's position, is ignored and goes with the next write), at most [MAX_TITLE_OVERRIDES] entries; the least recently set ones are dropped first.
 */
object XrViewSettingsCodec {
    const val VERSION = 1
    const val MAX_TITLE_OVERRIDES = 500

    val KEY_VERSION = intPreferencesKey("view.version")
    val KEY_WIDTH = floatPreferencesKey(ScreenRigSettings.KEY_WIDTH)
    val KEY_DISTANCE = floatPreferencesKey(ScreenRigSettings.KEY_DISTANCE)
    val KEY_CURVATURE = floatPreferencesKey(ScreenRigSettings.KEY_CURVATURE)
    val KEY_TILT = floatPreferencesKey(ScreenRigSettings.KEY_TILT)
    val KEY_HEIGHT = floatPreferencesKey(ScreenRigSettings.KEY_HEIGHT)
    val KEY_STEREO_MODE = stringPreferencesKey("view.stereoMode")
    val KEY_SWAP_EYES = booleanPreferencesKey("view.swapEyes")
    /**
     * BL21. Not the former `view.subtitleDepthM`: that was written with every other setting (2 cm, or what was tried on a
     * slider that did nothing) before anything was drawn with it, so it says nothing about what the user wants.
     */
    val KEY_SUBTITLE_DEPTH = floatPreferencesKey("view.subtitleForwardM")
    val KEY_ENVIRONMENT = stringPreferencesKey("view.environment")
    val KEY_DEPTH3D = booleanPreferencesKey("view.depth3d")  // P3.5
    val KEY_DEPTH3D_MODEL = stringPreferencesKey("view.depth3dModel")  // P3.5c
    val KEY_DEPTH3D_RUNTIME = stringPreferencesKey("view.depth3dRuntime")  // BL52 b
    val KEY_DEPTH3D_STRENGTH = intPreferencesKey("view.depth3dStrength")  // P3.6
    /** P3.5c, percent; read once as [KEY_DEPTH3D_STRENGTH], then removed. */
    val KEY_DEPTH3D_STRENGTH_PCT = intPreferencesKey("view.depth3dStrengthPct")
    val KEY_FILM_DEPTH_STRENGTH = intPreferencesKey("view.filmDepthStrength")  // P3.6
    val KEY_SHARPNESS = intPreferencesKey("view.sharpness")  // PQ3
    val KEY_DEVICE_STATS = booleanPreferencesKey("view.deviceStats")  // HF20
    val KEY_GLOW = stringPreferencesKey("view.glow")  // P7.2
    val KEY_GLOW_BRIGHTNESS = intPreferencesKey("view.glowBrightnessPct")
    val KEY_TITLE_OVERRIDES = stringPreferencesKey("title.overrides")

    private val json = Json { ignoreUnknownKeys = true }

    fun readDefaults(prefs: Preferences): XrViewSettings {
        val d = XrViewSettings.DEFAULT
        return XrViewSettings(
            screenWidthM = prefs[KEY_WIDTH] ?: d.screenWidthM,
            distanceM = prefs[KEY_DISTANCE] ?: d.distanceM,
            curvature = prefs[KEY_CURVATURE] ?: d.curvature,
            tiltDeg = prefs[KEY_TILT] ?: d.tiltDeg,
            heightM = prefs[KEY_HEIGHT] ?: d.heightM,
            stereoMode = XrStereoMode.parse(prefs[KEY_STEREO_MODE]) ?: d.stereoMode,
            swapEyes = prefs[KEY_SWAP_EYES] ?: d.swapEyes,
            subtitleDepthM = prefs[KEY_SUBTITLE_DEPTH] ?: d.subtitleDepthM,
            environment = XrEnvironmentMode.parse(prefs[KEY_ENVIRONMENT]) ?: d.environment,
            depth3d = prefs[KEY_DEPTH3D] ?: d.depth3d,
            depth3dModel = XrDepthModel.parse(prefs[KEY_DEPTH3D_MODEL]) ?: d.depth3dModel,
            depth3dRuntime = DepthRuntime.entries.firstOrNull { it.name == prefs[KEY_DEPTH3D_RUNTIME] } ?: d.depth3dRuntime,
            depth3dStrength = prefs[KEY_DEPTH3D_STRENGTH]
                ?: prefs[KEY_DEPTH3D_STRENGTH_PCT]?.let(DepthStrength::fromPercent) ?: d.depth3dStrength,
            filmDepthStrength = prefs[KEY_FILM_DEPTH_STRENGTH] ?: d.filmDepthStrength,
            sharpness = prefs[KEY_SHARPNESS] ?: d.sharpness,
            deviceStats = prefs[KEY_DEVICE_STATS] ?: d.deviceStats,
            glow = XrGlowMode.parse(prefs[KEY_GLOW]) ?: d.glow,
            glowBrightnessPct = prefs[KEY_GLOW_BRIGHTNESS] ?: d.glowBrightnessPct,
        ).clamped()
    }

    /** Writes every field (clamped), so a read gives back exactly what the menu showed. */
    fun writeDefaults(prefs: MutablePreferences, settings: XrViewSettings) {
        val s = settings.clamped()
        prefs[KEY_VERSION] = VERSION
        prefs[KEY_WIDTH] = s.screenWidthM
        prefs[KEY_DISTANCE] = s.distanceM
        prefs[KEY_CURVATURE] = s.curvature
        prefs[KEY_TILT] = s.tiltDeg
        prefs[KEY_HEIGHT] = s.heightM
        prefs[KEY_STEREO_MODE] = s.stereoMode.name
        prefs[KEY_SWAP_EYES] = s.swapEyes
        prefs[KEY_SUBTITLE_DEPTH] = s.subtitleDepthM
        prefs[KEY_ENVIRONMENT] = s.environment.name
        prefs[KEY_DEPTH3D] = s.depth3d
        prefs[KEY_DEPTH3D_MODEL] = s.depth3dModel.name
        prefs[KEY_DEPTH3D_RUNTIME] = s.depth3dRuntime.name
        prefs[KEY_DEPTH3D_STRENGTH] = s.depth3dStrength
        prefs.remove(KEY_DEPTH3D_STRENGTH_PCT)
        prefs[KEY_FILM_DEPTH_STRENGTH] = s.filmDepthStrength
        prefs[KEY_SHARPNESS] = s.sharpness
        prefs[KEY_DEVICE_STATS] = s.deviceStats
        prefs[KEY_GLOW] = s.glow.name
        prefs[KEY_GLOW_BRIGHTNESS] = s.glowBrightnessPct
    }

    fun readTitleOverride(prefs: Preferences, key: String): XrTitleOverride =
        readTitleOverrides(prefs)[key]?.override ?: XrTitleOverride.NONE

    /** Empty [override] removes the entry. */
    fun writeTitleOverride(prefs: MutablePreferences, key: String, override: XrTitleOverride, nowMs: Long) {
        val entries = readTitleOverrides(prefs).toMutableMap()
        if (override.isEmpty) entries.remove(key) else entries[key] = StoredTitleOverride(override, nowMs)
        val kept = if (entries.size <= MAX_TITLE_OVERRIDES) entries
        else entries.entries.sortedByDescending { it.value.setAtMs }.take(MAX_TITLE_OVERRIDES).associate { it.key to it.value }
        if (kept.isEmpty()) {
            prefs.remove(KEY_TITLE_OVERRIDES)
            return
        }
        prefs[KEY_TITLE_OVERRIDES] = buildJsonObject {
            kept.forEach { (k, v) ->
                put(k, buildJsonObject {
                    v.override.stereoMode?.let { put("s", it.name) }
                    v.override.swapEyes?.let { put("w", it) }
                    v.override.projection?.let { put("p", it.name) }  // P5.1; absent in older stores
                    put("t", v.setAtMs)
                })
            }
        }.toString()
    }

    data class StoredTitleOverride(val override: XrTitleOverride, val setAtMs: Long)

    /** A broken JSON value reads as no overrides (the next write replaces it). */
    fun readTitleOverrides(prefs: Preferences): Map<String, StoredTitleOverride> {
        val raw = prefs[KEY_TITLE_OVERRIDES] ?: return emptyMap()
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, StoredTitleOverride>()
        for ((k, v) in root) {
            val obj = runCatching { v.jsonObject }.getOrNull() ?: continue
            val mode = obj["s"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }?.let(XrStereoMode::parse)
            val swap = obj["w"]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
            val t = obj["t"]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() } ?: 0L
            val projection = obj["p"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }?.let(XrProjectionMode::parse)
            val o = XrTitleOverride(mode, swap, projection)
            if (!o.isEmpty) out[k] = StoredTitleOverride(o, t)
        }
        return out
    }
}
