package io.rustterm.terminal

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale

/**
 * Applies the language chosen in Settings to resource lookup, so `tr()` and
 * `@string` values follow that setting even when it differs from the system
 * language. "system" keeps the device locale.
 */
object UiLocale {
    fun wrap(base: Context): Context {
        val tag = Prefs.language(base)
        if (tag != "ru" && tag != "en") return base
        val locale = Locale(tag)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }
}
