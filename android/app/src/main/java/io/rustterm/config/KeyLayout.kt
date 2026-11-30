package io.rustterm.config

/** Key ids shared with the native core (see native/term-core/src/key.rs). */
object KeyIds {
    const val CHAR = 0
    const val ENTER = 1
    const val TAB = 2
    const val BACKSPACE = 3
    const val ESC = 4
    const val UP = 5
    const val DOWN = 6
    const val RIGHT = 7
    const val LEFT = 8
    const val HOME = 9
    const val END = 10
    const val PGUP = 11
    const val PGDN = 12
    const val INS = 13
    const val DEL = 14
    const val F1 = 20
}

enum class KeyKind { SPECIAL, TEXT, CTRL, ALT, COPY, PASTE, SELECT_ALL, COMBO, KEYBOARD }

class KeySpec(
    val label: String,
    val kind: KeyKind,
    val code: Int = 0,
    val text: String = "",
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val repeat: Boolean = false,
)

/**
 * The on-screen extra keys are described by a small text format so users can edit them:
 * rows are separated by new lines, keys by spaces.
 *
 * Names: ESC TAB ENTER BKSP DEL INS HOME END PGUP PGDN UP DOWN LEFT RIGHT F1..F12 CTRL ALT COPY PASTE SELALL KBD.
 * `C-x` sends Ctrl+x, `A-x` sends Alt+x, `C-A-x` both; any other token is typed as text (`/`, `|`, `->`, ...).
 */
object KeyLayout {
    const val DEFAULT = "ESC / - | HOME UP END PGUP\nTAB CTRL ALT ~ LEFT DOWN RIGHT PGDN"
    const val MAX_ROWS = 4
    const val MAX_KEYS_PER_ROW = 12

    private val special = mapOf(
        "ESC" to (KeyIds.ESC to "ESC"), "TAB" to (KeyIds.TAB to "TAB"), "ENTER" to (KeyIds.ENTER to "⏎"),
        "RET" to (KeyIds.ENTER to "⏎"), "BKSP" to (KeyIds.BACKSPACE to "⌫"), "BS" to (KeyIds.BACKSPACE to "⌫"),
        "DEL" to (KeyIds.DEL to "DEL"), "INS" to (KeyIds.INS to "INS"), "HOME" to (KeyIds.HOME to "HOME"),
        "END" to (KeyIds.END to "END"), "PGUP" to (KeyIds.PGUP to "PGUP"), "PGDN" to (KeyIds.PGDN to "PGDN"),
        "UP" to (KeyIds.UP to "↑"), "DOWN" to (KeyIds.DOWN to "↓"), "LEFT" to (KeyIds.LEFT to "←"),
        "RIGHT" to (KeyIds.RIGHT to "→"),
    )
    private val repeating = setOf(KeyIds.UP, KeyIds.DOWN, KeyIds.LEFT, KeyIds.RIGHT, KeyIds.PGUP, KeyIds.PGDN, KeyIds.BACKSPACE, KeyIds.DEL)

    fun parseToken(token: String): KeySpec {
        val up = token.uppercase()
        special[up]?.let { (code, label) -> return KeySpec(label, KeyKind.SPECIAL, code, repeat = code in repeating) }
        Regex("^F([1-9]|1[0-2])$").find(up)?.let { return KeySpec(up, KeyKind.SPECIAL, KeyIds.F1 + it.groupValues[1].toInt() - 1) }
        when (up) {
            "CTRL" -> return KeySpec("CTRL", KeyKind.CTRL)
            "ALT" -> return KeySpec("ALT", KeyKind.ALT)
            "COPY" -> return KeySpec("COPY", KeyKind.COPY)
            "PASTE" -> return KeySpec("PASTE", KeyKind.PASTE)
            "SELALL" -> return KeySpec("ALL", KeyKind.SELECT_ALL)
            "KBD" -> return KeySpec("KBD", KeyKind.KEYBOARD)
        }
        // C-x, A-x, C-A-x, ^x
        Regex("^((?:[CcAa]-)+)(.)$").find(token)?.let { m ->
            val prefix = m.groupValues[1].uppercase()
            val ch = m.groupValues[2]
            val ctrl = prefix.contains("C-")
            val alt = prefix.contains("A-")
            val label = (if (ctrl && !alt) "^" + ch.uppercase() else (if (ctrl) "C-" else "") + (if (alt) "A-" else "") + ch)
            return KeySpec(label, KeyKind.COMBO, text = ch, ctrl = ctrl, alt = alt)
        }
        if (token.length == 2 && token[0] == '^') return KeySpec("^" + token[1].uppercase(), KeyKind.COMBO, text = token[1].toString(), ctrl = true)
        return KeySpec(token, KeyKind.TEXT, text = token)
    }

    fun parse(spec: String): List<List<KeySpec>> =
        spec.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            line.split(Regex("\\s+")).filter { it.isNotEmpty() }.map { parseToken(it) }
        }

    /** Null when the layout is acceptable, otherwise a message for the user. */
    fun validate(spec: String): String? {
        val rows = parse(spec)
        if (rows.isEmpty()) return "Add at least one key"
        if (rows.size > MAX_ROWS) return "At most $MAX_ROWS rows"
        rows.forEachIndexed { i, r -> if (r.size > MAX_KEYS_PER_ROW) return "Row ${i + 1} has ${r.size} keys; the limit is $MAX_KEYS_PER_ROW" }
        return null
    }
}
