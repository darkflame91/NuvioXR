package com.nuvio.tv.xr.update

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import com.nuvio.tv.data.local.CachedInProgressItem
import com.nuvio.tv.data.local.CachedNextUpItem
import com.nuvio.tv.data.local.CachedPremiereEnrichment
import com.nuvio.xr.runtime.XrLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking

/**
 * Once after every install or update, before the app opens its stores, looks at the files whose content an earlier
 * version wrote with other field names (release builds up to 0.9 stored R8's short names; the keep rules in
 * proguard-rules-xr.pro prevent that).
 * - The rows of "Continue watching" kept from the last run (`cw_enrichment/`) are a cache: a file with an entry that
 *   lacks a field the class must have is deleted, because the home screen would crash on it. This also covers fields
 *   upstream adds later.
 * - Progress and watched marks still to be sent to the account (`watch_state_pending_mutations`) are user data: the two
 *   short names are translated.
 */
object XrStoredData {
    private const val COMPONENT = "storedData"
    private const val PREFS = "xr_stored_data"
    private const val CHECKED = "checked_install"
    private const val QUEUE = "watch_state_pending_mutations"

    private val gson = Gson()
    private val caches = mapOf(
        "nextup_" to object : TypeToken<List<CachedNextUpItem>>() {}.type,
        "inprogress_" to object : TypeToken<List<CachedInProgressItem>>() {}.type,
        "premieres_" to object : TypeToken<List<CachedPremiereEnrichment>>() {}.type,
    )

    fun checkAfterInstall(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val install = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        if (prefs.getLong(CHECKED, 0L) == install) return
        val dropped = dropUnreadableCaches(File(context.filesDir, "cw_enrichment"))
        val changed = translateQueues(File(context.filesDir, "datastore"))
        XrLog.i(COMPONENT, "checked after an install", "cachesDropped" to dropped, "queueEntriesChanged" to changed)
        prefs.edit().putLong(CHECKED, install).apply()
    }

    /** Returns the names of the deleted files. */
    internal fun dropUnreadableCaches(dir: File): List<String> = dir.listFiles().orEmpty().filter { file ->
        val type = caches.entries.firstOrNull { file.name.startsWith(it.key) && file.name.endsWith(".json") }?.value
        // A data class's hash code reads every field, so it fails where a field that must be there is null.
        type != null && runCatching { gson.fromJson<List<Any>?>(file.readText(), type).hashCode() }.isFailure && file.delete()
    }.map { it.name }

    /** Returns how many queued entries were translated, or dropped as unreadable (all profiles). */
    internal fun translateQueues(dir: File): Int = dir.listFiles().orEmpty()
        .filter { it.name.startsWith(QUEUE) && it.name.endsWith(".preferences_pb") && it.length() > 0L }
        .sumOf { file ->
            runCatching { translateQueue(file) }
                .onFailure { XrLog.w(COMPONENT, "queue not read", "file" to file.name, throwable = it) }
                .getOrDefault(0)
        }

    private fun translateQueue(file: File): Int = runBlocking {
        val stored = file.inputStream().use { PreferencesSerializer.readFrom(okio.Buffer().readFrom(it)) }.toMutablePreferences()
        var translated = 0
        for ((key, value) in listOf("progress_upserts" to "progress", "watched_upserts" to "item")) {
            val set = stringSetPreferencesKey(key)
            val entries = stored[set] ?: continue
            stored[set] = entries.mapNotNullTo(mutableSetOf()) { json ->
                val now = withFullNames(json, value)
                if (now != json) translated++
                now
            }
        }
        if (translated > 0) {
            val next = File(file.parentFile, "${file.name}.xr.tmp")
            val bytes = okio.Buffer().also { PreferencesSerializer.writeTo(stored, it) }.readByteArray()
            FileOutputStream(next).use {
                it.write(bytes)
                it.fd.sync()  // on disk before it replaces the old file and the .bak goes
            }
            if (!next.renameTo(file)) throw IOException("cannot replace ${file.name}")
            File(file.parentFile, "${file.name}.bak").delete()  // the store writes it anew
        }
        translated
    }

    /** `{"a":…,"b":…}` as `{"key":…,"<value>":…}`; one that has "key" stays as it is; null for anything else. */
    internal fun withFullNames(json: String, value: String): String? {
        val entry = runCatching { gson.fromJson(json, JsonObject::class.java) }.getOrNull() ?: return null
        if (entry.has("key")) return json  // full names; also when upstream renames the other field one day
        if (!entry.has("a") || !entry.has("b")) return null
        return JsonObject().apply {
            add("key", entry.get("a"))
            add(value, entry.get("b"))
        }.toString()
    }
}

/** Runs [XrStoredData] at process start: providers are created before the application's onCreate. Never exported. */
class XrStoredDataInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { app ->
            runCatching { XrStoredData.checkAfterInstall(app) }.onFailure { XrLog.w("storedData", "check failed", throwable = it) }
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
