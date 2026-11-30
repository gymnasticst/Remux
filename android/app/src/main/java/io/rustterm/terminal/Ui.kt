package io.rustterm.terminal

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.view.WindowInsetsController
import android.widget.ImageView
import io.rustterm.config.ThemeDef
import io.rustterm.config.Themes

/** Colours (from the active theme), shapes and the interface font shared by every screen. */
object Ui {
    var theme: ThemeDef = Themes.amoled
        private set

    /** Reads the saved theme; call at the start of every Activity before building views. */
    fun apply(ctx: Context) {
        theme = Prefs.theme(ctx)
        Palette.apply(theme)
    }

    val BG get() = theme.bg
    val BAR get() = theme.bar
    val SURFACE get() = theme.surface
    val SURFACE_HI get() = theme.surfaceHi
    val ACCENT get() = theme.accent
    val TEXT get() = theme.text
    val MUTED get() = theme.muted
    val DIVIDER get() = theme.divider
    val RIPPLE get() = (theme.accent and 0x00FFFFFF) or 0x33000000

    /** Text colour on top of an accent-coloured button. */
    val ON_ACCENT get() = if (Themes.contrast(theme.accent, theme.bar) > Themes.contrast(theme.accent, theme.text)) theme.bar else theme.text

    fun dp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density
    fun dpi(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(color: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
        }

    /** Ripple over [content] clipped to a rounded rectangle of [radiusPx] (or unbounded if null). */
    fun ripple(content: Drawable?, radiusPx: Float?, color: Int = RIPPLE): RippleDrawable {
        val mask = if (radiusPx != null) rounded(0xFFFFFFFF.toInt(), radiusPx) else null
        return RippleDrawable(ColorStateList.valueOf(color), content, mask)
    }

    fun tinted(ctx: Context, res: Int, color: Int): Drawable? =
        ctx.getDrawable(res)?.mutate()?.also { it.setTint(color) }

    fun iconButton(ctx: Context, res: Int, tint: Int = TEXT, sizeDp: Float = 40f, iconDp: Float = 22f): ImageView =
        ImageView(ctx).apply {
            setImageDrawable(tinted(ctx, res, tint))
            val pad = dpi(ctx, (sizeDp - iconDp) / 2f)
            setPadding(pad, pad, pad, pad)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ripple(null, null)
            isClickable = true
            isFocusable = true
            minimumWidth = dpi(ctx, sizeDp)
            minimumHeight = dpi(ctx, sizeDp)
        }

    class Fonts(val regular: Typeface, val bold: Typeface, val italic: Typeface, val boldItalic: Typeface)

    private var uiFonts: Fonts? = null

    /** The fixed interface font (JetBrains Mono); the terminal font is chosen in Settings, see [FontCatalog]. */
    fun mono(ctx: Context): Fonts {
        uiFonts?.let { return it }
        val f = FontCatalog.loadFamily(ctx, "jetbrains")
        uiFonts = f
        return f
    }

    /** Window background, system bar colours and icon contrast for the current theme. */
    fun styleWindow(a: Activity) {
        val w = a.window
        w.setBackgroundDrawable(ColorDrawable(BAR))
        w.statusBarColor = Color.TRANSPARENT
        w.navigationBarColor = if (Build.VERSION.SDK_INT >= 29) Color.TRANSPARENT else BAR
        val light = !theme.dark
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val appearance = if (light) mask else 0

            // PhoneWindow.getInsetsController() dereferences its DecorView before
            // it exists on Android 13. A null-safe call on w.insetsController
            // still crashes because the getter throws before returning null.
            // Access the actual view only after it has been attached to a window.
            val decor = w.decorView
            fun applyAppearance(v: View) {
                v.windowInsetsController?.setSystemBarsAppearance(appearance, mask)
            }
            if (decor.isAttachedToWindow) {
                applyAppearance(decor)
            } else {
                decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        applyAppearance(v)
                        v.removeOnAttachStateChangeListener(this)
                    }

                    override fun onViewDetachedFromWindow(v: View) = Unit
                })
            }
        } else {
            @Suppress("DEPRECATION")
            var flags = w.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            val lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or (if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
            flags = if (light) flags or lightFlags else flags and lightFlags.inv()
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = flags
        }
    }
}
