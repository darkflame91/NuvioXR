package com.nuvio.tv.xr.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.xr.XrMaintainer
import com.nuvio.tv.xr.audio.SpatialAudioSink
import com.nuvio.tv.xr.player.XrMediaHooks

/** Switches of the debug build's test screen. One file for the whole app, not per profile; releases have none of it. */
internal object XrDebugSettings {
    private const val FILE = "xr_debug"
    private const val SPATIAL_SOUND = "spatial_sound"

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Sound fields (P5.4, D105) for the next player; off by default. */
    fun spatialSound(context: Context): Boolean = prefs(context).getBoolean(SPATIAL_SOUND, false)

    fun setSpatialSound(context: Context, on: Boolean) = prefs(context).edit().putBoolean(SPATIAL_SOUND, on).apply()
}

/** Under the About screen's XR line: opens the Test Library on top of the settings (same task), so Back returns there. */
@Composable
private fun TestLibraryRow() {
    val context = LocalContext.current
    SettingsActionRow(
        title = "XR Test Library (debug)",
        subtitle = "Test films from the Mac, spatial sound switch",
        trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        onClick = { context.startActivity(Intent(context, XrTestLibraryActivity::class.java)) },
    )
}

/** Registers the debug build's additions at process start (xrDebug manifest only). */
@UnstableApi
class XrDebugHooksInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: return true
        XrMaintainer.debugRow = { TestLibraryRow() }
        val spatial = SpatialAudioSink.factory(app)
        XrMediaHooks.audioSinkFactory = { builder, processors ->
            if (XrDebugSettings.spatialSound(app)) spatial(builder, processors) else null
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
