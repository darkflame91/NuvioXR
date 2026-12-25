@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.xr

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * NuvioXR hook H66 (`LicensesAttributionsScreen`, notes:UPSTREAM_HOOKS): the open-source work and models of the VR
 * build, shown as the last section of the screen. The text is `xr-licenses/NOTICE-NUVIOXR.md`, the same file as in the
 * source repository (`app/xr.gradle` packs it into the xr assets). Outside the xr build nothing is composed.
 */
internal object XrLicences {
    /** Asset name of the notice file. */
    const val ASSET = "NOTICE-NUVIOXR.md"

    @Composable
    fun Section() {
        if (!XrFeaturePolicy.isXr) return
        val context = LocalContext.current
        val blocks by produceState(emptyList<XrNoticeText.Block>(), context) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    context.assets.open(ASSET).bufferedReader().use { XrNoticeText.blocks(it.readText()) }
                }.getOrDefault(emptyList())
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.xr_licences_title),
                style = MaterialTheme.typography.labelMedium,
                color = NuvioTheme.colors.TextSecondary,
                fontWeight = FontWeight.Bold
            )
            blocks.forEach { block ->
                // The file's own title is left out: the section has one.
                when (block.level) {
                    0 -> TextCard(block.text)
                    1 -> Unit
                    else -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.titleMedium,
                        color = NuvioTheme.colors.TextPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }

    /** Focusable so that a D-pad can scroll through the text; select or click opens the block's first link. */
    @Composable
    private fun TextCard(text: String) {
        val context = LocalContext.current
        val shape = RoundedCornerShape(12.dp)
        Card(
            onClick = {
                val url = XrNoticeText.firstUrl(text) ?: return@Card
                // A device without a browser has nothing to open the link with.
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.colors(
                containerColor = NuvioTheme.colors.Background,
                focusedContainerColor = NuvioTheme.colors.Background
            ),
            border = CardDefaults.border(
                focusedBorder = Border(
                    border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                    shape = shape
                )
            ),
            shape = CardDefaults.shape(shape),
            scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextSecondary,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)
            )
        }
    }
}
