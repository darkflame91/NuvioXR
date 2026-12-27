package com.nuvio.tv.xr

import android.app.Activity
import android.content.Context
import android.util.Log
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.xr.player.PlayerHandoff
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrStartMode
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * NuvioXR hook H10 (notes:UPSTREAM_HOOKS): lets the debug-only `XrTestLaunchActivity`
 * (xrDebug source set) open `Screen.Player` with an arbitrary URL inside MainActivity's normal flow.
 *
 * Inert unless something calls [DebugLaunchRequests.submit]; only the xrDebug source set does. The request
 * travels in-process (never through the exported MainActivity intent), so release builds expose nothing new.
 */
data class DebugPlayerLaunch(
    /** A fully built `Screen.Player` route. */
    val route: String,
    /** Player engine to select before playback (persisted in the active profile's player settings), or null to keep it. */
    val engine: InternalPlayerEngine? = null,
    /** Class name of the window activity that should open it, or null for any (several windows can be composed). */
    val window: String? = null,
    /** Opens the film in this player, without changing the stored choice; null: as any other film (P2.13). */
    val startMode: XrStartMode.Mode? = null
)

object DebugLaunchRequests {
    private const val TAG = "NuvioXR"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _pending = MutableStateFlow<DebugPlayerLaunch?>(null)

    /** Collected by MainActivity (hook H10); `null` means nothing to do. */
    val pending: StateFlow<DebugPlayerLaunch?> = _pending

    private const val LEAVE_THEATER_TIMEOUT_MS = 8_000L

    /**
     * Applies the engine (if any), then publishes the request so the player reads the new setting. While the theater is
     * up it goes back to the window first (BL38).
     */
    fun submit(context: Context, request: DebugPlayerLaunch) {
        val appContext = context.applicationContext
        scope.launch {
            leaveTheater()
            request.engine?.let { engine ->
                runCatching {
                    EntryPointAccessors.fromApplication(appContext, SettingsEntryPoint::class.java)
                        .playerSettings()
                        .setInternalPlayerEngine(engine)
                }.onFailure { Log.w(TAG, "Debug launch: could not set player engine $engine", it) }
            }
            _pending.value = request
        }
    }

    /**
     * BL38: the request replaces a player entry with a new one (hook H10). Behind the theater, Compose then re-creates the
     * old entry's content with the new entry's ViewModelStoreOwner and the NavHost's saveable state holder throws "Key …
     * was used multiple times". Only this debug path navigates from player to player.
     */
    private suspend fun leaveTheater() = withContext(Dispatchers.Main) {
        if (PlayerSessionBroker.state == PlayerHandoff.State.WINDOW) return@withContext
        PlayerSessionBroker.requestWindow()
        val back = withTimeoutOrNull(LEAVE_THEATER_TIMEOUT_MS) {
            while (PlayerSessionBroker.state != PlayerHandoff.State.WINDOW) delay(100)
        }
        if (back == null) Log.w(TAG, "Debug launch: the theater did not close within ${LEAVE_THEATER_TIMEOUT_MS} ms")
    }

    /** True for the one [window] that should open [request]; clears it. */
    fun consume(request: DebugPlayerLaunch, window: Activity): Boolean =
        ((request.window == null || request.window == window.javaClass.name) && _pending.compareAndSet(request, null))
            .also { if (it) XrStartMode.explicit = request.startMode }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface SettingsEntryPoint {
        fun playerSettings(): PlayerSettingsDataStore
    }
}
