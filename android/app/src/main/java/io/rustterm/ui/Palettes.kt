package io.rustterm.ui

import androidx.compose.ui.graphics.Color

data class TerminalPalette(
    val name: String,
    val background: Color,
    val foreground: Color,
    val cursor: Color,
    val selection: Color,
    val ansi: List<Color>,
    val accent: Color = ansi[4],
    val gradient: List<Color> = listOf(background, background),
) {
    fun color(index: Int): Color = ansi.getOrElse(index and 0xff) { foreground }
}

object Palettes {
    val Dracula = TerminalPalette(
        name = "Dracula",
        background = Color(0xFF282A36),
        foreground = Color(0xFFF8F8F2),
        cursor = Color(0xFFFF79C6),
        selection = Color(0x5544475A),
        accent = Color(0xFFBD93F9),
        ansi = listOf(
            Color(0xFF21222C), Color(0xFFFF5555), Color(0xFF50FA7B), Color(0xFFF1FA8C),
            Color(0xFFBD93F9), Color(0xFFFF79C6), Color(0xFF8BE9FD), Color(0xFFF8F8F2),
            Color(0xFF6272A4), Color(0xFFFF6E6E), Color(0xFF69FF94), Color(0xFFFFFFA5),
            Color(0xFFD6ACFF), Color(0xFFFF92DF), Color(0xFFA4FFFF), Color(0xFFFFFFFF),
        ),
        gradient = listOf(Color(0xFF282A36), Color(0xFF1E1F29)),
    )

    val Nord = TerminalPalette(
        name = "Nord",
        background = Color(0xFF2E3440),
        foreground = Color(0xFFD8DEE9),
        cursor = Color(0xFF88C0D0),
        selection = Color(0x553B4252),
        accent = Color(0xFF88C0D0),
        ansi = listOf(
            Color(0xFF3B4252), Color(0xFFBF616A), Color(0xFFA3BE8C), Color(0xFFEBCB8B),
            Color(0xFF81A1C1), Color(0xFFB48EAD), Color(0xFF88C0D0), Color(0xFFE5E9F0),
            Color(0xFF4C566A), Color(0xFFBF616A), Color(0xFFA3BE8C), Color(0xFFEBCB8B),
            Color(0xFF81A1C1), Color(0xFFB48EAD), Color(0xFF8FBCBB), Color(0xFFECEFF4),
        ),
        gradient = listOf(Color(0xFF2E3440), Color(0xFF242933)),
    )

    val Solarized = TerminalPalette(
        name = "Solarized",
        background = Color(0xFF002B36),
        foreground = Color(0xFF839496),
        cursor = Color(0xFF93A1A1),
        selection = Color(0x55073642),
        accent = Color(0xFF268BD2),
        ansi = listOf(
            Color(0xFF073642), Color(0xFFDC322F), Color(0xFF859900), Color(0xFFB58900),
            Color(0xFF268BD2), Color(0xFFD33682), Color(0xFF2AA198), Color(0xFFEEE8D5),
            Color(0xFF002B36), Color(0xFFCB4B16), Color(0xFF586E75), Color(0xFF657B83),
            Color(0xFF839496), Color(0xFF6C71C4), Color(0xFF93A1A1), Color(0xFFFDF6E3),
        ),
        gradient = listOf(Color(0xFF002B36), Color(0xFF001F27)),
    )

    val Gruvbox = TerminalPalette(
        name = "Gruvbox",
        background = Color(0xFF282828),
        foreground = Color(0xFFEBDBB2),
        cursor = Color(0xFFFE8019),
        selection = Color(0x55504040),
        accent = Color(0xFFFABD2F),
        ansi = listOf(
            Color(0xFF282828), Color(0xFFCC241D), Color(0xFF98971A), Color(0xFFD79921),
            Color(0xFF458588), Color(0xFFB16286), Color(0xFF689D6A), Color(0xFFA89984),
            Color(0xFF928374), Color(0xFFFB4934), Color(0xFFB8BB26), Color(0xFFFABD2F),
            Color(0xFF83A598), Color(0xFFD3869B), Color(0xFF8EC07C), Color(0xFFEBDBB2),
        ),
        gradient = listOf(Color(0xFF282828), Color(0xFF1D2021)),
    )

    val Amoled = TerminalPalette(
        name = "AMOLED",
        background = Color(0xFF000000),
        foreground = Color(0xFFEDEDED),
        cursor = Color(0xFF00E5FF),
        selection = Color(0x55303030),
        accent = Color(0xFF00E5FF),
        ansi = listOf(
            Color(0xFF000000), Color(0xFFFF5252), Color(0xFF69F0AE), Color(0xFFFFE57F),
            Color(0xFF40C4FF), Color(0xFFEA80FC), Color(0xFF18FFFF), Color(0xFFEDEDED),
            Color(0xFF616161), Color(0xFFFF8A80), Color(0xFFB9F6CA), Color(0xFFFFFF8D),
            Color(0xFF80D8FF), Color(0xFFF4A9FF), Color(0xFF84FFFF), Color(0xFFFFFFFF),
        ),
        gradient = listOf(Color(0xFF000000), Color(0xFF0A0A0A)),
    )

    val Tokyo = TerminalPalette(
        name = "Tokyo Night",
        background = Color(0xFF1A1B26),
        foreground = Color(0xFFC0CAF5),
        cursor = Color(0xFF7AA2F7),
        selection = Color(0x55283A5F),
        accent = Color(0xFF7AA2F7),
        ansi = listOf(
            Color(0xFF15161E), Color(0xFFF7768E), Color(0xFF9ECE6A), Color(0xFFE0AF68),
            Color(0xFF7AA2F7), Color(0xFFBB9AF7), Color(0xFF7DCFFF), Color(0xFFA9B1D6),
            Color(0xFF414868), Color(0xFFF7768E), Color(0xFF9ECE6A), Color(0xFFE0AF68),
            Color(0xFF7AA2F7), Color(0xFFBB9AF7), Color(0xFF7DCFFF), Color(0xFFC0CAF5),
        ),
        gradient = listOf(Color(0xFF1A1B26), Color(0xFF16161E)),
    )

    val all: List<TerminalPalette> = listOf(Dracula, Nord, Solarized, Gruvbox, Amoled, Tokyo)

    fun byName(name: String): TerminalPalette = all.firstOrNull { it.name == name } ?: Dracula
}
