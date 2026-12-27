package com.nuvio.tv.xr.debug

import android.content.ContentProvider
import android.content.ContentValues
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

/** Under the About screen's XR line: opens the Test Library on top of the settings (same task), so Back returns there. */
@Composable
private fun TestLibraryRow() {
    val context = LocalContext.current
    SettingsActionRow(
        title = "XR Test Library (debug)",
        subtitle = "Test films from the Mac",
        trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        onClick = { context.startActivity(Intent(context, XrTestLibraryActivity::class.java)) },
    )
}

/** Registers the debug build's additions at process start (xrDebug manifest only). */
@UnstableApi
class XrDebugHooksInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        XrMaintainer.debugRow = { TestLibraryRow() }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
