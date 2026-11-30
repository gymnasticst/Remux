package io.rustterm.terminal

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.rustterm.config.KeyLayout
import io.rustterm.config.ThemeDef
import io.rustterm.config.Themes
import java.util.Locale

/** Appearance, text, cursor, keyboard/mouse and terminal settings. Changes apply immediately. */
class SettingsActivity : Activity() {
    private fun tr(s: String): String = L10n.t(this, s)


    private lateinit var content: LinearLayout
    private lateinit var preview: ThemePreview

    private fun dp(v: Float) = Ui.dpi(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.apply(this)
        Ui.styleWindow(this)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BAR)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), 0, dp(12f), 0)
        }
        header.addView(
            Ui.iconButton(this, R.drawable.ic_back, Ui.TEXT, 44f, 22f).apply { setOnClickListener { finish() } },
            LinearLayout.LayoutParams(dp(44f), dp(44f)),
        )
        header.addView(TextView(this).apply {
            text = getString(R.string.settings_title)
            textSize = 18f
            setTextColor(Ui.TEXT)
            typeface = Ui.mono(this@SettingsActivity).bold
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6f) })
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)))

        val scroll = ScrollView(this).apply { setBackgroundColor(Ui.BG) }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(12f), dp(12f), dp(28f))
        }
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                insets
            }
        }
        build()
    }

    // ---- building blocks ------------------------------------------------------------------------

    private fun sectionTitle(text: String) {
        content.addView(TextView(this).apply {
            this.text = text.uppercase(Locale.ROOT)
            textSize = 12f
            letterSpacing = 0.08f
            setTextColor(Ui.ACCENT)
            typeface = Ui.mono(this@SettingsActivity).bold
            setPadding(dp(8f), dp(18f), 0, dp(8f))
        })
    }

    private fun card(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(Ui.SURFACE, Ui.dp(this@SettingsActivity, 16f))
        }
        content.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return c
    }

    private fun add(card: LinearLayout, row: View) {
        if (card.childCount > 0) {
            card.addView(
                View(this).apply { setBackgroundColor(Ui.DIVIDER) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(16f); marginEnd = dp(16f) },
            )
        }
        card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun label(title: String, subtitle: String?): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@SettingsActivity).apply {
                text = title
                textSize = 15f
                setTextColor(Ui.TEXT)
            })
            if (subtitle != null) {
                addView(TextView(this@SettingsActivity).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(Ui.MUTED)
                    setPadding(0, dp(2f), 0, 0)
                })
            }
        }

    private fun baseRow(title: String, subtitle: String?, right: View?, onClick: (() -> Unit)?): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56f)
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            if (onClick != null) {
                background = Ui.ripple(null, Ui.dp(this@SettingsActivity, 16f))
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            addView(label(title, subtitle), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (right != null) addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12f) })
        }

    private fun valueText(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13.5f
        setTextColor(Ui.ACCENT)
        gravity = Gravity.END
        maxWidth = dp(190f)
    }

    private fun actionRow(card: LinearLayout, title: String, subtitle: String?, onClick: () -> Unit) =
        add(card, baseRow(title, subtitle, null, onClick))

    private fun choiceRow(card: LinearLayout, title: String, subtitle: String?, options: List<String>, current: Int, onPick: (Int) -> Unit) {
        val value = valueText(options.getOrElse(current) { options[0] })
        var cur = current
        add(card, baseRow(title, subtitle, value) {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(options.toTypedArray(), cur) { d, which ->
                    d.dismiss()
                    cur = which
                    value.text = options[which]
                    onPick(which)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
    }

    private fun switchRow(card: LinearLayout, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
        val sw = Switch(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Ui.ACCENT, Ui.MUTED),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf((Ui.ACCENT and 0x00FFFFFF) or 0x66000000, Ui.DIVIDER),
            )
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        add(card, baseRow(title, subtitle, sw) { sw.toggle() })
    }

    /** A slider with [steps] positions between [min] and [max]. */
    private fun sliderRow(
        card: LinearLayout, title: String, min: Float, max: Float, steps: Int, current: Float,
        format: (Float) -> String, onChange: (Float) -> Unit,
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(12f), dp(16f), dp(6f))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(Ui.TEXT)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = valueText(format(current))
        top.addView(value)
        box.addView(top)
        val bar = SeekBar(this).apply {
            this.max = steps
            progress = (((current - min) / (max - min)) * steps).toInt().coerceIn(0, steps)
            progressTintList = ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(Ui.DIVIDER)
            thumbTintList = ColorStateList.valueOf(Ui.ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    val v = min + (max - min) * p / steps
                    value.text = format(v)
                    if (fromUser) {
                        onChange(v)
                        preview.refresh()
                    }
                }

                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        box.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        add(card, box)
    }

    // ---- content --------------------------------------------------------------------------------

    private fun build() {
        preview = ThemePreview(this)
        content.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // UI language is separate from the guest shell locale.
        sectionTitle(tr("Language"))
        val languages = card()
        val languageOptions = listOf("system", "ru", "en")
        choiceRow(languages, tr("Language"), null,
            listOf(tr("Follow system"), tr("Russian"), tr("English")),
            languageOptions.indexOf(Prefs.language(this)).coerceAtLeast(0)
        ) { index ->
            Prefs.setLanguage(this, languageOptions[index])
            recreate()
        }

        // Appearance
        sectionTitle(tr("Appearance"))
        val look = card()
        add(look, themeChips())
        val customActive = Prefs.hasCustomColors(this)
        actionRow(look, tr("Customize colors"), if (customActive) tr("Custom colors are applied on top of the preset") else tr("Background, cursor, accent, selection and 16 ANSI colors")) { showColorDialog() }

        switchRow(look, tr("Terminal animations"), tr("Smooth tab changes without slowing command output; follows Android animation settings"), Prefs.animations(this)) { Prefs.setAnimations(this, it) }
        switchRow(look, "Текстовое приветствие", "Статический текст в интерактивной оболочке; без изображения", Prefs.terminalGreeting(this)) { Prefs.setTerminalGreeting(this, it) }
        switchRow(look, "Цветной вывод", "ANSI-цвета, цветные подсказки shell и совместимые программы", Prefs.colorfulOutput(this)) { Prefs.setColorfulOutput(this, it) }
        switchRow(look, "Компактный прогресс установки", "Этап, компонент, реальные проценты; полный вывод в журнале", Prefs.compactProgress(this)) { Prefs.setCompactProgress(this, it) }

        // Text
        sectionTitle(tr("Text"))
        val text = card()
        val families = FontCatalog.families.filter { it.id != "custom" || FontCatalog.hasCustom(this) }
        val names = families.map { if (it.id == "custom") tr("Imported font") else it.name } + tr("Import font file…")
        choiceRow(text, tr("Font"), tr("Monospace fonts only"), names, families.indexOfFirst { it.id == Prefs.fontId(this) }.coerceAtLeast(0)) { i ->
            if (i == families.size) {
                pickFont()
            } else {
                Prefs.setFontId(this, families[i].id)
                preview.refresh()
            }
        }
        sliderRow(text, tr("Text size"), 0.6f, 2.4f, 36, Prefs.fontScale(this), { String.format(Locale.US, "%.0f sp", 13f * it) }) { Prefs.setFontScale(this, it) }
        sliderRow(text, tr("Line height"), 0.8f, 1.6f, 16, Prefs.lineHeight(this), { String.format(Locale.US, "%.2f×", it) }) { Prefs.setLineHeight(this, it) }
        switchRow(text, tr("Ligatures"), tr("-> => != become single glyphs in JetBrains Mono and Fira Code"), Prefs.ligatures(this)) {
            Prefs.setLigatures(this, it)
            preview.refresh()
        }
        switchRow(text, tr("Bold text uses bright colors"), null, Prefs.boldBright(this)) {
            Prefs.setBoldBright(this, it)
            preview.refresh()
        }

        // Cursor
        sectionTitle(tr("Cursor"))
        val cursor = card()
        choiceRow(cursor, tr("Style"), tr("\"Program default\" follows what vim and shells ask for"), listOf(tr("Program default"), tr("Block"), tr("Underline"), tr("Bar")), Prefs.cursorStyle(this)) {
            Prefs.setCursorStyle(this, it)
            preview.refresh()
        }
        choiceRow(cursor, tr("Blinking"), null, listOf(tr("Program default"), tr("Blinking"), tr("Steady")), Prefs.cursorBlink(this)) { Prefs.setCursorBlink(this, it) }

        // Keyboard and mouse
        sectionTitle(tr("Keyboard and mouse"))
        val kb = card()
        choiceRow(
            kb, tr("Copy and paste shortcuts"), tr("Ctrl+Insert, Shift+Insert and the Win key (Meta+C / Meta+V) always work"),
            listOf(tr("Terminal: Ctrl+Shift+C / V"), tr("Smart: also Ctrl+C and Ctrl+V")), Prefs.copyMode(this),
        ) { Prefs.setCopyMode(this, it) }
        choiceRow(
            kb, tr("Right click"), tr("Works inside programs that use the mouse too (tmux, vim). Shift+right click sends it to the program."),
            listOf(tr("Context menu"), tr("Paste")), Prefs.rightClick(this),
        ) { Prefs.setRightClick(this, it) }
        switchRow(kb, tr("Programs can set the clipboard"), tr("Lets tmux and vim copy to Android (OSC 52)"), Prefs.osc52(this)) { Prefs.setOsc52(this, it) }
        switchRow(kb, tr("Tap clicks inside programs"), tr("A tap sends a mouse click to programs that use the mouse"), Prefs.touchClicks(this)) { Prefs.setTouchClicks(this, it) }
        switchRow(kb, tr("Copy on select (mouse)"), tr("Releasing the mouse after dragging copies the selection"), Prefs.autoCopy(this)) { Prefs.setAutoCopy(this, it) }
        switchRow(kb, tr("Haptic feedback on keys"), null, Prefs.haptics(this)) { Prefs.setHaptics(this, it) }
        choiceRow(kb, tr("Extra keys bar"), tr("Auto hides it with a hardware keyboard and in DeX"), listOf(tr("Auto"), tr("Always show"), tr("Never show")), Prefs.keysMode(this)) { Prefs.setKeysMode(this, it) }
        val rows = KeyLayout.parse(Prefs.keysLayout(this))
        actionRow(kb, tr("Extra keys layout"), "${rows.size} rows, ${rows.sumOf { it.size }} keys") { showKeysDialog() }

        // Linux and storage
        sectionTitle(tr("Linux and storage"))
        val linux = card()
        val installedDef = Distro.selected(this).takeIf { Distro.isInstalled(this, it) }
        if (installedDef != null) {
            val def = installedDef
            actionRow(linux, "${def.title} ${def.release}",
                "Установлен. Автоматически открывается в RustTerm.") {
                finishWith("select", def.id)
            }
            actionRow(linux, "Reinstall ${def.title}", "Re-downloads the selected Linux (deletes its packages and home)") {
                confirm("Reinstall ${def.title}?", "This will delete the selected Linux installation and its home directory.", "Reinstall") {
                    finishWith("reinstall", def.id)
                }
            }
            actionRow(linux, "Remove ${def.title}", "Deletes the selected Linux installation") {
                confirm("Remove ${def.title}?", "Everything inside ${def.title} will be deleted.", "Remove") {
                    finishWith("remove", def.id)
                }
            }
        } else {
            actionRow(linux, "Установить Ubuntu 24.04 LTS", "Загрузка Ubuntu ARM64 из официального образа") {
                finishWith("install")
            }
        }
        val access = StorageSetup.hasAccess(this)
        actionRow(
            linux, tr("Shared storage"),
            if (access) "Access granted. ~/storage has links to Downloads, DCIM, Pictures, Music, Movies and Documents."
            else "Not set up. Run setup-storage in a terminal, or tap here.",
        ) { finishWith("storage") }

        // Global Ubuntu RustTerm maintenance, with no project-specific setup screen.
        // was retired: OpenCode, agents and MCP are installed globally.
        sectionTitle("RustTerm · OpenCode · MCP")
        val toolsCard = card()
        if (installedDef != null) {
            actionRow(toolsCard, "Управление RustTerm", "Интерактивное меню: статус, диагностика, обновления, откат и резервные копии") {
                finishWith("rustterm_menu", installedDef.id)
            }
            actionRow(toolsCard, "Повторить неудавшуюся установку", "Установить только отсутствующие или повреждённые компоненты") {
                finishWith("rustterm_retry", installedDef.id)
            }
            actionRow(toolsCard, "Проверить обновления", "Открыть журнал обновлений в отдельной вкладке") {
                finishWith("rustterm_update", installedDef.id)
            }
            actionRow(toolsCard, "Обслуживание системных пакетов Ubuntu", "Только после закрытия всех терминальных сессий; работающие процессы не завершаются принудительно") {
                finishWith("rustterm_system_update", installedDef.id)
            }
            actionRow(toolsCard, "Состояние инструментов", "Проверить все компоненты управляемой Ubuntu") {
                finishWith("rustterm_status", installedDef.id)
            }
            actionRow(toolsCard, "Полная диагностика", "Проверить OpenCode, MCP, инструменты и архитектуру ARM64") {
                finishWith("rustterm_doctor", installedDef.id)
            }
            actionRow(toolsCard, "Резервные копии", "Выбор полной/выборочной копии, private/shared/SAF, шифрование и проверка") {
                finishWith("rustterm_backup", installedDef.id)
            }
            actionRow(toolsCard, "Хранение журналов", "Автоматическая очистка после 30 дней или при превышении 500 МБ") {
                finishWith("rustterm_logs", installedDef.id)
            }
            actionRow(toolsCard, "Журналы установки", "Подробный вывод команд доступен в /var/log/rustterm") {
                finishWith("rustterm_logs", installedDef.id)
            }
            actionRow(toolsCard, "OpenCode · Orchestrator", "Глобальный OpenCode; авторизация провайдеров через /connect") {
                finishWith("rustterm_opencode", installedDef.id)
            }
            actionRow(toolsCard, "Ручная миграция Ubuntu", "Требуется резервное копирование и отдельное подтверждение; не выполняется автоматически") {
                confirm("Ручная миграция", "Перед изменением существующей Ubuntu мастер предложит резервную копию, расположение и шифрование. Продолжить?", "Открыть мастер") {
                    finishWith("rustterm_migrate", installedDef.id)
                }
            }
        } else {
            actionRow(toolsCard, "RustTerm installer", "Ubuntu 24.04 ARM64 установится автоматически в первой вкладке") {
                Toast.makeText(this, "Сначала установите Ubuntu", Toast.LENGTH_LONG).show()
            }
        }

        // Terminal
        sectionTitle(tr("Terminal"))
        val term = card()
        choiceRow(term, tr("Bell"), null, listOf(tr("Nothing"), tr("Vibrate"), tr("Flash the screen")), Prefs.bell(this)) { Prefs.setBell(this, it) }
        val sizes = listOf(2, 8, 32, 64)
        choiceRow(term, tr("Scrollback"), tr("Applies to new tabs"), sizes.map { "$it MB" }, sizes.indexOf(Prefs.scrollbackMb(this)).coerceAtLeast(1)) { Prefs.setScrollbackMb(this, sizes[it]) }
        switchRow(term, tr("Keep screen on"), null, Prefs.keepScreenOn(this)) { Prefs.setKeepScreenOn(this, it) }
        switchRow(term, tr("Compatibility mode"), tr("Disables PRoot seccomp acceleration. Try only if Linux fails to start; may break APT on some devices. Applies to new tabs."), Prefs.noSeccomp(this)) { Prefs.setNoSeccomp(this, it) }

        // About
        sectionTitle(tr("About"))
        val about = card()
        actionRow(about, tr("Licenses"), tr("Fonts, proot, Ubuntu")) { showLicenses() }
        actionRow(about, tr("Reset all settings"), tr("Colors, fonts, keys and shortcuts go back to defaults")) {
            AlertDialog.Builder(this)
                .setTitle(tr("Reset all settings?"))
                .setPositiveButton(tr("Reset")) { _, _ ->
                    Prefs.resetAll(this)
                    recreate()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun themeChips(): View {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12f), dp(14f), dp(12f), dp(14f))
        }
        val selected = Prefs.themeId(this)
        for (t in Themes.all) {
            row.addView(chip(t, t.id == selected), LinearLayout.LayoutParams(dp(132f), dp(84f)).apply { marginEnd = dp(10f) })
        }
        scroll.addView(row)
        return scroll
    }

    private fun chip(t: ThemeDef, selected: Boolean): View {
        val r = Ui.dp(this, 14f)
        val box = FrameLayout(this).apply {
            background = Ui.ripple(
                Ui.rounded(t.bg, r).apply { setStroke(dp(if (selected) 2.5f else 1f), if (selected) t.accent else t.divider) },
                r, (t.accent and 0x00FFFFFF) or 0x33000000,
            )
            isClickable = true
            isFocusable = true
            setOnClickListener {
                Prefs.setThemeId(this@SettingsActivity, t.id)
                Prefs.clearCustomColors(this@SettingsActivity)
                recreate()
            }
        }
        box.addView(TextView(this).apply {
            text = t.name
            textSize = 12f
            setTextColor(t.fg)
            typeface = Ui.mono(this@SettingsActivity).bold
            maxLines = 1
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(10f), dp(9f), dp(6f), 0)
        })
        val dots = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in listOf(1, 2, 3, 4, 5, 6)) {
            dots.addView(View(this).apply { background = Ui.rounded(t.ansi[i], dp(7f).toFloat()) }, LinearLayout.LayoutParams(dp(14f), dp(14f)).apply { marginEnd = dp(5f) })
        }
        box.addView(dots, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(10f), 0, 0, dp(10f))
        })
        return box
    }

    private fun finishWith(action: String, distroId: String? = null, toolIds: String? = null) {
        val result = Intent().putExtra("action", action)
        if (distroId != null) result.putExtra("distro_id", distroId)
        if (toolIds != null) result.putExtra("tool_ids", toolIds)
        setResult(RESULT_OK, result)
        finish()
    }

    private fun confirm(title: String, message: String, action: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(action) { _, _ -> onYes() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- dialogs --------------------------------------------------------------------------------

    private fun showColorDialog() {
        val t = Prefs.theme(this)
        val fields = buildList {
            add(Triple(tr("Background"), "bg", t.bg))
            add(Triple(tr("Text"), "fg", t.fg))
            add(Triple(tr("Cursor"), "cursor", t.cursor))
            add(Triple(tr("Accent"), "accent", t.accent))
            add(Triple(tr("Selection"), "selection", t.selection))
            add(Triple(tr("Toolbar"), "bar", t.bar))
            add(Triple(tr("Panel background"), "surface", t.surface))
            add(Triple(tr("Secondary text"), "muted", t.muted))
            val names = listOf("Black", "Red", "Green", "Yellow", "Blue", "Magenta", "Cyan", "White")
            for (i in 0 until 16) {
                val prefix = if (i < 8) "ANSI" else "ANSI bright"
                add(Triple("$prefix ${i % 8} · ${names[i % 8]}", "ansi$i", t.ansi[i]))
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
        }
        val edits = LinkedHashMap<String, EditText>()
        for ((title, key, color) in fields) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48f)
            }
            val swatch = View(this).apply { background = Ui.rounded(color, dp(8f).toFloat()) }
            row.addView(swatch, LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginEnd = dp(8f) })
            row.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTextColor(Ui.TEXT)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val edit = EditText(this).apply {
                setText(Themes.toHex(color))
                typeface = Typeface.MONOSPACE
                textSize = 13f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setSingleLine()
                setSelectAllOnFocus(true)
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun afterTextChanged(e: android.text.Editable?) {
                        Themes.parseHex(e?.toString() ?: "")?.let { swatch.background = Ui.rounded(it, dp(8f).toFloat()) }
                    }
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                })
            }
            edits[key] = edit
            row.addView(edit, LinearLayout.LayoutParams(dp(108f), ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(box)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.63f).toInt())
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(tr("Customize colors"))
            .setView(scroll)
            .setPositiveButton(tr("Apply"), null)
            .setNeutralButton(tr("Reset"), null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = edits.mapValues { Themes.parseHex(it.value.text.toString()) }
                if (parsed.values.any { it == null }) {
                    Toast.makeText(this, tr("Use a colour like #1A1B26"), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val base = Themes.byId(Prefs.themeId(this))
                val changes = LinkedHashMap<String, Int>()
                for ((key, value) in parsed) {
                    val baseValue = when (key) {
                        "bg" -> base.bg
                        "fg" -> base.fg
                        "cursor" -> base.cursor
                        "accent" -> base.accent
                        "selection" -> base.selection
                        "bar" -> base.bar
                        "surface" -> base.surface
                        "muted" -> base.muted
                        else -> base.ansi[key.removePrefix("ansi").toInt()]
                    }
                    // Selection is stored at 40% opacity like the preset, not
                    // made fully opaque by the 6-digit hex editor.
                    val normalized = if (key == "selection")
                        (value!! and 0x00FFFFFF) or 0x66000000
                    else value!!
                    changes[key] = if (normalized == baseValue) 0 else normalized
                }
                Prefs.setCustomColors(this, changes)
                dialog.dismiss()
                recreate()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                Prefs.clearCustomColors(this)
                dialog.dismiss()
                recreate()
            }
        }
        dialog.show()
    }

    private fun showKeysDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
        }
        box.addView(TextView(this).apply {
            text = tr("One row per line, keys separated by spaces.\n") +
                "ESC TAB ENTER BKSP DEL INS HOME END PGUP PGDN UP DOWN LEFT RIGHT F1..F12 CTRL ALT COPY PASTE SELALL KBD\n" +
                "C-c = Ctrl+C, A-x = Alt+X. Anything else is typed as text, e.g. / | ~ ->"
            textSize = 12.5f
        })
        val edit = EditText(this).apply {
            setText(Prefs.keysLayout(this@SettingsActivity))
            typeface = Typeface.MONOSPACE
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            gravity = Gravity.TOP
        }
        box.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })
        val dialog = AlertDialog.Builder(this)
            .setTitle(tr("Extra keys layout"))
            .setView(box)
            .setPositiveButton(tr("Save"), null)
            .setNeutralButton(tr("Default"), null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val err = KeyLayout.validate(edit.text.toString())
                if (err != null) {
                    edit.error = err
                    return@setOnClickListener
                }
                Prefs.setKeysLayout(this, edit.text.toString().trim())
                dialog.dismiss()
                recreate()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { edit.setText(KeyLayout.DEFAULT) }
        }
        dialog.show()
    }

    private fun showLicenses() {
        AlertDialog.Builder(this)
            .setTitle(tr("Licenses"))
            .setMessage(
                "Fonts: JetBrains Mono, Fira Code and Source Code Pro (SIL Open Font License 1.1); Hack (MIT and Bitstream Vera licenses). " +
                    "License texts are in the app's assets/licenses folder.\n\n" +
                    "PRoot (green-green-avk fork): GNU GPL v2, with talloc (LGPL v3) linked statically. Source: github.com/green-green-avk/proot\n\n" +
                    "Ubuntu Base is downloaded from official Ubuntu mirrors; distribution packages retain their respective licenses. " +
                    "Ubuntu is a trademark of Canonical Ltd.; RustTerm is not affiliated with Canonical."
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ---- font import ----------------------------------------------------------------------------

    private fun pickFont() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("font/ttf", "font/otf", "font/sfnt", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream"))
        }
        try {
            startActivityForResult(i, REQ_FONT)
        } catch (e: Exception) {
            Toast.makeText(this, tr("No file picker available"), Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FONT || resultCode != RESULT_OK) {
            if (requestCode == REQ_FONT) recreate()
            return
        }
        val uri: Uri = data?.data ?: return
        val error = FontCatalog.importCustom(this, uri)
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        } else {
            Prefs.setFontId(this, "custom")
            Toast.makeText(this, tr("Font imported"), Toast.LENGTH_SHORT).show()
        }
        recreate()
    }

    companion object {
        private const val REQ_FONT = 71
    }

}
