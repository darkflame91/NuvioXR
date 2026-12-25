package com.nuvio.tv.xr.env

import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.UvRect
import kotlin.math.max

/**
 * P7.1 (D98): the fixed screen of one scene. The viewer always sits in one place, so the screen is described from there:
 * its centre is [centerYM] above eye level and [distanceM] straight ahead, upright. The film is fitted by its aspect
 * ratio into [maxWidthM] x [maxHeightM] (constant height for wide films needs an area as wide as they are, as in a
 * cinema). Pure; JVM-tested. The scene's own model must leave that area free; see notes:ENVIRONMENTS section 3.
 *
 * Controls, subtitles, stats and the pointer use a 16:9 rig ([rig]) that just contains the area, so nothing about them
 * differs from the free-standing screen.
 */
data class EnvironmentSpec(
    /** Folder in assets/env/; the native side picks the scene by it. */
    val folder: String,
    val centerYM: Float,
    val distanceM: Float,
    /** Along the surface when curved. */
    val maxWidthM: Float,
    val maxHeightM: Float,
    /** As [ScreenRigSettings.curvature]: distance / radius, 0 = flat. */
    val curvature: Float = 0f,
    val lights: HouseLightsTiming = HouseLightsTiming(),
) {
    /** The screen rig: the smallest 16:9 rectangle around the screen area. [yawDeg]: the last recenter. */
    fun rig(yawDeg: Float): ScreenRigSettings = ScreenRigSettings(
        distanceM = distanceM,
        widthM = max(maxWidthM, maxHeightM * ScreenRigSettings.DEFAULT.aspect),
        heightM = centerYM,
        yawDeg = yawDeg,
        curvature = curvature,
    ).clamped()

    /** Where a film of [aspect] (width / height) lies on [rig], in the rig's UV. Unknown aspect: the whole area. */
    fun filmRect(aspect: Float): UvRect {
        val area = maxWidthM / maxHeightM
        val inArea = ScreenRig.fitContent(aspect, area)
        val rig = rig(0f)
        val w = inArea.width * maxWidthM / rig.widthM
        val h = inArea.height * maxHeightM / rig.screenHeightM
        return UvRect((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
    }

    companion object {
        /** null = no scene (black void, passthrough): the user's own screen settings count. */
        fun of(mode: XrEnvironmentMode): EnvironmentSpec? = when (mode) {
            XrEnvironmentMode.BLACK, XrEnvironmentMode.PASSTHROUGH -> null
            // P7.5: printed by xr-scripts/rooms/grand_pack.py; the hall and these numbers change together with its --scale (0.75) and --screen-deg (70).
            XrEnvironmentMode.GRAND_THEATER -> EnvironmentSpec("grand_theater", centerYM = 1.4025f, distanceM = 11.25f, maxWidthM = 15.75f, maxHeightM = 8.3408f, curvature = 0.3f)
            // P7.6: equal to xr-scripts/rooms/home_model.py (SCREEN_...) and home_pack.py.
            XrEnvironmentMode.HOME_THEATER -> EnvironmentSpec("home_theater", centerYM = 0.32f, distanceM = 3.6f, maxWidthM = 3.8f, maxHeightM = 2.1375f)
            // P7.3: equal to env/camp_layout.h (kScreen...), which places the cloth and its frame.
            XrEnvironmentMode.CAMP -> EnvironmentSpec("camp", centerYM = 0.825f, distanceM = 7f, maxWidthM = 7.2f, maxHeightM = 4.05f)
            XrEnvironmentMode.TEST_ROOM -> EnvironmentSpec("testroom", centerYM = 0.15f, distanceM = 3.6f, maxWidthM = 3.4f, maxHeightM = 1.92f)
        }
    }
}
