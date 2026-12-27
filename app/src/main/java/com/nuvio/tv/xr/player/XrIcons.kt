package com.nuvio.tv.xr.player

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * P6.8c (D121): our own drawings for the player's buttons, on the grid (24) and with the line (2, round) of upstream's
 * `ic_player_*`. The other candidates and the preview: notes:previews/controls.
 */
internal object XrIcons {
    /** Into the theater: a curved screen with an audience. */
    val Theater: ImageVector by lazy {
        icon("Theater", "M2.5 4.5Q12 7 21.5 4.5V15Q12 12.5 2.5 15Z", dot(6f, 19.5f, 1.6f) + dot(12f, 18.5f, 1.6f) + dot(18f, 19.5f, 1.6f))
    }

    /** Back to the 2D window: an app window. */
    val Window: ImageVector by lazy {
        icon("Window",
            "M5 4.5H19A2 2 0 0 1 21 6.5V17.5A2 2 0 0 1 19 19.5H5A2 2 0 0 1 3 17.5V6.5A2 2 0 0 1 5 4.5ZM3 9H21",
            dot(6.2f, 6.8f, 0.8f) + dot(9f, 6.8f, 0.8f))
    }

    /** Stops the film and leaves the player: out of the door. */
    val Exit: ImageVector by lazy {
        icon("Exit", "M10 4H6A2 2 0 0 0 4 6V18A2 2 0 0 0 6 20H10M10 12H20.5M16.5 8L20.5 12L16.5 16")
    }

    private fun dot(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0Z"

    private fun icon(name: String, lines: String, filled: String? = null): ImageVector =
        ImageVector.Builder("Xr$name", 24.dp, 24.dp, 24f, 24f).apply {
            addPath(addPathNodes(lines), stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            if (filled != null) addPath(addPathNodes(filled), fill = SolidColor(Color.Black))
        }.build()
}
