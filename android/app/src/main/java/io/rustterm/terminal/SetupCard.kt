package io.rustterm.terminal

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import io.rustterm.distro.DistroCatalog
import io.rustterm.distro.DistroDef
import io.rustterm.distro.Progress
import io.rustterm.distro.Stage
import java.util.Locale

/** A LinearLayout that never grows wider than [maxWidthPx] (keeps the card tidy on tablets and in DeX). */
private class MaxWidthLinearLayout(context: Context, private val maxWidthPx: Int) : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val spec = if (w > maxWidthPx) MeasureSpec.makeMeasureSpec(maxWidthPx, MeasureSpec.EXACTLY) else widthMeasureSpec
        super.onMeasure(spec, heightMeasureSpec)
    }
}

/**
 * Full-area overlay that offers to install the Linux environment, shows download progress and reports errors.
 * It swallows touches so the terminal underneath cannot be used while it is visible.
 */
class SetupCard(context: Context) : FrameLayout(context) {
    private fun tr(s: String): String = L10n.t(context, s)

    var onInstall: ((DistroDef) -> Unit)? = null
    var onSkip: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private val title = TextView(context)
    private val body = TextView(context)
    private val status = TextView(context)
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    private val primary = TextView(context)
    private val secondary = TextView(context)
    private val iconView = ImageView(context)
    private var hasProot = false
    private val selectedDef: DistroDef get() = DistroCatalog.byId("ubuntu")
    private var primaryAction: (() -> Unit)? = null
    private var secondaryAction: (() -> Unit)? = null

    init {
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setBackgroundColor(0xE61A1B26.toInt())
        val card = MaxWidthLinearLayout(context, Ui.dpi(context, 420f)).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dpi(context, 24f)
            setPadding(p, p, p, p)
            background = Ui.rounded(Ui.SURFACE, Ui.dp(context, 22f))
        }
        iconView.setImageDrawable(Ui.tinted(context, R.drawable.ic_terminal, Ui.ACCENT))
        card.addView(iconView, LinearLayout.LayoutParams(Ui.dpi(context, 32f), Ui.dpi(context, 32f)))

        title.apply {
            textSize = 20f
            setTextColor(Ui.TEXT)
            typeface = Ui.mono(context).bold
        }
        card.addView(title, lp(top = 14f))

        body.apply {
            textSize = 14f
            setLineSpacing(0f, 1.25f)
            setTextColor(0xFF9AA5CE.toInt())
        }
        card.addView(body, lp(top = 10f))

        status.apply {
            textSize = 13f
            setTextColor(Ui.TEXT)
            typeface = Ui.mono(context).regular
        }
        card.addView(status, lp(top = 18f))

