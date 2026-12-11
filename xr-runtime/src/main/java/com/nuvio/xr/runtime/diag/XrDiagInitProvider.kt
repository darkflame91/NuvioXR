package com.nuvio.xr.runtime.diag

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.nuvio.xr.runtime.XrDiag

/**
 * Starts [XrDiag] at process start (before Application.onCreate) without touching upstream code: declared in
 * xr-runtime's manifest, so only the xr flavor (the only one depending on :xr-runtime) gets it. Not exported,
 * serves no data.
 */
class XrDiagInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { runCatching { XrDiag.init(it) } }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
