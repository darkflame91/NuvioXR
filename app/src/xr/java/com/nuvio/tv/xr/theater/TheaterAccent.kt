package com.nuvio.tv.xr.theater

import android.content.Context
import androidx.compose.ui.graphics.toArgb
import com.nuvio.tv.data.local.ThemeDataStore
import com.nuvio.tv.data.repository.MemberAccessRepository
import com.nuvio.tv.domain.model.resolveAppTheme
import com.nuvio.tv.domain.model.resolveCustomThemeColors
import com.nuvio.tv.ui.theme.ThemeColors
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

@EntryPoint
@InstallIn(SingletonComponent::class)
private interface TheaterThemeAccess {
    fun themeDataStore(): ThemeDataStore
    fun memberAccessRepository(): MemberAccessRepository
}

/**
 * The accent colour (ARGB) of the theme the app shows: the profile's choice, resolved with the member access as
 * `MainActivity` does. Emits on subscription and on every change.
 */
fun theaterAccent(context: Context): Flow<Int> {
    val app = EntryPointAccessors.fromApplication(context.applicationContext, TheaterThemeAccess::class.java)
    return combine(app.themeDataStore().themeSelection, app.memberAccessRepository().access) { selection, access ->
        ThemeColors.getColorPalette(
            resolveAppTheme(selection.theme, access.entitlements),
            resolveCustomThemeColors(selection.customColors, access.tier),
        ).secondary.toArgb()
    }.distinctUntilChanged()
}
