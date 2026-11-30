package io.rustterm.config

enum class ClipAction { COPY, PASTE, SELECT_ALL }

/** Which key combinations copy, paste and select all. Pure logic so it can be tested without Android. */
object ClipboardShortcuts {
    /** Ctrl+Shift+C / Ctrl+Shift+V only (the classic terminal convention). */
    const val MODE_TERMINAL = 0

    /** Also Ctrl+V pastes, and Ctrl+C copies when text is selected (otherwise it stays Ctrl+C = interrupt). */
    const val MODE_SMART = 1

    /**
     * [key] is 'c', 'v', 'a' or 'i' (Insert), lower-case, or null for any other key.
     * Returns the action to perform, or null when the key press belongs to the terminal.
     */
    fun decide(mode: Int, key: Char?, ctrl: Boolean, shift: Boolean, alt: Boolean, meta: Boolean, hasSelection: Boolean): ClipAction? {
        if (key == null || alt) return null
        if (key == 'i') {
            if (ctrl && !shift) return ClipAction.COPY
            if (shift && !ctrl) return ClipAction.PASTE
            return null
        }
        val letter = when (key) {
            'c' -> ClipAction.COPY
            'v' -> ClipAction.PASTE
            'a' -> ClipAction.SELECT_ALL
            else -> return null
        }
        if (meta && !ctrl) return letter // Win / Cmd key
        if (ctrl && shift) return letter
        if (ctrl && !shift && mode == MODE_SMART) {
            return when (letter) {
                ClipAction.PASTE -> ClipAction.PASTE
                ClipAction.COPY -> if (hasSelection) ClipAction.COPY else null
                ClipAction.SELECT_ALL -> null
            }
        }
        return null
    }
}
