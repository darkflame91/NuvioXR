@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.xr

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * NuvioXR hooks H71, H72 and H78: who maintains the VR build, and that support goes to the Nuvio team only.
 *
 * H71 (`SupportersContributorsScreen`, notes:UPSTREAM_HOOKS): one line above upstream's list of contributors. It stands above the list, not in it: a line that takes no focus would stay scrolled away
 * when the D-pad goes back up to the first card. Outside the xr build there is no line and no space for it.
 */
internal object XrMaintainer {
    const val TEXT = "The XR port is maintained by darkflame91."

    const val SUPPORT = "Your support goes to the Nuvio team. None of it goes to NuvioXR."

    const val PORT = "Unofficial XR port by darkflame91"

    /** A row under [AboutLine]: the debug build's way to the Test Library (`xrDebug`, never set in releases). */
    var debugRow: (@Composable () -> Unit)? = null

    val height: Dp get() = if (XrFeaturePolicy.isXr) 40.dp else 0.dp

    /** H72: under upstream's text about its membership (`SupporterMembershipPanel`). */
    @Composable
    fun SupportNote(color: Color) {
        if (!XrFeaturePolicy.isXr) return
        Text(SUPPORT, Modifier.padding(top = 14.dp), color, style = MaterialTheme.typography.bodyMedium)
    }

    /** H78: under upstream's "Made with" line (`AboutScreen`, also the settings' About section), in its style. */
    @Composable
    fun AboutLine() {
        if (!XrFeaturePolicy.isXr) return
        Text(
            text = PORT,
            style = MaterialTheme.typography.labelSmall,
            color = NuvioTheme.colors.TextSecondary,
            textAlign = TextAlign.Center,
        )
        debugRow?.invoke()
    }

    @Composable
    fun Line() {
        if (!XrFeaturePolicy.isXr) return
        Text(
            text = TEXT,
            style = MaterialTheme.typography.bodyMedium,
            color = NuvioTheme.colors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().height(height).padding(horizontal = 20.dp).wrapContentHeight(),
        )
    }
}
