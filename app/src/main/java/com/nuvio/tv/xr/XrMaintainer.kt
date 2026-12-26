@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.xr

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * NuvioXR hook H71 (`SupportersContributorsScreen`, notes:UPSTREAM_HOOKS): who maintains the VR build, in one line above
 * upstream's list of contributors. It stands above the list, not in it: a line that takes no focus would stay scrolled away
 * when the D-pad goes back up to the first card. Outside the xr build there is no line and no space for it.
 */
internal object XrMaintainer {
    const val TEXT = "The XR port is maintained by darkflame91."

    val height: Dp get() = if (XrFeaturePolicy.isXr) 40.dp else 0.dp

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
