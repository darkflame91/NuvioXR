package com.nuvio.tv.xr.theater

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.UvRect
import com.nuvio.xr.runtime.math.Vec3
import com.nuvio.xr.runtime.panel.PanelLayout
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * P5.2 (D90): where the controls panel floats in front of VR video: turned to [yawDeg] (+ = left), around the viewer's
 * [eye]. The bar is the bottom of the panel, about 17 to 30 degrees below the horizon, so the middle of the picture stays
 * free; menus and pages use the whole panel, whose top edge is about level with the eyes.
 */
internal data class VrPanelPlace(val yawDeg: Float = 0f, val eye: Vec3 = Vec3.ZERO) {
    val surface: RigSurface
        get() = rig(yawDeg).surface(UvRect.FULL).let { it.copy(pose = it.pose.copy(position = it.pose.position + eye)) }

    companion object {
        const val DISTANCE_M = 2f
        const val WIDTH_M = 1.9f
        const val TILT_DEG = -15f

        fun rig(yawDeg: Float) = ScreenRig(ScreenRigSettings(distanceM = DISTANCE_M, widthM = WIDTH_M, heightM = 0f,
            tiltDeg = TILT_DEG, yawDeg = yawDeg, curvature = 0.5f))

        /**
         * The direction the viewer faces, without pitch and roll, or null for a pose that has none. Looking up or down the
         * top of the head takes over from the gaze (it points backwards or forwards then), so the heading neither jumps
         * nor flips at the vertical.
         */
        fun headingDeg(head: Pose): Float? {
            val f = head.transformDirection(Vec3.FORWARD)
            val up = head.transformDirection(Vec3(0f, 1f, 0f))
            val k = f.y * f.y * f.y
            val x = f.x - up.x * k
            val z = f.z - up.z * k
            val length = sqrt(x * x + z * z)
            if (!length.isFinite() || length < 0.05f) return null
            return Math.toDegrees(atan2(-x, -z).toDouble()).toFloat()
        }

        /** Smallest turn between two directions, 0..180. */
        fun angleBetween(aDeg: Float, bDeg: Float): Float = abs(ScreenRigSettings.wrapDegrees(aDeg - bDeg))
    }
}

/**
 * P5.2 (D90): decides when the panel moves. It is placed when something shows after nothing did ([onShown]) and stays put
 * then, except when the viewer has turned away from it ([update]). Pure, main thread.
 */
internal class VrPanelPlacer {
    var place = VrPanelPlace()
        private set
    private var awaySinceMs: Long? = null

    /** Puts the panel where [head] looks; without a heading [fallbackYawDeg], else the last direction. */
    fun placeAt(head: Pose?, fallbackYawDeg: Float? = null) {
        awaySinceMs = null
        val yaw = head?.let(VrPanelPlace::headingDeg) ?: fallbackYawDeg ?: place.yawDeg
        val eye = head?.position?.takeIf { it.length().isFinite() } ?: place.eye
        place = VrPanelPlace(ScreenRigSettings.wrapDegrees(yaw), eye)
    }

    /**
     * The panel starts to show ([alreadyVisible] = false), or the bar follows something else on the panel (a closed menu, the
     * loading spinner): then it moves only if that was well off the view. True when it was placed.
     */
    fun onShown(head: Pose?, alreadyVisible: Boolean): Boolean {
        if (alreadyVisible && (offDeg(head) ?: 0f) <= KEEP_DEG) return false
        placeAt(head)
        return true
    }

    /**
     * While the panel shows: true when it was placed anew because the viewer has looked more than [AWAY_DEG] away from it
     * for [AWAY_MS] without coming back within [BACK_DEG]. Never while [held] (a press or seek drag).
     */
    fun update(head: Pose?, held: Boolean, nowMs: Long): Boolean {
        val off = offDeg(head) ?: return false
        if (off < BACK_DEG) awaySinceMs = null
        val since = awaySinceMs ?: if (off > AWAY_DEG) nowMs.also { awaySinceMs = it } else return false
        if (held || nowMs - since < AWAY_MS) return false
        placeAt(head)
        return true
    }

    private fun offDeg(head: Pose?): Float? =
        head?.let(VrPanelPlace::headingDeg)?.let { VrPanelPlace.angleBetween(it, place.yawDeg) }

    companion object {
        const val AWAY_DEG = 55f
        const val BACK_DEG = 45f
        const val AWAY_MS = 600L
        const val KEEP_DEG = 20f
        /** How often the theater calls [update] while the panel shows. */
        const val CHECK_MS = 100L
    }
}

/**
 * P5.2: in front of VR video ([on]) the panel is laid out as on a TV ([PanelLayout.DEFAULT_HEIGHT_DP] high) whatever the size
 * of the 2D window, which otherwise sets it: with a large window the buttons and times would be half as big. Off: no change.
 */
@Composable
internal fun VrPanelScale(on: Boolean, layout: PanelLayout, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val scale = layout.heightPx / PanelLayout.DEFAULT_HEIGHT_DP.toFloat()
    CompositionLocalProvider(
        LocalDensity provides if (on) Density(scale, density.fontScale) else density,
        LocalConfiguration provides if (on) Configuration(configuration).apply {
            screenHeightDp = PanelLayout.DEFAULT_HEIGHT_DP
            screenWidthDp = (layout.widthPx / scale).toInt()
            densityDpi = (scale * 160f).toInt()
        } else configuration,
        content = content,
    )
}
