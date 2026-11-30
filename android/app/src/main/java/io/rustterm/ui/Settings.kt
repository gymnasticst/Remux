package io.rustterm.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class CursorStyle { Block, Underline, Bar }

data class TerminalSettings(
    val paletteName: String = "Dracula",
    val fontSizeSp: Float = 14f,
    val cursorStyle: CursorStyle = CursorStyle.Block,
    val backgroundOpacity: Float = 1f,
    val extraKeys: Boolean = true,
    val animations: Boolean = true,
    val boldIsBright: Boolean = true,
    val scrollback: Int = 5000,
) {
    val palette: TerminalPalette get() = Palettes.byName(paletteName)
}

/** Persists the look and feel between launches with plain SharedPreferences. */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("rustterm-settings", Context.MODE_PRIVATE)

    var settings by mutableStateOf(load())
        private set

    private fun load(): TerminalSettings {
        val defaults = TerminalSettings()
        return TerminalSettings(
            paletteName = prefs.getString("palette", defaults.paletteName) ?: defaults.paletteName,
            fontSizeSp = prefs.getFloat("fontSize", defaults.fontSizeSp),
            cursorStyle = runCatching {
                CursorStyle.valueOf(prefs.getString("cursor", defaults.cursorStyle.name)!!)
            }.getOrDefault(defaults.cursorStyle),
            backgroundOpacity = prefs.getFloat("opacity", defaults.backgroundOpacity),
            extraKeys = prefs.getBoolean("extraKeys", defaults.extraKeys),
            animations = prefs.getBoolean("animations", defaults.animations),
            boldIsBright = prefs.getBoolean("boldIsBright", defaults.boldIsBright),
            scrollback = prefs.getInt("scrollback", defaults.scrollback),
        )
    }

    fun update(block: (TerminalSettings) -> TerminalSettings) {
        settings = block(settings)
        prefs.edit()
            .putString("palette", settings.paletteName)
            .putFloat("fontSize", settings.fontSizeSp)
            .putString("cursor", settings.cursorStyle.name)
            .putFloat("opacity", settings.backgroundOpacity)
            .putBoolean("extraKeys", settings.extraKeys)
            .putBoolean("animations", settings.animations)
            .putBoolean("boldIsBright", settings.boldIsBright)
            .putInt("scrollback", settings.scrollback)
            .apply()
    }
}
