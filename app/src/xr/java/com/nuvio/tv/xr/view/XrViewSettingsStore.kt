package com.nuvio.tv.xr.view

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.xr.XrDataStores
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** P3.3a: what [TheaterViewSettings] reads and writes (the store below; a fake in tests). */
interface XrViewSettingsRepository {
    /** The active profile's defaults (clamped). */
    val defaults: Flow<XrViewSettings>

    /** The active profile's override for [key] ([XrTitleKey]); [XrTitleOverride.NONE] when there is none. */
    fun titleOverride(key: String): Flow<XrTitleOverride>

    suspend fun setDefaults(settings: XrViewSettings)

    /** An empty [override] removes the entry. */
    suspend fun setTitleOverride(key: String, override: XrTitleOverride)
}

/**
 * P3.3a: the per-profile `xr_view` store ([ProfileDataStoreFactory], feature [XrDataStores.VIEW_SETTINGS_FEATURE]).
 * Local-only (D16, D75): no sync service lists it, and hook H23 marks it local-only in the factory. Mapping in
 * [XrViewSettingsCodec]. Reads and writes follow the active profile.
 *
 * P3.3b: `factory.get` (may open or recover the file) and the decoding (the `title.overrides` JSON) run on [io], never
 * on the caller's (main) thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class XrViewSettingsStore internal constructor(
    private val storeFor: (profileId: Int) -> DataStore<Preferences>,
    private val activeProfileId: StateFlow<Int>,
    private val nowMs: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : XrViewSettingsRepository {

    @Inject
    constructor(factory: ProfileDataStoreFactory, profileManager: ProfileManager) : this(
        storeFor = { factory.get(it, XrDataStores.VIEW_SETTINGS_FEATURE) },
        activeProfileId = profileManager.activeProfileId,
        nowMs = System::currentTimeMillis,
    )

    private fun store() = storeFor(activeProfileId.value)

    override val defaults: Flow<XrViewSettings> = activeProfileId.flatMapLatest { pid ->
        storeFor(pid).data.map(XrViewSettingsCodec::readDefaults)
    }.distinctUntilChanged().flowOn(io)

    override fun titleOverride(key: String): Flow<XrTitleOverride> = activeProfileId.flatMapLatest { pid ->
        storeFor(pid).data.map { XrViewSettingsCodec.readTitleOverride(it, key) }
    }.distinctUntilChanged().flowOn(io)

    override suspend fun setDefaults(settings: XrViewSettings) {
        withContext(io) { store().edit { XrViewSettingsCodec.writeDefaults(it, settings) } }
    }

    override suspend fun setTitleOverride(key: String, override: XrTitleOverride) {
        withContext(io) { store().edit { XrViewSettingsCodec.writeTitleOverride(it, key, override, nowMs()) } }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Access {
        fun viewSettingsStore(): XrViewSettingsStore
    }

    companion object {
        /** For classes Hilt does not inject (the theater, created by `XrPlayerActivity`). */
        fun from(context: Context): XrViewSettingsStore =
            EntryPointAccessors.fromApplication(context.applicationContext, Access::class.java).viewSettingsStore()
    }
}
