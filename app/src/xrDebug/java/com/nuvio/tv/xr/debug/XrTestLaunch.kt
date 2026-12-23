package com.nuvio.tv.xr.debug

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.MainActivity
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.ui.navigation.Screen
import com.nuvio.tv.xr.DebugLaunchRequests
import com.nuvio.tv.xr.DebugPlayerLaunch
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Log tag shared by all NuvioXR debug code (`device.sh logcat` filters on it). */
internal const val XR_TAG = "NuvioXR"

/** Intent extra names accepted by [XrTestLaunchActivity]. */
object XrLaunchExtras {
    const val URL = "url"
    const val TITLE = "title"
    const val MODE = "mode"
    const val ENGINE = "engine"
    const val LAYOUT = "layout"
    const val PROJECTION = "projection"
    const val HEADERS = "headers"
    const val START_MS = "startMs"
}

enum class XrLaunchMode { TWO_D, IMMERSIVE }

enum class XrLaunchEngine { EXO, MPV, AUTO }

/** A validated test-launch request. Pure data, no Android types, so it is unit-testable. */
data class XrLaunchRequest(
    val url: String,
    val title: String,
    val mode: XrLaunchMode = XrLaunchMode.TWO_D,
    val engine: XrLaunchEngine? = null,
    val layout: String? = null,
    val projection: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val startMs: Long? = null
)

sealed interface XrLaunchParseResult {
    data class Valid(val request: XrLaunchRequest, val warnings: List<String>) : XrLaunchParseResult
    data class Invalid(val reason: String) : XrLaunchParseResult
}

/** What the debug launch does: the player route to open and the engine to select first. */
data class XrLaunchPlan(
    val route: String,
    val engine: InternalPlayerEngine?,
    /** Things that are accepted but not acted on yet (layout/projection overrides, start offset). */
    val notes: List<String>
)

private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:.+")

/**
 * Parses intent extras (given as a plain map; `Intent.extras` values may be String/Int/Long) into a request.
 * `headers` is `Name: Value` pairs separated by `|`.
 */
