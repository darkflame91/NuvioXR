package com.nuvio.tv.xr.env

import android.content.res.AssetManager
import com.nuvio.tv.xr.view.XrEnvironmentMode

/** Why the chosen surroundings are not the ones shown; the menu's row has a text for each. */
enum class EnvironmentProblem { VR_VIDEO, FAILED, TOO_SLOW }

/**
 * P7.1 (D98): the surroundings this APK can show. A scene counts once `assets/env/<folder>/scene.json` exists, so an
 * unfinished one is never offered; the test room's files are only in debug builds.
 */
object EnvironmentCatalog {
    const val MARKER = "scene.json"

    /** Menu order. [hasScene]: whether a scene folder is complete. */
    fun offered(hasScene: (folder: String) -> Boolean): List<XrEnvironmentMode> = XrEnvironmentMode.entries.filter { mode ->
        val spec = EnvironmentSpec.of(mode)
        spec == null || hasScene(spec.folder)
    }

    fun offered(assets: AssetManager): List<XrEnvironmentMode> =
        offered { folder -> runCatching { assets.list("env/$folder")?.contains(MARKER) == true }.getOrDefault(false) }
}
