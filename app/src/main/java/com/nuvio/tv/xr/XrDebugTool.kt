package com.nuvio.tv.xr

import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.DrawerItem
import com.nuvio.tv.R

/**
 * TEMPORARY (PM.3, remove before release; delete this file, the H26 lines and the `xr_nav_debug_tool` string).
 *
 * Hook H26 (notes:UPSTREAM_HOOKS): a "Debug Tool" entry in the main sidebar that opens the xrDebug-only
 * XR Test Library. The activity only exists in the xrDebug variant, so the entry is shown only when the xr build can
 * resolve it; every other flavor/variant gets an empty list and ignores the route.
 */
object XrDebugTool {
    const val ROUTE = "xr_debug_tool"
    private const val ACTIVITY = "com.nuvio.tv.xr.debug.XrTestLibraryActivity"

    private fun intent(context: Context): Intent =
        Intent().setClassName(context.packageName, ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun available(context: Context): Boolean =
        BuildConfig.IS_XR_BUILD && runCatching { intent(context).resolveActivity(context.packageManager) != null }.getOrDefault(false)

    /** Extra sidebar items: empty unless the xr debug build holds the Test Library. */
    @JvmStatic
    fun drawerItems(context: Context): List<DrawerItem> =
        if (available(context)) {
            listOf(DrawerItem(route = ROUTE, label = context.getString(R.string.xr_nav_debug_tool), icon = Icons.Default.BugReport))
        } else {
            emptyList()
        }

    /** True when [route] is the debug route and the Test Library was started (the caller then skips navigation). */
    @JvmStatic
    fun open(context: Context, route: String): Boolean {
        if (route != ROUTE) return false
        if (available(context)) runCatching { context.startActivity(intent(context)) }
        return true
    }
}
