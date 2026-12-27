package com.nuvio.tv.xr.debug

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.xr.DebugLaunchRequests
import com.nuvio.tv.xr.DebugPlayerLaunch
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrHmdMenu
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.tv.xr.player.XrStartMode
import com.nuvio.tv.xr.theater.DepthPerfOverride
import com.nuvio.tv.xr.theater.TheaterPointerOverride
import com.nuvio.tv.xr.theater.TheaterStereoOverride
import com.nuvio.tv.xr.view.TheaterViewSettings
import com.nuvio.tv.xr.view.XrViewMenuActions
import com.nuvio.xr.runtime.XrMissing
import com.nuvio.xr.runtime.depth.DepthRuntimeCheck
import com.nuvio.xr.runtime.depth.DepthTuning
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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
 *
 * HF11 (subtitles, same events as the player's subtitle menu, so an unattended run needs no addon account): `--es sub
 * <url> [--es subLang en]` = pick that file as an addon subtitle; `--ei subTrack <index>` = embedded track (-1 = off);
 * `--ez subMenu true|false` = open / close the subtitle menu; `--ez subStyled true|false` = a subtitle background
 * colour (forces upstream's styled renderer) / back to the colour before it. `--es playUrl <url>` = play in the window that
 * is already open, in the 2D player (`--ez asChosen true`: as the app starts any film, P2.13). Use it with the app started from its launcher icon (`launcher.AppIconDefault`), like a user: Quest
 * then stops that window behind the theater, which it does not do for one opened by `XrTestLaunchActivity`.
 *
 * `--es depthcheck RUNS` (BL52 b) = compares the processor's and the graphics chip's EdgePad ([DepthRuntimeCheck]).
 * `--es depth "threads=1..4,nice=0..19,cpus=0xf0,spin=0|1,duty=10..100,hz=1..30,early=0|1,oldedges=0|1"` (BL52) = how the
 * 2D to 3D worker runs ([DepthTuning]), at once and until the app ends; `default` = everything back.
 *
 * `--es cpuLevel sustained_low|sustained_high|boost|off|auto` = the CPU level asked for while 2D to 3D runs
 * ([DepthPerfOverride]; `off` = never raise it, `auto` = normal). Set it before switching 2D to 3D on for `off`.
 *
 * `--es missing "cylinder,passthrough,…"|none` (OH4) = the next theater believes this headset lacks these functions; names
 * in [XrMissing]. Send it before entering the theater; it lasts until the app's process ends.
 *
 * `--es startMode window|theater|none|show` (P2.13) = sets, forgets or logs the player films open in. `--es to` never changes it;
 * the buttons and B/Y (`--es press b`) do.
 *
 * `--es mem dump` = the graphics buffers this process holds, by size ([XrMemoryDump], BL33).
 *
 * HF16 (test like the user, who holds a controller): `--es laser on|away|hand|off` = a synthetic right controller pointing at
 * the screen / past it / a bare hand pointing at the screen (OH3) / none ([TheaterPointerOverride]). Every unattended theater run that judges the picture should
 * also run with `on`. P2.11: `--es aim <u>,<v>` = where on the panel it points (0..1 from the top left); `--es press
 * trigger|a|b|left|right|up|down` = a short press, through the theater's own input path. P5.2: `--es headYaw <deg>` = the
 * theater takes the head as turned by that much (+ = left, 0 = real) when it places the VR panel. `--es state …`, `--es nextUrl …`:
 * [XrPlayerStateDebug].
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
        intent.getStringExtra("cpuLevel")?.let { value ->  // before `view`, which may switch 2D to 3D on
            val known = DepthPerfOverride.set(value)
            Log.i("NuvioXR", "handoff debug cpuLevel=$value known=$known")
        }
        intent.getStringExtra("view")?.let { value ->
            val settings = TheaterViewSettings.current
            if (settings == null) {
                Log.w("NuvioXR", "[view] debug view: no theater")
            } else {
                XrViewMenuActions.runCommands(settings, value).forEach { Log.i("NuvioXR", "[view] debug $it") }
            }
        }
        intent.getStringExtra("depth")?.let { value ->  // BL52: `threads=3,nice=9,...` or `default`, see DepthTuning
            val tuning = DepthTuning.parse(value)
            if (tuning == null) Log.w("NuvioXR", "[depth3d] debug tuning: not understood '$value'")
            else {
                DepthTuning.current = tuning
                Log.i("NuvioXR", "[depth3d] debug tuning: $tuning")
            }
        }
        intent.getStringExtra("depthcheck")?.let { DepthRuntimeCheck.start(context.applicationContext, it) }  // BL52 b
        intent.getStringExtra("laser")?.let { value ->
            TheaterPointerOverride.mode = when (value.trim().lowercase()) {
                "on" -> TheaterPointerOverride.Mode.ON_SCREEN
                "away" -> TheaterPointerOverride.Mode.AWAY
                "hand" -> TheaterPointerOverride.Mode.HAND
                else -> null
            }
            Log.i("NuvioXR", "handoff debug laser=${TheaterPointerOverride.mode}")
        }
        intent.getStringExtra("missing")?.let { value ->  // OH4
            val names = XrMissing.parse(value)
            if (names != null) XrMissing.current = names
            Log.i("NuvioXR", "[missing] debug '$value' ${if (names == null) "not understood, still" else "from the next theater on:"} ${XrMissing.current}")
        }
        if (intent.getStringExtra("mem") != null) XrMemoryDump.log()
        intent.getStringExtra("state")?.let(XrPlayerStateDebug::set)  // P2.11
        intent.getStringExtra("aim")?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 2 }?.let { (u, v) ->
            TheaterPointerOverride.aimU = u
            TheaterPointerOverride.aimV = v
        }
        intent.getStringExtra("headYaw")?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }?.let {  // P5.2
            TheaterPointerOverride.headYawDeg = it
            Log.i("NuvioXR", "handoff debug headYaw=$it")
        }
        intent.getStringExtra("press")?.let { value ->
            runCatching { TheaterPointerOverride.press(TheaterPointerOverride.Press.valueOf(value.trim().uppercase())) }
                .onFailure { Log.w("NuvioXR", "handoff debug press: unknown '$value'") }
        }
        intent.getStringExtra("nextUrl")?.let(XrPlayerStateDebug::switchTo)
        handleSubtitles(intent)
        intent.getStringExtra("startMode")?.let { startMode(context.applicationContext, it.trim().uppercase()) }
        intent.getStringExtra("playUrl")?.let { url ->
            val plan = XrLaunchRequest(url = url, title = fileNameOf(url)).toPlan(SystemClock.elapsedRealtime())
            DebugLaunchRequests.submit(context, DebugPlayerLaunch(route = plan.route, window = topWindow(context),
                startMode = if (intent.getBooleanExtra("asChosen", false)) null else XrStartMode.Mode.WINDOW))
        }
        val to = intent.getStringExtra("to") ?: return
        val accepted = when (to) {
            "vr" -> PlayerSessionBroker.requestImmersive(context)
            "window" -> PlayerSessionBroker.requestWindow()
            else -> false
        }
        Log.i("NuvioXR", "handoff debug request to=$to accepted=$accepted state=${PlayerSessionBroker.state}")
    }

    private fun startMode(context: Context, value: String) {
        val store = XrStartMode.store(context)
        val done = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            when (value) {
                "NONE" -> store.set(null)
                "WINDOW", "THEATER" -> store.set(XrStartMode.Mode.valueOf(value))
            }
            Log.i("NuvioXR", "start mode debug: stored=${store.get() ?: "never chosen"}")
            done.finish()
        }
    }

    private fun handleSubtitles(intent: Intent) {
        val vm = XrPlayerControlsLink.current?.viewModel
        fun send(event: PlayerEvent, what: String) {
            vm?.onEvent(event)
            Log.i("NuvioXR", "[theater-subs] debug $what player=${vm != null}")
        }
        intent.getStringExtra("sub")?.let { url ->
            val lang = intent.getStringExtra("subLang") ?: "en"
            send(PlayerEvent.OnSelectAddonSubtitle(Subtitle("xr-debug-$url", url, lang, "XR debug", null)), "addon subtitle $url")
        }
        if (intent.hasExtra("subTrack")) {
            val index = intent.getIntExtra("subTrack", -1)
            send(if (index < 0) PlayerEvent.OnDisableSubtitles else PlayerEvent.OnSelectSubtitleTrack(index), "track $index")
        }
        if (intent.hasExtra("subMenu")) {
            val open = intent.getBooleanExtra("subMenu", true)
            send(if (open) PlayerEvent.OnShowSubtitleOverlay else PlayerEvent.OnDismissTransientOverlay, "menu $open")
        }
        if (intent.hasExtra("subStyled")) {
            val on = intent.getBooleanExtra("subStyled", true)
            val now = vm?.uiState?.value?.subtitleStyle?.backgroundColor
            if (on && now != null && backgroundBefore == null) backgroundBefore = now
            val color = if (on) STYLED_BACKGROUND else backgroundBefore
            if (color != null) send(PlayerEvent.OnSetSubtitleBackgroundColor(color), "styled $on")
            if (!on) backgroundBefore = null
        }
    }

    /** The activity class on top of the app's 2D window task. */
    private fun topWindow(context: Context): String? =
        context.getSystemService(ActivityManager::class.java).appTasks.mapNotNull { it.taskInfo?.topActivity?.className }
            .firstOrNull { it != XrPlayerControlsLink.IMMERSIVE_ACTIVITY }

    private companion object {
        const val STYLED_BACKGROUND = 0xC0204080.toInt()
        var backgroundBefore: Int? = null
    }
}
