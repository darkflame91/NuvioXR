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

    /** Back to the 2D window: a screen that shrinks into the corner. */
    val Window: ImageVector by lazy {
        icon("Window", "M21 10V6.5A2 2 0 0 0 19 4.5H5A2 2 0 0 0 3 6.5V17.5A2 2 0 0 0 5 19.5H9",
            "M13.5 13H20.5A1.5 1.5 0 0 1 22 14.5V19A1.5 1.5 0 0 1 20.5 20.5H13.5A1.5 1.5 0 0 1 12 19V14.5A1.5 1.5 0 0 1 13.5 13Z")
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
