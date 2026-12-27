package com.nuvio.tv.xr.player

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.xr.XrDataStores
import com.nuvio.tv.xr.XrFeaturePolicy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * P2.13 (D124): which player a film opens in. The first one ever in the theater, later ones in the player that was last chosen.
 *
 * - Only a switch on purpose changes the choice: the corner button, and B/Y back to the window ([PlayerHandoff.Effect.Chosen],
 *   for the theater once it shows). Leaving the film, its end, the headset going home and a theater that fails do not.
 * - Hook H81 ([begin]) asks for the theater when the player's screen opens, before the film's start. The start then runs as
 *   usual, up to where the player is built: there it waits for the theater (H82, [PlayerSessionBroker.awaitTheater]).
 * - Asked once per player screen, so a theater that fails or is left stays gone for that film. After a crash in the theater
 *   films open in the window until the app's process ends or the viewer chooses the theater ([XrTheaterCrash]).
 *
 * Main thread, except the store.
 */
object XrStartMode {
    enum class Mode { WINDOW, THEATER }

    private const val TAG = "NuvioXR"

    /** The store normally answers within milliseconds; a film must not wait for a stuck one. */
    private const val STORE_TIMEOUT_MS = 1_000L

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    /** For the next film only, and without changing the choice (debug launches, Test Library). */
    var explicit: Mode? = null

    /** The film that the start rule opened in the theater, until its first picture. */
    private var opening: WeakReference<PlayerViewModel>? = null

    internal fun decide(explicit: Mode?, chosen: Mode?, crashedInTheater: Boolean): Mode =
        explicit ?: if (crashedInTheater) Mode.WINDOW else chosen ?: Mode.THEATER

    /**
     * Hook H81 (one line in `PlayerScreen`, right before upstream starts the film). Returns at once outside xr, for a player
     * that has started already (the screen is composed again) and for one that opens behind the theater.
     */
    suspend fun begin(viewModel: PlayerViewModel, context: Context) {
        if (!XrFeaturePolicy.isXr || viewModel.controller.initialPlaybackStarted) return
        val explicit = explicit
        this.explicit = null
        if (PlayerSessionBroker.state == PlayerHandoff.State.ENTERING || PlayerSessionBroker.state == PlayerHandoff.State.IMMERSIVE) return
        val app = context.applicationContext
        val (chosen, crashed) = withContext(Dispatchers.IO) { read(app) to XrTheaterCrash.crashedLast(app) }
        val mode = decide(explicit, chosen, crashed)
        Log.i(TAG, "start mode: $mode (explicit=$explicit chosen=$chosen crashedInTheater=$crashed)")
        if (mode == Mode.WINDOW) return
        val asked = WeakReference(viewModel)
        opening = asked
        if (!PlayerSessionBroker.requestImmersive(context)) {
            opening = null
            return
        }
        viewModel.viewModelScope.launch {
            viewModel.uiState.first { viewModel.controller.hasRenderedFirstFrame }
            if (opening === asked) opening = null
        }
    }

    /** [viewModel]'s film was opened in the theater and has not shown a picture yet. */
    fun isOpening(viewModel: PlayerViewModel): Boolean =
        opening?.get() === viewModel && !viewModel.controller.hasRenderedFirstFrame

    /** The viewer's own choice; choosing the theater also ends the window rule after a crash there. */
    internal fun remember(context: Context, mode: Mode) {
        if (mode == Mode.THEATER) XrTheaterCrash.dismiss()
        val app = context.applicationContext
        scope.launch {
            try {
                store(app).set(mode)
                Log.i(TAG, "start mode: films open in $mode from now on")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "start mode: could not be stored", e)
            }
        }
    }

    private suspend fun read(app: Context): Mode? = try {
        withTimeoutOrNull(STORE_TIMEOUT_MS) { store(app).get() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "start mode: could not be read", e)
        null
    }

    fun store(context: Context): XrStartModeStore =
        EntryPointAccessors.fromApplication(context.applicationContext, Access::class.java).let {
            XrStartModeStore({ id -> it.dataStores().get(id, XrDataStores.VIEW_SETTINGS_FEATURE) }) { it.profiles().activeProfileId.value }
        }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface Access {
        fun dataStores(): ProfileDataStoreFactory
        fun profiles(): ProfileManager
    }
}

/** The choice of the active profile, in its `xr_view` store (local only, D16, D75) beside the view settings. */
class XrStartModeStore internal constructor(
    private val storeFor: (profileId: Int) -> DataStore<Preferences>,
    private val profileId: () -> Int,
) {
    /** Null = never chosen. */
    suspend fun get(): XrStartMode.Mode? = withContext(Dispatchers.IO) {
        val name = storeFor(profileId()).data.first()[KEY]
        XrStartMode.Mode.entries.firstOrNull { it.name == name }
    }

    /** Null forgets the choice. */
    suspend fun set(mode: XrStartMode.Mode?) {
        withContext(Dispatchers.IO) {
            storeFor(profileId()).edit { if (mode == null) it.remove(KEY) else it[KEY] = mode.name }
        }
    }

    internal companion object {
        val KEY = stringPreferencesKey("view.startMode")
    }
}
