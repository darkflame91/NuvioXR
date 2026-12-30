package com.nuvio.tv.xr.disc

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.R
import com.nuvio.tv.xr.av1.Av1Renderer
import com.nuvio.tv.xr.player.UndecodableVideoRenderer
import com.nuvio.tv.xr.player.XrDiscHooks
import com.nuvio.tv.xr.player.XrVideoRenderer

/** Registers disc images with hooks H35 to H37, software AV1 and the text for videos without a decoder, at process start. xr manifest only; never exported. */
@UnstableApi
class XrDiscHooksInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        val context = context?.applicationContext ?: context ?: return false
        XrDiscHooks.images = XrDisc(context)
        UndecodableVideoRenderer.message = { name ->
            if (name == null) context.getString(R.string.xr_error_no_decoder) else context.getString(R.string.xr_error_no_decoder_for, name)
        }
        XrVideoRenderer.softwareAv1 = XrVideoRenderer.SoftwareAv1 { platform, handler, listener, joiningMs ->
            Av1Renderer(context, platform, handler, listener, joiningMs)
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