        bar.apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(Ui.DIVIDER)
        }
        card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpi(context, 6f)).apply {
            topMargin = Ui.dpi(context, 10f)
        })

        styleButton(primary, true)
        styleButton(secondary, false)
        primary.setOnClickListener { primaryAction?.invoke() }
        secondary.setOnClickListener { secondaryAction?.invoke() }
        card.addView(primary, button(top = 22f))
        card.addView(secondary, button(top = 8f))

        addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            val m = Ui.dpi(context, 20f)
            setMargins(m, m, m, m)
        })
    }

    private fun lp(top: Float) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dpi(context, top)
        }

    private fun button(top: Float) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpi(context, 48f)).apply {
            topMargin = Ui.dpi(context, top)
        }

    private fun styleButton(v: TextView, filled: Boolean) {
        val r = Ui.dp(context, 14f)
        v.gravity = Gravity.CENTER
        v.textSize = 15f
        v.typeface = Ui.mono(context).bold
        v.isClickable = true
        v.isFocusable = true
        v.setTextColor(if (filled) Ui.BAR else Ui.TEXT)
        v.background = Ui.ripple(Ui.rounded(if (filled) Ui.ACCENT else Color.TRANSPARENT, r), r, if (filled) 0x33000000 else Ui.RIPPLE)
    }

    private fun setButtons(p: String?, pa: (() -> Unit)?, s: String?, sa: (() -> Unit)?) {
        primary.visibility = if (p == null) View.GONE else View.VISIBLE
        secondary.visibility = if (s == null) View.GONE else View.VISIBLE
        primary.text = p
        secondary.text = s
        primaryAction = pa
        secondaryAction = sa
    }

    fun showIntro(hasProot: Boolean) {
        this.hasProot = hasProot
        visibility = View.VISIBLE
        status.visibility = View.GONE
        bar.visibility = View.GONE
        styleButton(primary, true)
        refreshIntro()
    }

    private fun refreshIntro() {
        val def = selectedDef
        val installed = Distro.isInstalled(context, def)
        title.text = "Ubuntu 24.04 LTS · ARM64"
        body.text = when {
            !hasProot -> tr("This APK has no PRoot binary. Linux cannot run; the Android shell is available.")
            installed -> "Ubuntu ${def.release} уже установлена. Откройте терминал."
            BuildConfig.RUSTTERM_FULL_BUNDLE ->
                "Полный образ Ubuntu ${def.release} ARM64 и 49 компонентов встроен в APK. " +
                    "После проверки SHA-256 образ распаковывается без сетевой установки пакетов. " +
                    "Для распаковки потребуется дополнительное свободное место. " +
                    "AI-ключи и OAuth подключаются пользователем отдельно."
            else -> "Будет загружена Ubuntu ${def.release} (ARM64) из официального источника. " +
                "Около ${def.approxDownloadMb} МБ для скачивания и ${def.approxDiskMb} МБ на диске. " +
                "Ubuntu и инструменты устанавливаются в первой вкладке терминала с отображением прогресса."
        }
        setButtons(
            if (hasProot) (if (installed) "Открыть Ubuntu" else "Установить Ubuntu") else null,
            { onInstall?.invoke(selectedDef) },
            tr("Use the Android shell"), { onSkip?.invoke() },
        )
    }

    fun showProgress(p: Progress) {
        visibility = View.VISIBLE
        title.text = "Установка Ubuntu"
        body.text = "Установка Ubuntu ARM64 и инструментов выполняется в первой вкладке с сохранением отчёта."
        status.visibility = View.VISIBLE
        bar.visibility = View.VISIBLE
        status.text = when (p.stage) {
            Stage.INDEX -> tr("Contacting the mirror…")
            Stage.DOWNLOAD -> if (BuildConfig.RUSTTERM_FULL_BUNDLE) "Копирование из APK  ${mb(p.done)}"
            else if (p.total > 0) "Downloading  ${mb(p.done)} / ${mb(p.total)}" else "Downloading  ${mb(p.done)}"
            Stage.VERIFY -> tr("Verifying checksum…")
            Stage.EXTRACT -> p.message
            Stage.CONFIGURE -> tr("Configuring…")
            Stage.DONE -> tr("Done")
        }
        val indeterminate = !(p.stage == Stage.DOWNLOAD && p.total > 0)
        bar.isIndeterminate = indeterminate
        if (!indeterminate) bar.progress = (p.done * 1000 / p.total).toInt().coerceIn(0, 1000)
        setButtons(tr("Cancel"), { onCancel?.invoke() }, null, null)
        primary.background = Ui.ripple(Ui.rounded(Ui.SURFACE_HI, Ui.dp(context, 14f)), Ui.dp(context, 14f))
        primary.setTextColor(Ui.TEXT)
    }

    fun showError(message: String, retry: () -> Unit) {
        visibility = View.VISIBLE
        title.text = tr("Installation failed")
        body.text = message
        status.visibility = View.GONE
        bar.visibility = View.GONE
        styleButton(primary, true)
        setButtons(tr("Try again"), retry, tr("Use the Android shell only"), { onSkip?.invoke() })
    }

    fun hide() {
        visibility = View.GONE
        styleButton(primary, true)
    }

    private fun mb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
}