fun parseXrLaunchExtras(extras: Map<String, Any?>): XrLaunchParseResult {
    fun str(key: String): String? = extras[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    val url = str(XrLaunchExtras.URL) ?: return XrLaunchParseResult.Invalid("missing required extra 'url'")
    if (!SCHEME.matches(url)) return XrLaunchParseResult.Invalid("'url' has no scheme: $url")

    val warnings = mutableListOf<String>()

    val mode = when (val raw = str(XrLaunchExtras.MODE)?.lowercase()) {
        null, "2d" -> XrLaunchMode.TWO_D
        "immersive" -> XrLaunchMode.IMMERSIVE
        else -> {
            warnings += "unknown mode '$raw', using 2d"
            XrLaunchMode.TWO_D
        }
    }
    val engine = when (val raw = str(XrLaunchExtras.ENGINE)?.lowercase()) {
        null -> null
        "exo", "exoplayer" -> XrLaunchEngine.EXO
        "mpv" -> XrLaunchEngine.MPV
        "auto" -> XrLaunchEngine.AUTO
        else -> {
            warnings += "unknown engine '$raw', keeping the current setting"
            null
        }
    }
    val startRaw = str(XrLaunchExtras.START_MS)
    val startMs = startRaw?.toLongOrNull()?.takeIf { it >= 0 }
    if (startRaw != null && startMs == null) warnings += "invalid startMs '$startRaw', ignored"

    return XrLaunchParseResult.Valid(
        XrLaunchRequest(
            url = url,
            title = str(XrLaunchExtras.TITLE) ?: fileNameOf(url),
            mode = mode,
            engine = engine,
            layout = str(XrLaunchExtras.LAYOUT),
            projection = str(XrLaunchExtras.PROJECTION),
            headers = parseHeaders(str(XrLaunchExtras.HEADERS)),
            startMs = startMs
        ),
        warnings
    )
}

/** `Name: Value|Name2: Value2` to a map; malformed pairs are skipped. */
fun parseHeaders(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    raw.split('|').forEach { pair ->
        val idx = pair.indexOf(':')
        if (idx <= 0) return@forEach
        val name = pair.substring(0, idx).trim()
        val value = pair.substring(idx + 1).trim()
        if (name.isNotEmpty()) out[name] = value
    }
    return out
}

/** Last path segment of [url] without query or fragment, or the URL itself when there is none. */
fun fileNameOf(url: String): String {
    val path = url.substringBefore('#').substringBefore('?').substringAfter("://").trimEnd('/')
    if ('/' !in path) return url // host only (or scheme without path)
    return path.substringAfterLast('/').ifEmpty { url }
}

/**
 * The intent-extras to player-route mapping: opens `Screen.Player` with the raw URL, from the beginning (no resume),
 * so the stock 2D player handles it (`mode=immersive` then hands off to the VR theater, [enterTheaterWhenReady]). [launchStartedAtMs] is passed in (the route normally defaults it to the clock).
 */
fun XrLaunchRequest.toPlan(launchStartedAtMs: Long): XrLaunchPlan {
    val route = Screen.Player.createRoute(
        streamUrl = url,
        title = title,
        headers = headers.takeIf { it.isNotEmpty() },
        filename = fileNameOf(url),
        startFromBeginning = true,
        launchStartedAtMs = launchStartedAtMs
    )
    val notes = buildList {
        layout?.let { add("layout override '$it' ignored (not implemented yet)") }
        projection?.let { add("projection override '$it' ignored (not implemented yet)") }
        startMs?.let { add("startMs=$it ignored (the player route has no start offset yet)") }
    }
    val playerEngine = when (engine) {
        XrLaunchEngine.EXO -> InternalPlayerEngine.EXOPLAYER
        XrLaunchEngine.MPV -> InternalPlayerEngine.MVP_PLAYER
        XrLaunchEngine.AUTO -> InternalPlayerEngine.AUTO
        null -> null
    }
    return XrLaunchPlan(route, playerEngine, notes)
}

private val immersiveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

/**
 * HF3: `mode=immersive` = "Watch in VR" on the freshly opened player: once the new 2D player (a PlayerViewModel other
 * than [previous]) is attached and has started playing (or failed), asks [PlayerSessionBroker] for the theater, the
 * same call as the 2D window's VR toggle. Gives up after 30 s (logged).
 */
private fun enterTheaterWhenReady(context: Context, previous: Any?) {
    val appContext = context.applicationContext
    immersiveScope.launch {
        var waitedMs = 0L
        while (waitedMs < 30_000L) {
            val vm = XrPlayerControlsLink.current?.viewModel
            val ui = vm?.uiState?.value
            if (vm != null && vm !== previous && ui != null && (ui.error != null || (ui.isPlaying && !ui.isBuffering))) {
                delay(500) // let the window's lifecycle settle (H4 gate) before the handoff
                val accepted = PlayerSessionBroker.requestImmersive(appContext)
                Log.i(XR_TAG, "Test launch: immersive requested after ${waitedMs}ms accepted=$accepted state=${PlayerSessionBroker.state}")
                return@launch
            }
            delay(250)
            waitedMs += 250
        }
        Log.w(XR_TAG, "Test launch: immersive requested but no playing 2D player within 30 s; staying in the window")
    }
}

/** One task of the app, as far as picking its window needs it. */
data class XrAppTask(val taskId: Int, val baseActivity: String?, val topActivity: String?)

/**
 * HF19: the window activity (`MainActivity` or a launcher icon's `launcher.AppIcon*`) the app already runs, or null.
 * The caller's own task comes first (the Test Library lies on the window the user opened it from), then the most recent;
 * in a task its root, so that everything above it can be cleared.
 */
fun pickRunningWindow(tasks: List<XrAppTask>, callerTaskId: Int?, isWindow: (String) -> Boolean): String? =
    tasks.sortedByDescending { it.taskId == callerTaskId }
        .firstNotNullOfOrNull { task -> listOfNotNull(task.baseActivity, task.topActivity).firstOrNull(isWindow) }

/**
 * HF19: the intent that leaves exactly one app window in front. A running window gets it as a new intent, with
 * everything above it (the Test Library, a second window) cleared; starting `MainActivity` instead put a fresh Home on
 * top while the hidden icon window played. With no window, the launcher's own intent starts one, so that the icon later
 * returns to it rather than adding another.
 */
private fun windowIntent(context: Context): Intent {
    val tasks = context.getSystemService(ActivityManager::class.java).appTasks.mapNotNull { it.taskInfo }.map {
        @Suppress("DEPRECATION")
        XrAppTask(it.id, it.baseActivity?.className, it.topActivity?.className)
    }
    val running = pickRunningWindow(tasks, (context as? Activity)?.taskId) { name ->
        runCatching { MainActivity::class.java.isAssignableFrom(Class.forName(name, false, context.classLoader)) }
            .getOrDefault(false)
    }
    if (running != null) {
        return Intent().setClassName(context.packageName, running).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
    }
    val launcher = context.packageManager.getLaunchIntentForPackage(context.packageName)
        ?: Intent(context, MainActivity::class.java)
    return launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
}

/** Hands a request to the app's window (hook H10) and brings it to the front. Safe to call from any activity. */
fun launchXrPlayback(context: Context, request: XrLaunchRequest, warnings: List<String> = emptyList()) {
    val plan = request.toPlan(SystemClock.elapsedRealtime())
    Log.i(
        XR_TAG,
        "Test launch: url=${request.url} title='${request.title}' mode=${request.mode} engine=${request.engine} " +
            "layout=${request.layout} projection=${request.projection} headers=${request.headers.keys} startMs=${request.startMs}"
    )
    (warnings + plan.notes).forEach { Log.w(XR_TAG, "Test launch: $it") }
    val previousPlayer = XrPlayerControlsLink.current?.viewModel
    val intent = windowIntent(context)
    val window = intent.component?.className
    Log.i(XR_TAG, "Test launch: window ${window?.substringAfterLast('.')} flags=0x${Integer.toHexString(intent.flags)}")
    DebugLaunchRequests.submit(context, DebugPlayerLaunch(route = plan.route, engine = plan.engine, window = window))
    if (request.mode == XrLaunchMode.IMMERSIVE) enterTheaterWhenReady(context, previousPlayer)
    context.startActivity(intent)
}
