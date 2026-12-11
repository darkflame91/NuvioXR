package com.nuvio.tv.xr

import android.content.Context
import android.util.Log
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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
    val engine: InternalPlayerEngine? = null
)

object DebugLaunchRequests {
    private const val TAG = "NuvioXR"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _pending = MutableStateFlow<DebugPlayerLaunch?>(null)

    /** Collected by MainActivity (hook H10); `null` means nothing to do. */
    val pending: StateFlow<DebugPlayerLaunch?> = _pending

    /** Applies the engine (if any), then publishes the request so the player reads the new setting. */
    fun submit(context: Context, request: DebugPlayerLaunch) {
        val appContext = context.applicationContext
        scope.launch {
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

    /** Clears [request] if it is still the pending one. */
    fun consume(request: DebugPlayerLaunch) {
        _pending.compareAndSet(request, null)
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface SettingsEntryPoint {
        fun playerSettings(): PlayerSettingsDataStore
    }
}
