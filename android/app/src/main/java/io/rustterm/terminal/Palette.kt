package io.rustterm.terminal

import io.rustterm.config.ThemeDef
import io.rustterm.config.Themes

/** The active terminal colours and the resolution of the colour words exposed by the core snapshot. */
object Palette {
    var DEFAULT_FG = Themes.tokyoNight.fg
        private set
    var DEFAULT_BG = Themes.tokyoNight.bg
        private set
    var CURSOR = Themes.tokyoNight.cursor
        private set
    var SELECTION = Themes.tokyoNight.selection
        private set
    var table = IntArray(256)
        private set

    init {
        apply(Themes.tokyoNight)
    }

    fun apply(t: ThemeDef) {
        DEFAULT_FG = t.fg
        DEFAULT_BG = t.bg
        CURSOR = t.cursor
        SELECTION = t.selection
        val tb = IntArray(256)
        for (i in 0 until 16) tb[i] = t.ansi[i]
        for (i in 16 until 232) {
            val n = i - 16
            fun level(v: Int) = if (v == 0) 0 else 55 + 40 * v
            tb[i] = 0xFF000000.toInt() or (level(n / 36) shl 16) or (level((n / 6) % 6) shl 8) or level(n % 6)
        }
        for (i in 232 until 256) {
            val g = 8 + 10 * (i - 232)
            tb[i] = 0xFF000000.toInt() or (g shl 16) or (g shl 8) or g
        }
        table = tb
    }

    /** Colour word: 0 default, 0x01_0000_II palette index, 0x02_RRGGBB true colour. */
    fun resolve(word: Int, default: Int, boldBright: Boolean): Int = when (word ushr 24) {
        1 -> {
            var idx = word and 0xFF
            if (boldBright && idx < 8) idx += 8
            table[idx]
        }
        2 -> 0xFF000000.toInt() or (word and 0xFFFFFF)
        else -> default
    }
}
