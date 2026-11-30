package io.rustterm.config

import kotlin.math.roundToInt

/** Terminal palette plus the interface colours derived from it. All colours are ARGB ints. */
class ThemeDef(
    val id: String,
    val name: String,
    val dark: Boolean,
    val bg: Int,
    val fg: Int,
    val cursor: Int,
    val selection: Int,
    val ansi: IntArray,
    val accent: Int,
    val bar: Int,
    val surface: Int,
    val surfaceHi: Int,
    val text: Int,
    val muted: Int,
    val divider: Int,
)

object Themes {
    fun rgb(hex: String): Int = (0xFF000000L or hex.removePrefix("#").toLong(16)).toInt()

    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val x = (a ushr shift) and 0xFF
            val y = (b ushr shift) and 0xFF
            return (x + (y - x) * t).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private const val BLACK = 0xFF000000.toInt()

    /** Relative luminance (0..1) for contrast sanity checks. */
    fun luminance(c: Int): Double {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * lin((c ushr 16) and 0xFF) + 0.7152 * lin((c ushr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }

    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun build(
        id: String, name: String, dark: Boolean, bg: String, fg: String, ansi: String, accent: String,
        cursor: String? = null, bar: String? = null, surface: String? = null, muted: String? = null,
    ): ThemeDef {
        val colors = ansi.trim().split(Regex("\\s+")).map { rgb(it) }.toIntArray()
        require(colors.size == 16) { "theme $id needs 16 ANSI colours" }
        return derive(
            id, name, dark, rgb(bg), rgb(fg), colors, rgb(accent),
            cursor?.let { rgb(it) }, bar?.let { rgb(it) }, surface?.let { rgb(it) }, muted?.let { rgb(it) },
        )
    }

    fun derive(
        id: String, name: String, dark: Boolean, bg: Int, fg: Int, ansi: IntArray, accent: Int,
        cursor: Int? = null, bar: Int? = null, surface: Int? = null, muted: Int? = null,
        selection: Int? = null,
    ): ThemeDef {
        val target = if (dark) BLACK else BLACK
        val barC = bar ?: if (dark) mix(bg, target, 0.2f) else mix(bg, target, 0.05f)
        val surfaceC = surface ?: if (dark) mix(bg, fg, 0.09f) else mix(bg, target, 0.07f)
        val hi = if (dark) mix(bg, fg, 0.17f) else mix(bg, target, 0.13f)
        return ThemeDef(
            id, name, dark, bg, fg, cursor ?: fg, selection ?: ((accent and 0x00FFFFFF) or 0x66000000), ansi, accent,
            barC, surfaceC, hi, fg, muted ?: mix(bg, fg, 0.5f), if (dark) mix(bg, fg, 0.12f) else mix(bg, target, 0.12f),
        )
    }

    /** RustTerm default: red Kali-style shell accents on graphite, without green ANSI slots. */
    val kaliCrimson = build(
        "kali-crimson", "Kali Crimson", true, "#0D1018", "#E8EAF0",
        "#151821 #FF4D6D #55BCD4 #F4BD71 #75A7FF #C29BEB #5DD3E3 #DDE2EB #515768 #FF738A #7BD6E8 #FFD394 #9BC2FF #D6B9FF #9DE9F0 #FFFFFF",
        "#FF4D6D", cursor = "#FF738A", bar = "#11131C", surface = "#202430", muted = "#9A9FAE",
    )

    /** True-black terminal and chrome for OLED/AMOLED screens. */
    val amoled = build(
        "amoled", "AMOLED Black", true, "#000000", "#E8EBF1",
        "#080808 #FF6B7A #8FE388 #F2D27D #80B7FF #C6A0FA #72DAD2 #D5DAE4 #525861 #FF8996 #A8F1A5 #FFE29A #9FCAFF #D9BBFF #9EEAE6 #FFFFFF",
        "#007AFF", bar = "#000000", surface = "#101010", muted = "#9298A2",
    )
    val tokyoNight = build(
        "tokyo-night", "Tokyo Night", true, "#1A1B26", "#C0CAF5",
        "#15161E #F7768E #9ECE6A #E0AF68 #7AA2F7 #BB9AF7 #7DCFFF #A9B1D6 #414868 #FF899D #A9DC76 #FFC777 #8DB0FF #C7A9FF #A4DAFF #C0CAF5",
        "#7AA2F7", bar = "#16161E", surface = "#24283B", muted = "#6B7394",
    )
    val dracula = build(
        "dracula", "Dracula", true, "#282A36", "#F8F8F2",
        "#21222C #FF5555 #50FA7B #F1FA8C #BD93F9 #FF79C6 #8BE9FD #F8F8F2 #6272A4 #FF6E6E #69FF94 #FFFFA5 #D6ACFF #FF92DF #A4FFFF #FFFFFF",
        "#BD93F9", bar = "#21222C", surface = "#343746",
    )
    val nord = build(
        "nord", "Nord", true, "#2E3440", "#D8DEE9",
        "#3B4252 #BF616A #A3BE8C #EBCB8B #81A1C1 #B48EAD #88C0D0 #E5E9F0 #4C566A #BF616A #A3BE8C #EBCB8B #81A1C1 #B48EAD #8FBCBB #ECEFF4",
        "#88C0D0", bar = "#272C36", surface = "#3B4252",
    )
    val gruvbox = build(
        "gruvbox", "Gruvbox Dark", true, "#282828", "#EBDBB2",
        "#282828 #CC241D #98971A #D79921 #458588 #B16286 #689D6A #A89984 #928374 #FB4934 #B8BB26 #FABD2F #83A598 #D3869B #8EC07C #EBDBB2",
        "#FABD2F", bar = "#1D2021", surface = "#3C3836",
    )
    val catppuccin = build(
        "catppuccin", "Catppuccin Mocha", true, "#1E1E2E", "#CDD6F4",
        "#45475A #F38BA8 #A6E3A1 #F9E2AF #89B4FA #F5C2E7 #94E2D5 #BAC2DE #585B70 #F38BA8 #A6E3A1 #F9E2AF #89B4FA #F5C2E7 #94E2D5 #A6ADC8",
        "#CBA6F7", bar = "#181825", surface = "#313244",
    )
    val oneDark = build(
        "one-dark", "One Dark", true, "#282C34", "#ABB2BF",
        "#282C34 #E06C75 #98C379 #E5C07B #61AFEF #C678DD #56B6C2 #ABB2BF #5C6370 #E06C75 #98C379 #E5C07B #61AFEF #C678DD #56B6C2 #FFFFFF",
        "#61AFEF", bar = "#21252B", surface = "#2C313A",
    )
    val solarizedDark = build(
        "solarized-dark", "Solarized Dark", true, "#002B36", "#93A1A1",
        "#073642 #DC322F #859900 #B58900 #268BD2 #D33682 #2AA198 #EEE8D5 #586E75 #CB4B16 #859900 #B58900 #268BD2 #6C71C4 #2AA198 #FDF6E3",
        "#268BD2", bar = "#00212B", surface = "#073642",
    )
    val solarizedLight = build(
        "solarized-light", "Solarized Light", false, "#FDF6E3", "#586E75",
        "#073642 #DC322F #859900 #B58900 #268BD2 #D33682 #2AA198 #EEE8D5 #002B36 #CB4B16 #586E75 #657B83 #839496 #6C71C4 #93A1A1 #FDF6E3",
        "#268BD2", bar = "#EEE8D5", surface = "#E6DFC8",
    )
    val githubLight = build(
        "github-light", "GitHub Light", false, "#FFFFFF", "#24292F",
        "#24292F #CF222E #116329 #4D2D00 #0969DA #8250DF #1B7C83 #6E7781 #57606A #A40E26 #1A7F37 #633C01 #218BFF #A475F9 #3192AA #8C959F",
        "#0969DA", bar = "#F6F8FA", surface = "#EAEEF2",
    )

    val all: List<ThemeDef> = listOf(kaliCrimson, amoled, tokyoNight, dracula, nord, gruvbox, catppuccin, oneDark, solarizedDark, solarizedLight, githubLight)

    fun byId(id: String?): ThemeDef = all.firstOrNull { it.id == id } ?: tokyoNight

    /** Keep existing preset defaults unless the corresponding color was customized. */
    fun custom(
        base: ThemeDef, bg: Int?, fg: Int?, cursor: Int?, accent: Int?,
        selection: Int? = null, bar: Int? = null, surface: Int? = null,
        muted: Int? = null, ansiOverrides: Map<Int, Int> = emptyMap(),
    ): ThemeDef {
        val newBg = bg ?: base.bg
        val newFg = fg ?: base.fg
        val dark = if (bg != null) luminance(newBg) < 0.4 else base.dark
        val recolour = bg != null || fg != null
        val ansi = base.ansi.copyOf()
        for ((index, color) in ansiOverrides) {
            require(index in 0 until 16) { "ANSI index must be within 0..15" }
            ansi[index] = color
        }
        return derive(
            base.id, base.name, dark, newBg, newFg, ansi, accent ?: base.accent,
            cursor ?: if (fg != null) newFg else base.cursor,
            bar = bar ?: if (recolour) null else base.bar,
            surface = surface ?: if (recolour) null else base.surface,
            muted = muted ?: if (recolour) null else base.muted,
            selection = selection,
        )
    }

    /** Accepts `#RRGGBB`, `RRGGBB`, `#RGB` (case-insensitive). Returns null for anything else. */
    fun parseHex(s: String): Int? {
        var t = s.trim().removePrefix("#")
        if (t.length == 3) t = t.map { "$it$it" }.joinToString("")
        if (t.length != 6 || !t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return rgb(t)
    }

    fun toHex(c: Int): String = String.format("#%06X", c and 0xFFFFFF)
}
