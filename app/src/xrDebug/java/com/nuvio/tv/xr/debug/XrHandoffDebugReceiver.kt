package com.nuvio.tv.xr.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.nuvio.tv.xr.player.PlayerSessionBroker

/**
 * Debug builds only (P2.6b device check): drives the VR ↔ window handoff the way the VR/window toggle does, so an
 * unattended run can switch without a person in the headset:
 * `adb shell am broadcast -n com.nuvio.xr.debug/com.nuvio.tv.xr.debug.XrHandoffDebugReceiver --es to vr|window`.
 * Runs on the main thread, like the toggle.
 */
class XrHandoffDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val to = intent.getStringExtra("to")
        val accepted = when (to) {
            "vr" -> PlayerSessionBroker.requestImmersive(context)
            "window" -> PlayerSessionBroker.requestWindow()
            else -> false
        }
        Log.i("NuvioXR", "handoff debug request to=$to accepted=$accepted state=${PlayerSessionBroker.state}")
    }
}
