package io.rustterm.terminal

import android.content.Context
import io.rustterm.config.ClipboardShortcuts
import io.rustterm.config.KeyLayout
import io.rustterm.config.ThemeDef
import io.rustterm.config.Themes

/** All user settings. Every setter bumps [version] so open screens know to re-read them. */
object Prefs {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("rustterm", Context.MODE_PRIVATE)

    private fun edit(ctx: Context, block: android.content.SharedPreferences.Editor.() -> Unit) {
        val s = sp(ctx)
        s.edit().apply {
            block()
            putInt("version", s.getInt("version", 0) + 1)
        }.apply()
    }

    fun version(ctx: Context): Int = sp(ctx).getInt("version", 0)

    /** App UI language: system default, Russian or English. Terminal locale remains guest-owned. */
    fun language(ctx: Context): String = sp(ctx).getString("uiLanguage", "system") ?: "system"
    fun setLanguage(ctx: Context, value: String) = edit(ctx) { putString("uiLanguage", value) }

    // ---- appearance -----------------------------------------------------------------------------

    fun themeId(ctx: Context): String = sp(ctx).getString("themeId", "amoled") ?: "amoled"
    fun setThemeId(ctx: Context, id: String) = edit(ctx) { putString("themeId", id) }

    /** 0 means "not overridden". */
    fun customColor(ctx: Context, name: String): Int = sp(ctx).getInt("custom_$name", 0)
    fun setCustomColor(ctx: Context, name: String, color: Int) = edit(ctx) { putInt("custom_$name", color) }

    /** Commit the full edited palette in one transaction, without a partially updated theme. */
    fun setCustomColors(ctx: Context, colors: Map<String, Int>) = edit(ctx) {
        for ((key, value) in colors) {
            if (key in colorKeys) {
                if (value == 0) remove("custom_$key") else putInt("custom_$key", value)
            }
        }
    }

    private val colorKeys = listOf("bg", "fg", "cursor", "accent", "selection", "bar", "surface", "muted") +
        (0 until 16).map { "ansi$it" }

    fun clearCustomColors(ctx: Context) = edit(ctx) {
        for (n in colorKeys) remove("custom_$n")
    }

    fun hasCustomColors(ctx: Context): Boolean = colorKeys.any { customColor(ctx, it) != 0 }

    fun theme(ctx: Context): ThemeDef {
        val base = Themes.byId(themeId(ctx))
        if (!hasCustomColors(ctx)) return base
        fun c(n: String) = customColor(ctx, n).takeIf { it != 0 }
        val ansi = (0 until 16).mapNotNull { i -> c("ansi$i")?.let { i to it } }.toMap()
        return Themes.custom(base, c("bg"), c("fg"), c("cursor"), c("accent"),
            selection = c("selection"), bar = c("bar"), surface = c("surface"),
            muted = c("muted"), ansiOverrides = ansi)
    }

    /** Changes whenever the palette changes; restore existing sessions with the updated colors. */
    fun themeKey(ctx: Context): String =
        themeId(ctx) + colorKeys.joinToString("/") { customColor(ctx, it).toString() }

    fun fontId(ctx: Context): String = sp(ctx).getString("fontId", "jetbrains") ?: "jetbrains"
    fun setFontId(ctx: Context, id: String) = edit(ctx) { putString("fontId", id) }

    fun fontScale(ctx: Context): Float = sp(ctx).getFloat("fontScale", 1f).coerceIn(0.6f, 3f)
    fun setFontScale(ctx: Context, v: Float) = edit(ctx) { putFloat("fontScale", v) }

    fun lineHeight(ctx: Context): Float = sp(ctx).getFloat("lineHeight", 1f).coerceIn(0.8f, 1.6f)
    fun setLineHeight(ctx: Context, v: Float) = edit(ctx) { putFloat("lineHeight", v) }

    fun ligatures(ctx: Context): Boolean = sp(ctx).getBoolean("ligatures", true)
    fun setLigatures(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("ligatures", v) }

    fun boldBright(ctx: Context): Boolean = sp(ctx).getBoolean("boldBright", true)
    fun setBoldBright(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("boldBright", v) }

    /** 0 = whatever the program asks for, 1 block, 2 underline, 3 bar. */
    fun cursorStyle(ctx: Context): Int = sp(ctx).getInt("cursorStyle", 0)
    fun setCursorStyle(ctx: Context, v: Int) = edit(ctx) { putInt("cursorStyle", v) }

    /** 0 = whatever the program asks for, 1 blink, 2 steady. */
    fun cursorBlink(ctx: Context): Int = sp(ctx).getInt("cursorBlink", 0)
    fun setCursorBlink(ctx: Context, v: Int) = edit(ctx) { putInt("cursorBlink", v) }

