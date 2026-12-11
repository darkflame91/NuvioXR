package com.nuvio.tv.xr.debug

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Toast

/**
 * Debug-only, exported, no UI. Opens the stock player on a raw URL via MainActivity (hook H10), then finishes.
 *
 * ```
 * adb shell am start -n com.nuvio.xr.debug/com.nuvio.tv.xr.debug.XrTestLaunchActivity \
 *   --es url http://127.0.0.1:8765/2d/ref_1080p_h264_sdr_30fps.mp4 --es title "ref 1080p" [--es mode 2d|immersive] \
 *   [--es engine exo|mpv|auto] [--es layout ...] [--es projection ...] [--es headers "Name: Value|Name2: Value2"] [--es startMs 0]
 * ```
 */
class XrTestLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val extras = intent?.extras?.let { b -> b.keySet().associateWith { k -> @Suppress("DEPRECATION") b.get(k) } }.orEmpty()
        when (val parsed = parseXrLaunchExtras(extras)) {
            is XrLaunchParseResult.Valid -> launchXrPlayback(this, parsed.request, parsed.warnings)
            is XrLaunchParseResult.Invalid -> {
                Log.e(XR_TAG, "Test launch rejected: ${parsed.reason}")
                Toast.makeText(this, "XR test launch: ${parsed.reason}", Toast.LENGTH_LONG).show()
            }
        }
        finish()
    }
}
