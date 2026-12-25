package com.nuvio.tv.xr

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import com.nuvio.tv.core.util.withAppLocale
import java.util.Locale

/**
 * The app's own language (upstream's setting, [withAppLocale]) on the VR surfaces. The theater's panels are
 * Presentations, whose contexts start from the headset's language.
 */
internal object XrAppLanguage {
    /**
     * [context] with its strings and layout direction in the app's language; [context] itself when none is set. Window
     * manager, theme and display stay [context]'s own, which a plain configuration context would not keep.
     */
    fun strings(context: Context): Context {
        val localized = context.withAppLocale()
        if (localized === context) return context
        return object : ContextWrapper(context) {
            override fun getResources(): Resources = localized.resources
        }
    }

    /**
     * The process default locale, as upstream's MainActivity sets it. Call again after a configuration change: the
     * system puts the headset's language back.
     */
    fun applyDefault(context: Context) {
        val localized = context.withAppLocale()
        if (localized !== context) Locale.setDefault(localized.resources.configuration.locales[0])
    }
}
