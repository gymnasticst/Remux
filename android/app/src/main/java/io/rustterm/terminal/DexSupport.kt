package io.rustterm.terminal

import android.content.res.Configuration

object DexSupport {
    /** Samsung DeX detection as documented by Samsung (reflection, since the fields are not in the public SDK). */
    fun isDex(config: Configuration): Boolean = try {
        val cls = config.javaClass
        cls.getField("semDesktopModeEnabled").getInt(config) ==
            cls.getField("SEM_DESKTOP_MODE_ENABLED").getInt(cls)
    } catch (e: Throwable) {
        false
    }

    fun hasHardwareKeyboard(config: Configuration): Boolean =
        config.keyboard != Configuration.KEYBOARD_NOKEYS
}
