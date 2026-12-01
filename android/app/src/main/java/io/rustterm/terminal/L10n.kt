package io.rustterm.terminal

import android.content.Context
import java.util.Locale

/**
 * Translates the English UI strings used across the app through Android string
 * resources: `values/strings.xml` holds the English originals and
 * `values-ru/strings.xml` the Russian translations. The resource name is derived
 * from the English text by [key], so a changed literal falls back to English
 * instead of silently keeping a stale translation; `StringCatalogTest` checks
 * that every UI literal in the sources has an entry in both files.
 */
object L10n {
    fun russian(ctx: Context): Boolean = when (Prefs.language(ctx)) {
        "ru" -> true
        "en" -> false
        else -> Locale.getDefault().language.equals("ru", ignoreCase = true)
    }

    /** Stable resource name: `"Reset all settings?"` becomes `s_reset_all_settings_q`. */
    fun key(english: String): String {
        var name = english.lowercase(Locale.ROOT).map { if (it.isLetterOrDigit()) it else '_' }
            .joinToString("")
        name = name.replace(Regex("_+"), "_").trim('_')
        if (english.trimEnd().endsWith('?')) name += "_q"
        return "s_$name"
    }

    private val ids = HashMap<String, Int>()

    fun t(ctx: Context, english: String): String {
        val id = ids.getOrPut(english) {
            ctx.resources.getIdentifier(key(english), "string", ctx.packageName)
        }
        return if (id != 0) ctx.getString(id) else english
    }
}
