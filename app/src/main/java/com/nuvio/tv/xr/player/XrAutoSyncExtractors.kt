// NuvioXR hook H25 (notes:UPSTREAM_HOOKS). Fork-owned file in upstream's player package on purpose: upstream's
// only call site resolves here without an import and stays exactly as upstream wrote it.
package com.nuvio.tv.ui.screens.player

import androidx.media3.extractor.ExtractorsFactory
import com.nuvio.tv.xr.player.XrMediaHooks

/**
 * Upstream's AutoSync wrapper (renamed to [upstreamAutoSyncExtractorsFactory]), then [XrMediaHooks.wrapExtractors],
 * which must be the last wrapper of the chain. Outside the xr build the second step returns its argument.
 */
internal fun PlayerRuntimeController.autoSyncExtractorsFactory(
    delegate: ExtractorsFactory,
    url: String,
    headers: Map<String, String>,
): ExtractorsFactory =
    XrMediaHooks.wrapExtractors(upstreamAutoSyncExtractorsFactory(delegate, url, headers))
