package com.nuvio.tv.xr.input

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.nuvio.tv.xr.pointer.XrWindowInputLog
import com.nuvio.xr.runtime.XrLog

/** P6.6: sends the 2D window's button log to [XrLog] (logcat and `nuvioxr.log`) at process start. Never exported. */
class XrWindowInputLogInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        XrWindowInputLog.sink = { XrLog.i("window2d", it) }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
