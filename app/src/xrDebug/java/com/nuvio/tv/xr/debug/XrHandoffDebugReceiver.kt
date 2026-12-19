package com.nuvio.tv.xr.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.theater.TheaterStereoOverride
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking

/**
 * Debug builds only (P2.6b device check): drives the VR ↔ window handoff the way the VR/window toggle does, so an
 * unattended run can switch without a person in the headset:
 * `adb shell am broadcast -n com.nuvio.xr.debug/com.nuvio.tv.xr.debug.XrHandoffDebugReceiver --es to vr|window`.
 *
 * P3.1: `--es stereo <layout> [--ez swap true]` forces the theater's frame-packed layout ([TheaterStereoOverride]):
 * `<layout>` = a catalog name (`SBS_HALF`, `SBS_FULL`, `TB_HALF`, `TB_FULL`, `MONO`) or a token (`hsbs`, `fsbs`, `htb`,
 * `ftb`, `mono`); `swap` = RL / BT order; `auto` clears the override. Applies at once to a running theater and to later
 * ones; can be combined with `to`. Runs on the main thread, like the toggle.
 */
class XrHandoffDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra("stereo")?.let { value ->
            val swap = intent.getBooleanExtra("swap", false)
            val layout = if (value.trim().equals("auto", ignoreCase = true)) {
                null
            } else {
                StereoPacking.parse(value)?.let { StereoLayout(it, swap) }
            }
            if (layout != null || value.trim().equals("auto", ignoreCase = true)) {
                TheaterStereoOverride.set(layout)
                Log.i("NuvioXR", "handoff debug stereo override=${layout?.packing ?: "none"} swap=${layout?.swapEyes ?: false}")
            } else {
                Log.w("NuvioXR", "handoff debug stereo: unknown layout '$value'")
            }
        }
        val to = intent.getStringExtra("to") ?: return
        val accepted = when (to) {
            "vr" -> PlayerSessionBroker.requestImmersive(context)
            "window" -> PlayerSessionBroker.requestWindow()
            else -> false
        }
        Log.i("NuvioXR", "handoff debug request to=$to accepted=$accepted state=${PlayerSessionBroker.state}")
    }
}