    /** Lightweight session transitions. The Android system animator scale always takes precedence. */
    fun animations(ctx: Context): Boolean = sp(ctx).getBoolean("animations", true)
    fun setAnimations(ctx: Context, value: Boolean) = edit(ctx) { putBoolean("animations", value) }

    /** Colourized shell prompt and status lines; theme palette remains selectable separately. */
    fun colorfulOutput(ctx: Context): Boolean = sp(ctx).getBoolean("colorfulOutput", true)
    fun setColorfulOutput(ctx: Context, enabled: Boolean) = edit(ctx) { putBoolean("colorfulOutput", enabled) }

    /** Show verified component progress rather than a flood of compiler output. */
    fun compactProgress(ctx: Context): Boolean = sp(ctx).getBoolean("compactProgress", true)
    fun setCompactProgress(ctx: Context, enabled: Boolean) = edit(ctx) { putBoolean("compactProgress", enabled) }

    /** Print the persistent RustTerm greeting above the real command prompt. */
    fun terminalGreeting(ctx: Context): Boolean = sp(ctx).getBoolean("terminalGreeting", true)
    fun setTerminalGreeting(ctx: Context, enabled: Boolean) = edit(ctx) { putBoolean("terminalGreeting", enabled) }

    // ---- keyboard and mouse ---------------------------------------------------------------------

    fun copyMode(ctx: Context): Int = sp(ctx).getInt("copyMode", ClipboardShortcuts.MODE_SMART)
    fun setCopyMode(ctx: Context, v: Int) = edit(ctx) { putInt("copyMode", v) }

    /** 0 = context menu, 1 = paste. */
    fun rightClick(ctx: Context): Int = sp(ctx).getInt("rightClick", 0)
    fun setRightClick(ctx: Context, v: Int) = edit(ctx) { putInt("rightClick", v) }

    /** Let programs set the Android clipboard with OSC 52 (tmux, vim copy this way). */
    fun osc52(ctx: Context): Boolean = sp(ctx).getBoolean("osc52", true)
    fun setOsc52(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("osc52", v) }

    /** A tap sends a mouse click to programs that enable mouse reporting (TUIs). */
    fun touchClicks(ctx: Context): Boolean = sp(ctx).getBoolean("touchClicks", true)
    fun setTouchClicks(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("touchClicks", v) }

    fun autoCopy(ctx: Context): Boolean = sp(ctx).getBoolean("autoCopy", true)
    fun setAutoCopy(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("autoCopy", v) }

    fun haptics(ctx: Context): Boolean = sp(ctx).getBoolean("haptics", true)
    fun setHaptics(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("haptics", v) }

    /** 0 = hide with a hardware keyboard / DeX, 1 = always, 2 = never. */
    fun keysMode(ctx: Context): Int = sp(ctx).getInt("keysMode", 0)
    fun setKeysMode(ctx: Context, v: Int) = edit(ctx) { putInt("keysMode", v) }

    fun keysLayout(ctx: Context): String = sp(ctx).getString("keysLayout", null) ?: KeyLayout.DEFAULT
    fun setKeysLayout(ctx: Context, v: String) = edit(ctx) { putString("keysLayout", v) }

    // ---- terminal -------------------------------------------------------------------------------

    /** 0 = nothing, 1 = vibrate, 2 = flash the screen. */
    fun bell(ctx: Context): Int = sp(ctx).getInt("bell", 0)
    fun setBell(ctx: Context, v: Int) = edit(ctx) { putInt("bell", v) }

    fun scrollbackMb(ctx: Context): Int = sp(ctx).getInt("scrollbackMb", 8)
    fun setScrollbackMb(ctx: Context, v: Int) = edit(ctx) { putInt("scrollbackMb", v) }

    fun keepScreenOn(ctx: Context): Boolean = sp(ctx).getBoolean("keepScreenOn", false)
    fun setKeepScreenOn(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("keepScreenOn", v) }

    /** Compatibility fallback: off by default; an explicit user choice is preserved across upgrades. */
    fun noSeccomp(ctx: Context): Boolean = sp(ctx).getBoolean("noSeccomp", false)
    fun setNoSeccomp(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("noSeccomp", v) }

    fun setupDismissed(ctx: Context): Boolean = sp(ctx).getBoolean("setupDismissed", false)
    fun setSetupDismissed(ctx: Context, v: Boolean) = edit(ctx) { putBoolean("setupDismissed", v) }

    /** Restores every setting except the "set-up was dismissed" flag. */
    fun resetAll(ctx: Context) {
        val s = sp(ctx)
        val keep = s.getBoolean("setupDismissed", false)
        val v = s.getInt("version", 0) + 1
        s.edit().clear().putBoolean("setupDismissed", keep).putInt("version", v).apply()
    }
}
