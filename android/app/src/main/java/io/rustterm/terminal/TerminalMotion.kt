package io.rustterm.terminal

import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.animation.DecelerateInterpolator

/** Small UI-only transitions; never slows the terminal renderer or the PRoot process. */
object TerminalMotion {
    fun enabled(context: Context): Boolean =
        Prefs.animations(context) && ValueAnimator.areAnimatorsEnabled()

    /** Cancel safely on rapid tab changes; always restore full opacity before attaching a session. */
    fun reset(view: View) {
        view.animate().cancel()
        view.alpha = 1f
        view.translationX = 0f
    }

    fun onSessionChanged(view: View, animate: Boolean) {
        reset(view)
        if (!animate || !view.isAttachedToWindow) return
        view.alpha = 0.82f
        view.translationX = Ui.dp(view.context, 6f)
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(145L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }
}
