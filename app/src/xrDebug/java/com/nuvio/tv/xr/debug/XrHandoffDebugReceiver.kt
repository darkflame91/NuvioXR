package com.nuvio.tv.xr.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrHmdMenu
import com.nuvio.tv.xr.theater.TheaterStereoOverride
import com.nuvio.tv.xr.view.TheaterViewSettings
import com.nuvio.tv.xr.view.XrViewMenuActions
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
 *
 * P3.3b (HMD menu, same code paths as its buttons): `--es menu open|close|toggle` = the HMD button / BACK
 * ([XrHmdMenu]); `--es view "<key>=<value>[,…]"` = the menu rows and actions on the live theater
 * ([XrViewMenuActions.runCommands]: `size|distance|curve|tilt|height|subdepth=+|-|<number>`,
 * `stereo=+|-|auto|mono|hsbs|…`, `swap=on|off|toggle`, `recenter`, `reset`, `default`, `factory`; separate commands with `,`, which the parser accepts with `;`; use `,` because `adb shell` splits on `;`). Logged as `[view] debug …`.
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
        intent.getStringExtra("menu")?.let { value ->
            when (value.trim().lowercase()) {
                "open" -> XrHmdMenu.open()
                "close" -> XrHmdMenu.close()
                "toggle" -> XrHmdMenu.toggle()
                else -> Log.w("NuvioXR", "[view] debug menu: unknown '$value'")
            }
            Log.i("NuvioXR", "[view] debug menu=$value open=${XrHmdMenu.isOpen}")
        }
        intent.getStringExtra("view")?.let { value ->
            val settings = TheaterViewSettings.current
            if (settings == null) {
                Log.w("NuvioXR", "[view] debug view: no theater")
            } else {
                XrViewMenuActions.runCommands(settings, value).forEach { Log.i("NuvioXR", "[view] debug $it") }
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
