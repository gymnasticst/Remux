package io.rustterm.term

import android.view.KeyEvent

/**
 * Translates hardware key events (DeX keyboards, USB/BT keyboards, Chromebooks)
 * into the byte sequences a shell expects.
 */
object KeyMapper {

    private const val ESC = "\u001b"

    fun modifiers(event: KeyEvent): Int {
        var m = 1
        if (event.isShiftPressed) m += 1
        if (event.isAltPressed) m += 2
        if (event.isCtrlPressed) m += 4
        return m
    }

    fun map(event: KeyEvent): ByteArray? {
        if (event.action != KeyEvent.ACTION_DOWN) return null
        val m = modifiers(event)
        val seq = when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (m == 1) "\r" else "${ESC}[13;${m}u"
            KeyEvent.KEYCODE_DEL -> if (event.isAltPressed) "${ESC}\u007f" else "\u007f"
            KeyEvent.KEYCODE_FORWARD_DEL -> csiLetter('3', '~', m)
            KeyEvent.KEYCODE_TAB -> if (event.isShiftPressed) "${ESC}[Z" else "\t"
            KeyEvent.KEYCODE_ESCAPE -> ESC
            KeyEvent.KEYCODE_DPAD_UP -> csiLetter('A', null, m)
            KeyEvent.KEYCODE_DPAD_DOWN -> csiLetter('B', null, m)
            KeyEvent.KEYCODE_DPAD_RIGHT -> csiLetter('C', null, m)
            KeyEvent.KEYCODE_DPAD_LEFT -> csiLetter('D', null, m)
            KeyEvent.KEYCODE_MOVE_HOME -> csiLetter('H', null, m)
            KeyEvent.KEYCODE_MOVE_END -> csiLetter('F', null, m)
            KeyEvent.KEYCODE_PAGE_UP -> csiLetter('5', '~', m)
            KeyEvent.KEYCODE_PAGE_DOWN -> csiLetter('6', '~', m)
            KeyEvent.KEYCODE_INSERT -> csiLetter('2', '~', m)
            KeyEvent.KEYCODE_F1 -> csiLetter('P', null, m)
            KeyEvent.KEYCODE_F2 -> csiLetter('Q', null, m)
            KeyEvent.KEYCODE_F3 -> csiLetter('R', null, m)
            KeyEvent.KEYCODE_F4 -> csiLetter('S', null, m)
            KeyEvent.KEYCODE_F5 -> csiLetter('1', '~', m, 15)
            KeyEvent.KEYCODE_F6 -> csiLetter('1', '~', m, 17)
            KeyEvent.KEYCODE_F7 -> csiLetter('1', '~', m, 18)
            KeyEvent.KEYCODE_F8 -> csiLetter('1', '~', m, 19)
            KeyEvent.KEYCODE_F9 -> csiLetter('2', '~', m, 20)
            KeyEvent.KEYCODE_F10 -> csiLetter('2', '~', m, 21)
            KeyEvent.KEYCODE_F11 -> csiLetter('2', '~', m, 23)
            KeyEvent.KEYCODE_F12 -> csiLetter('2', '~', m, 24)
            else -> {
                val unicode = event.unicodeChar
                if (unicode == 0) return null
                val ch = unicode.toChar()
                if (event.isCtrlPressed && ch.isLetter()) {
                    val control = (ch.uppercaseChar().code - 'A'.code + 1)
                    val text = if (event.isAltPressed) "$ESC${control.toChar()}" else control.toChar().toString()
                    return text.toByteArray()
                }
                val text = if (event.isAltPressed) "$ESC$ch" else ch.toString()
                return text.toByteArray()
            }
        }
        return seq.toByteArray()
    }

    private fun csiLetter(letter: Char, suffix: Char?, m: Int, number: Int = 0): String =
        if (m == 1) {
            if (number > 0) "$ESC[$number$suffix" else "$ESC[$letter"
        } else {
            if (number > 0) "$ESC[$number;$m$suffix" else "$ESC[1;$m$letter"
        }

    /** Bytes for the extra key row under the terminal. */
    val extraKeys: List<Pair<String, String>> = listOf(
        "ESC" to "\u001b",
        "TAB" to "\t",
        "CTRL-C" to "\u0003",
        "CTRL-D" to "\u0004",
        "CTRL-L" to "\u000c",
        "CTRL-Z" to "\u001a",
        "↑" to "${ESC}[A",
        "↓" to "${ESC}[B",
        "←" to "${ESC}[D",
        "→" to "${ESC}[C",
        "|" to "|",
        "~" to "~",
        "/" to "/",
        "-" to "-",
    )
}
