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
 * Debug builds only: drives the theater from adb (`adb shell am broadcast -n
 * com.nuvio.xr.debug/com.nuvio.tv.xr.debug.XrHandoffDebugReceiver …`) through the same code paths as the controller.
 * Runs on the main thread.
 * - `--es to vr|window`: the VR/window toggle. `--es startMode window|theater|none|show`: the player films open in.
 * - `--es stereo <layout>|auto [--ez swap true]`: forces the frame-packed layout ([TheaterStereoOverride]); a catalog
 *   name (`SBS_HALF`, …) or a token (`hsbs`, `fsbs`, `htb`, `ftb`, `mono`).
 * - `--es menu open|close|toggle`; `--es view "<key>=<value>[,…]"`: the menu's rows and actions
 *   ([XrViewMenuActions.runCommands]). Separate them with `,`: `adb shell` splits on `;`.
 * - `--es sub <url> [--es subLang en]`, `--ei subTrack <index>` (-1 = off), `--ez subMenu true|false`, `--ez subStyled
 *   true|false`: subtitles, with the same events as the player's menu.
 * - `--es playUrl <url> [--ez asChosen true]`: plays in the window that is already open. Start the app from its
 *   launcher icon first: Quest stops that window behind the theater, but not one opened by `XrTestLaunchActivity`.
 * - `--es depthcheck RUNS`: [DepthRuntimeCheck]. `--es depth "threads=…,nice=…,…"|default`: [DepthTuning]. `--es
 *   cpuLevel sustained_low|sustained_high|boost|off|auto`: [DepthPerfOverride]; set it before switching 2D to 3D on.
 * - `--es missing "cylinder,passthrough,…"|none`: the next theater believes this headset lacks these ([XrMissing]).
 * - `--es mem dump`: [XrMemoryDump]. `--es state …`, `--es nextUrl …`: [XrPlayerStateDebug].
 * - `--es laser on|away|hand|off`: a synthetic right controller ([TheaterPointerOverride]); `--es aim <u>,<v>`: where
 *   on the panel it points (0..1 from the top left); `--es press trigger|a|b|left|right|up|down`: a short press.
 * - `--es headYaw <deg>`: the head counts as turned by that much (+ = left, 0 = real) when the VR panel is placed.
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
        intent.getStringExtra("depth")?.let { value ->  // `threads=3,nice=9,...` or `default`, see DepthTuning
            val tuning = DepthTuning.parse(value)
            if (tuning == null) Log.w("NuvioXR", "[depth3d] debug tuning: not understood '$value'")
            else {
                DepthTuning.current = tuning
                Log.i("NuvioXR", "[depth3d] debug tuning: $tuning")
            }
        }
        intent.getStringExtra("depthcheck")?.let { DepthRuntimeCheck.start(context.applicationContext, it) }
        intent.getStringExtra("laser")?.let { value ->
            TheaterPointerOverride.mode = when (value.trim().lowercase()) {
                "on" -> TheaterPointerOverride.Mode.ON_SCREEN
                "away" -> TheaterPointerOverride.Mode.AWAY
                "hand" -> TheaterPointerOverride.Mode.HAND
                else -> null
            }
            Log.i("NuvioXR", "handoff debug laser=${TheaterPointerOverride.mode}")
        }
        intent.getStringExtra("missing")?.let { value ->
            val names = XrMissing.parse(value)
            if (names != null) XrMissing.current = names
            Log.i("NuvioXR", "[missing] debug '$value' ${if (names == null) "not understood, still" else "from the next theater on:"} ${XrMissing.current}")
        }
        if (intent.getStringExtra("mem") != null) XrMemoryDump.log()
        intent.getStringExtra("state")?.let(XrPlayerStateDebug::set)
        intent.getStringExtra("aim")?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 2 }?.let { (u, v) ->
            TheaterPointerOverride.aimU = u
            TheaterPointerOverride.aimV = v
        }
        intent.getStringExtra("headYaw")?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }?.let {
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
