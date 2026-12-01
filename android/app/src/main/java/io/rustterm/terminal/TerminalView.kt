package io.rustterm.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.ActionMode
import android.view.DragEvent
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import io.rustterm.config.ShellQuote
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

private const val CONT = 0x7FFFFFFF
private const val CLUSTER_BIT = 0x80000000.toInt()
private const val ATTR_BOLD = 1
private const val ATTR_DIM = 2
private const val ATTR_ITALIC = 4
private const val ATTR_UNDERLINE = 8
private const val ATTR_INVERSE = 32
private const val ATTR_HIDDEN = 64
private const val ATTR_STRIKE = 128
private const val HEADER = 16
private val URL_REGEX = Regex("^(https?://[^\\s]+)")

/**
 * Draws the grid snapshot produced by the Rust core and turns keyboard / mouse / touch / IME input
 * into core calls. No terminal logic lives here.
 */
class TerminalView(context: Context) : View(context) {

    var session: TerminalSession? = null
        private set

    var stickyCtrl = false
    var stickyAlt = false
    var onStickyConsumed: (() -> Unit)? = null

    private val dm = resources.displayMetrics
    private val density = dm.density
    private var fonts = FontCatalog.terminal(context)
    private val padX = 8 * density
    private val padY = 4 * density
    private val baseSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, dm)
    private var zoom = Prefs.fontScale(context)
    private var textSizePx = baseSizePx * zoom

    // user settings (see Prefs); reloaded by applySettings()
    private var lineHeight = 1f
    private var ligatures = true
    private var boldBright = true
    private var cursorStyleOverride = 0
    private var cursorBlinkOverride = 0
    private var rightClickMenu = true
    private var autoCopy = true
    private var touchClicks = true
    private var dragActive = false
    private var flashUntil = 0L
    private var ctxX = 0f
    private var ctxY = 0f
    private var imeShown = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var cellW = 10f
    private var cellH = 20f
    private var baseline = 16f
    var gridCols = 80
        private set
    var gridRows = 24
        private set

    private val pending = AtomicBoolean(false)
    private val run = CharArray(2048)

    // last drawn frame (UI thread only)
    private var lastFrame: IntBuffer? = null
    private var lastCols = 0
    private var lastRows = 0
    private var lastSbLen = 0
    private var lastOffset = 0

    // cursor blink
    @Volatile private var cursorOn = true
    private var cursorBlinks = true
    private val blink = object : Runnable {
        override fun run() {
            cursorOn = !cursorOn
            invalidate()
            postDelayed(this, 530)
        }
    }

    // selection (viewport cells)
    private var selActive = false
    private var selAc = 0
    private var selAr = 0
    private var selBc = 0
    private var selBr = 0
    private var selSbLen = 0
    private var selOffset = 0
    private var actionMode: ActionMode? = null
    private var selecting = false
    private var anchorLoC = 0
    private var anchorHiC = 0
    private var anchorRow = 0
    private var mouseSelecting = false
    private var mouseMovedSel = false
    private var lastClickTime = 0L
    private var lastClickCol = -1
    private var lastClickRow = -1
    private var clickCount = 0

    // touch scrolling / gestures
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var scrollAcc = 0f
    private var moved = false
    private var pillDown = false
    private var lastCol = 0
    private var lastRow = 0
    private var heldButton = 0
    private var mouseReported = false
    private val pillRect = RectF()
    private val downIcon by lazy { Ui.tinted(context, R.drawable.ic_down, Ui.TEXT) }
    private val longPress = Runnable { onLongPress() }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setZoom(zoom * detector.scaleFactor)
                return true
            }
        },
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Palette.DEFAULT_BG)
        setOnDragListener { _, e -> onDrag(e) }
        loadSettings()
        updateMetrics()
    }

    private fun loadSettings() {
        // Terminal renderer must follow the same palette as the settings preview.
        Palette.apply(Prefs.theme(context))
        fonts = FontCatalog.terminal(context)
        zoom = Prefs.fontScale(context)
        textSizePx = baseSizePx * zoom
        lineHeight = Prefs.lineHeight(context)
        ligatures = Prefs.ligatures(context)
        boldBright = Prefs.boldBright(context)
        cursorStyleOverride = Prefs.cursorStyle(context)
        cursorBlinkOverride = Prefs.cursorBlink(context)
        rightClickMenu = Prefs.rightClick(context) == 0
        autoCopy = Prefs.autoCopy(context)
        touchClicks = Prefs.touchClicks(context)
        setBackgroundColor(Palette.DEFAULT_BG)
    }

    /** Re-reads theme colours, font, size, cursor and mouse settings. */
    fun applySettings() {
        loadSettings()
        updateMetrics()
        applyGrid()
        updateBlink()
        invalidate()
    }

    // ---- metrics / zoom -------------------------------------------------------------------------

    private fun updateMetrics() {
        paint.typeface = fonts.regular
        paint.textSize = textSizePx
        paint.fontFeatureSettings = if (ligatures) null else "\"liga\" 0, \"calt\" 0"
        cellW = paint.measureText("M")
        val fm = paint.fontMetrics
        val natural = ceil(fm.descent - fm.ascent + fm.leading).coerceAtLeast(1f)
        cellH = ceil(natural * lineHeight).coerceAtLeast(1f)
        baseline = -fm.ascent + (cellH - natural) / 2f
    }

    fun setZoom(z: Float) {
        zoom = z.coerceIn(0.6f, 3f)
        textSizePx = baseSizePx * zoom
        Prefs.setFontScale(context, zoom)
        updateMetrics()
        applyGrid()
        invalidate()
    }

    fun zoomBy(factor: Float) = setZoom(zoom * factor)
    fun resetZoom() = setZoom(1f)

    // ---- session wiring -------------------------------------------------------------------------

    fun attach(s: TerminalSession?) {
        clearSelection()
        session?.onFrame = null
        session = s
        if (s != null) {
            s.onFrame = { requestFrame() }
            applyGrid()
        }
        invalidate()
    }

    private fun applyGrid() {
        if (width <= 0 || height <= 0) return
        gridCols = max(2, ((width - 2 * padX) / cellW).toInt())
        gridRows = max(1, ((height - 2 * padY) / cellH).toInt())
        session?.resize(gridCols, gridRows)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clearSelection()
        applyGrid()
    }

    /** Callable from any thread; coalesces to one redraw per frame and honours synchronized output. */
    private fun requestFrame() {
        cursorOn = true
        if (!pending.compareAndSet(false, true)) return
        val s = session
        if (s != null && s.syncActive()) {
            postDelayed({ pending.set(false); requestFrame() }, 30)
            return
        }
        postInvalidateOnAnimation()
    }

    // ---- lifecycle / blink ----------------------------------------------------------------------

    private fun updateBlink() {
        removeCallbacks(blink)
        cursorOn = true
        if (isAttachedToWindow && hasFocus() && hasWindowFocus() && cursorBlinks) postDelayed(blink, 530)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateBlink()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        removeCallbacks(longPress)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        updateBlink()
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        session?.focus(gainFocus)
        updateBlink()
        invalidate()
    }

    // ---- drawing --------------------------------------------------------------------------------

    private fun fgColor(fgW: Int, bgW: Int, at: Int, defFg: Int, defBg: Int): Int =
        if ((at and ATTR_INVERSE) != 0) Palette.resolve(bgW, defBg, false)
        else Palette.resolve(fgW, defFg, boldBright && (at and ATTR_BOLD) != 0)

    private fun bgColor(fgW: Int, bgW: Int, at: Int, defFg: Int, defBg: Int): Int =
        if ((at and ATTR_INVERSE) != 0) Palette.resolve(fgW, defFg, boldBright && (at and ATTR_BOLD) != 0)
        else Palette.resolve(bgW, defBg, false)

    private fun applyStyle(at: Int, color: Int) {
        val bold = (at and ATTR_BOLD) != 0
        val italic = (at and ATTR_ITALIC) != 0
        paint.typeface = when {
            bold && italic -> fonts.boldItalic
            bold -> fonts.bold
            italic -> fonts.italic
            else -> fonts.regular
        }
        paint.color = if ((at and ATTR_DIM) != 0) (color and 0x00FFFFFF) or (0x99 shl 24) else color
    }

    private fun decorate(canvas: Canvas, at: Int, color: Int, x0: Float, x1: Float, top: Float) {
        if ((at and (ATTR_UNDERLINE or ATTR_STRIKE)) == 0) return
        fillPaint.color = color
        val t = max(1f, cellH / 16f)
        if ((at and ATTR_UNDERLINE) != 0) {
            canvas.drawRect(x0, top + baseline + t, x1, top + baseline + 2 * t, fillPaint)
        }
        if ((at and ATTR_STRIKE) != 0) {
            canvas.drawRect(x0, top + cellH * 0.5f, x1, top + cellH * 0.5f + t, fillPaint)
        }
    }

    private fun cellText(s: TerminalSession, ch: Int): String = when {
        (ch and CLUSTER_BIT) != 0 -> s.clusterText(ch and CLUSTER_BIT.inv())
        ch in 0..0x10FFFF -> String(Character.toChars(ch))
        else -> ""
    }

    override fun onDraw(canvas: Canvas) {
        pending.set(false)
        canvas.drawColor(Palette.DEFAULT_BG)
        val s = session ?: return
        val f = s.snapshot() ?: return
        val cols = f.get(1)
        val rows = f.get(2)
        if (cols <= 0 || rows <= 0 || cols > 1000 || rows > 1000) return
        val flags = f.get(5)
        val offset = f.get(7)
        val sbLen = f.get(8)
        val shape = f.get(9)
        lastFrame = f
        lastCols = cols
        lastRows = rows
        lastSbLen = sbLen
        lastOffset = offset
        if (selActive && (sbLen != selSbLen || offset != selOffset)) clearSelection()
        val blinking = when (cursorBlinkOverride) {
            1 -> true
            2 -> false
            else -> shape == 0 || shape == 1 || shape == 3 || shape == 5
        }
        val kind = when (cursorStyleOverride) {
            1 -> 0
            2 -> 1
            3 -> 2
            else -> when (shape) {
                3, 4 -> 1
                5, 6 -> 2
                else -> 0
            }
        }
        if (blinking != cursorBlinks) {
            cursorBlinks = blinking
            updateBlink()
        }

        val reverse = (flags and 64) != 0
        val defFg = if (reverse) Palette.DEFAULT_BG else Palette.DEFAULT_FG
        val defBg = if (reverse) Palette.DEFAULT_FG else Palette.DEFAULT_BG
        if (reverse) canvas.drawColor(defBg)
        val cells = HEADER + rows
        paint.textSize = textSizePx

        canvas.save()
        canvas.translate(padX, padY)

        // Backgrounds, merged into runs.
        for (y in 0 until rows) {
            val top = y * cellH
            var x = 0
            while (x < cols) {
                val b = cells + (y * cols + x) * 4
                val bg = bgColor(f.get(b + 1), f.get(b + 2), f.get(b + 3) and 0xFFFF, defFg, defBg)
                var x2 = x + 1
                while (x2 < cols) {
                    val b2 = cells + (y * cols + x2) * 4
                    if (bgColor(f.get(b2 + 1), f.get(b2 + 2), f.get(b2 + 3) and 0xFFFF, defFg, defBg) != bg) break
                    x2++
                }
                if (bg != defBg) {
                    fillPaint.color = bg
                    canvas.drawRect(x * cellW, top, x2 * cellW, top + cellH, fillPaint)
                }
                x = x2
            }
        }

        // Selection highlight.
        if (selActive) {
            val (c0, r0, c1, r1) = selectionBounds()
            fillPaint.color = Palette.SELECTION
            for (y in r0..r1) {
                if (y !in 0 until rows) continue
                val xa = if (y == r0) c0 else 0
                val xb = if (y == r1) c1 else cols - 1
                canvas.drawRect(xa * cellW, y * cellH, (xb + 1) * cellW, (y + 1) * cellH, fillPaint)
            }
        }

        // Text: ASCII is batched into runs of identical style, everything else is drawn per cell.
        for (y in 0 until rows) {
            val top = y * cellH
            val baseY = top + baseline
            var x = 0
            while (x < cols) {
                val b = cells + (y * cols + x) * 4
                val ch = f.get(b)
                val attrWord = f.get(b + 3)
                val at = (attrWord and 0xFFFF) or (if ((attrWord ushr 16) != 0) ATTR_UNDERLINE else 0)
                val deco = (at and (ATTR_UNDERLINE or ATTR_STRIKE)) != 0
                if (ch == CONT || (ch == 0x20 && !deco) || (at and ATTR_HIDDEN) != 0) {
                    x++
                    continue
                }
                val fgW = f.get(b + 1)
                val bgW = f.get(b + 2)
                val color = fgColor(fgW, bgW, at, defFg, defBg)
                applyStyle(at, color)
                if (ch in 0x20..0x7E) {
                    var n = 0
                    run[n++] = ch.toChar()
                    var x2 = x + 1
                    while (x2 < cols && n < run.size) {
                        val b2 = cells + (y * cols + x2) * 4
                        val c2 = f.get(b2)
                        val a2 = f.get(b2 + 3)
                        val at2 = (a2 and 0xFFFF) or (if ((a2 ushr 16) != 0) ATTR_UNDERLINE else 0)
                        if (c2 in 0x20..0x7E && f.get(b2 + 1) == fgW && f.get(b2 + 2) == bgW && at2 == at) {
                            run[n++] = c2.toChar()
                            x2++
                        } else {
                            break
                        }
                    }
                    canvas.drawText(run, 0, n, x * cellW, baseY, paint)
                    decorate(canvas, at, color, x * cellW, x2 * cellW, top)
                    x = x2
                } else {
                    val text = cellText(s, ch)
                    val wide = x + 1 < cols && f.get(cells + (y * cols + x + 1) * 4) == CONT
                    if (text.isNotEmpty()) canvas.drawText(text, x * cellW, baseY, paint)
                    val w = if (wide) 2 else 1
                    decorate(canvas, at, color, x * cellW, (x + w) * cellW, top)
                    x += w
                }
            }
        }

        // Cursor.
        if ((flags and 1) != 0) {
            val cx = f.get(3)
            val cy = f.get(4)
            if (cx in 0 until cols && cy in 0 until rows) drawCursor(canvas, s, f, cells, cols, cx, cy, kind, defBg)
        }
        canvas.restore()

        drawScrollOverlay(canvas, rows, sbLen, offset)
        if (dragActive) {
            fillPaint.style = Paint.Style.STROKE
            fillPaint.strokeWidth = 3 * density
            fillPaint.color = Ui.ACCENT
            canvas.drawRect(1.5f * density, 1.5f * density, width - 1.5f * density, height - 1.5f * density, fillPaint)
            fillPaint.style = Paint.Style.FILL
        }
        if (SystemClock.uptimeMillis() < flashUntil) {
            fillPaint.color = (Palette.DEFAULT_FG and 0x00FFFFFF) or 0x33000000
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
        }
    }

    private fun drawCursor(canvas: Canvas, s: TerminalSession, f: IntBuffer, cells: Int, cols: Int, cx: Int, cy: Int, kind: Int, defBg: Int) {
        val focused = hasFocus() && hasWindowFocus()
        if (focused && cursorBlinks && !cursorOn) return
        val l = cx * cellW
        val t = cy * cellH
        val b = cells + (cy * cols + cx) * 4
        val ch = f.get(b)
        val wide = cx + 1 < cols && f.get(b + 4) == CONT
        val w = if (wide) 2 * cellW else cellW
        val thick = max(2f * density, cellW / 7f)
        fillPaint.color = Palette.CURSOR
        when (kind) {
            1 -> canvas.drawRect(l, t + cellH - thick, l + w, t + cellH, fillPaint)
            2 -> canvas.drawRect(l, t, l + thick, t + cellH, fillPaint)
            else -> {
                if (focused) {
                    canvas.drawRect(l, t, l + w, t + cellH, fillPaint)
                    if (ch != 0x20 && ch != CONT && (f.get(b + 3) and ATTR_HIDDEN) == 0) {
                        applyStyle(f.get(b + 3) and 0xFFFF, defBg)
                        canvas.drawText(cellText(s, ch), l, t + baseline, paint)
                    }
                } else {
                    fillPaint.style = Paint.Style.STROKE
                    fillPaint.strokeWidth = max(1.5f, density)
                    val h = fillPaint.strokeWidth / 2
                    canvas.drawRect(l + h, t + h, l + w - h, t + cellH - h, fillPaint)
                    fillPaint.style = Paint.Style.FILL
                }
            }
        }
    }

    private fun drawScrollOverlay(canvas: Canvas, rows: Int, sbLen: Int, offset: Int) {
        pillRect.setEmpty()
        if (offset <= 0 || sbLen <= 0) return
        val trackTop = padY
        val trackH = height - 2 * padY
        val total = (sbLen + rows).toFloat()
        val thumbH = max(24 * density, rows / total * trackH)
        val thumbTop = min(trackTop + (sbLen - offset) / total * trackH, trackTop + trackH - thumbH)
        fillPaint.color = (Ui.ACCENT and 0x00FFFFFF) or 0x88000000.toInt()
        val tw = 3 * density
        rect.set(width - tw - 2 * density, thumbTop, width - 2 * density, thumbTop + thumbH)
        canvas.drawRoundRect(rect, tw, tw, fillPaint)

        val d = 44 * density
        pillRect.set(width - d - 14 * density, height - d - 14 * density, width - 14 * density, height - 14 * density)
        fillPaint.color = (Ui.SURFACE and 0x00FFFFFF) or 0xF0000000.toInt()
        canvas.drawRoundRect(pillRect, d / 2, d / 2, fillPaint)
        fillPaint.style = Paint.Style.STROKE
        fillPaint.strokeWidth = density
        fillPaint.color = Ui.DIVIDER
        canvas.drawRoundRect(pillRect, d / 2, d / 2, fillPaint)
        fillPaint.style = Paint.Style.FILL
        downIcon?.let {
            val ic = (22 * density).toInt()
            val cx = pillRect.centerX().toInt()
            val cy = pillRect.centerY().toInt()
            it.setBounds(cx - ic / 2, cy - ic / 2, cx + ic / 2, cy + ic / 2)
            it.draw(canvas)
        }
    }

    // ---- selection --------------------------------------------------------------------------------

    private data class Bounds(val c0: Int, val r0: Int, val c1: Int, val r1: Int)

    private fun selectionBounds(): Bounds {
        val aFirst = selAr < selBr || (selAr == selBr && selAc <= selBc)
        return if (aFirst) Bounds(selAc, selAr, selBc, selBr) else Bounds(selBc, selBr, selAc, selAr)
    }

    private fun setSelection(ac: Int, ar: Int, bc: Int, br: Int) {
        selAc = ac; selAr = ar; selBc = bc; selBr = br
        selActive = true
        selSbLen = lastSbLen
        selOffset = lastOffset
        invalidate()
    }

    /** Highlights cells [c0, c1] on viewport row [row], e.g. for a search hit. */
    fun selectCells(row: Int, c0: Int, c1: Int) {
        if (row < 0) return
        setSelection(c0, row, c1.coerceAtLeast(c0), row)
    }

    fun clearSelection() {
        selecting = false
        mouseSelecting = false
        if (selActive) {
            selActive = false
            invalidate()
        }
        actionMode?.finish()
        actionMode = null
    }

    fun selectionText(): String {
        val s = session ?: return ""
        if (!selActive) return ""
        val (c0, r0, c1, r1) = selectionBounds()
        return s.selectionText(c0, r0, c1, r1, false)
    }

    fun copySelection(): Boolean {
        val text = selectionText()
        if (text.isEmpty()) return false
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
        return true
    }

    fun hasSelection(): Boolean = selActive

    fun selectAll() {
        if (lastCols <= 0 || lastRows <= 0) return
        setSelection(0, 0, lastCols - 1, lastRows - 1)
        startSelectionMode()
        actionMode?.invalidateContentRect()
    }

    /** Context menu at a point (right click): Copy (if something is selected), Paste, Select all. */
    fun showContextMenuAt(x: Float, y: Float) {
        ctxX = x
        ctxY = y
        startSelectionMode()
        actionMode?.invalidate()
        actionMode?.invalidateContentRect()
    }

    fun flash() {
        flashUntil = SystemClock.uptimeMillis() + 120
        invalidate()
        postDelayed({ invalidate() }, 140)
    }

    fun sendCombo(text: String, ctrl: Boolean, alt: Boolean) {
        val s = session ?: return
        if (text.isEmpty()) return
        onInput()
        var mods = stickyMods()
        if (ctrl) mods = mods or Native.MOD_CTRL
        if (alt) mods = mods or Native.MOD_ALT
        s.sendKey(Native.K_CHAR, text.codePointAt(0), mods)
        clearSticky()
    }

    fun toggleKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java) ?: return
        if (imeShown) {
            imm.hideSoftInputFromWindow(windowToken, 0)
            imeShown = false
        } else {
            showKeyboard()
            imeShown = true
        }
    }

    private fun startSelectionMode() {
        if (actionMode != null) {
            actionMode?.invalidate()
            actionMode?.invalidateContentRect()
            return
        }
        actionMode = startActionMode(
            object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = true

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                    menu.clear()
                    if (selActive) menu.add(0, 1, 0, android.R.string.copy)
                    menu.add(0, 2, 1, android.R.string.paste)
                    menu.add(0, 3, 2, android.R.string.selectAll)
                    if (URL_REGEX.containsMatchIn(selectionText().trim())) menu.add(0, 4, 3, "Open")
                    return true
                }

                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    when (item.itemId) {
                        1 -> {
                            if (copySelection()) Toast.makeText(context, android.R.string.copy, Toast.LENGTH_SHORT).show()
                            clearSelection()
                        }
                        2 -> {
                            clearSelection()
                            pasteClipboard()
                        }
                        3 -> selectAll()
                        4 -> {
                            URL_REGEX.find(selectionText().trim())?.let { openUrl(cleanUrl(it.value)) }
                            clearSelection()
                        }
                    }
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode) {
                    actionMode = null
                    if (selActive) {
                        selActive = false
                        invalidate()
                    }
                }

                override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                    if (!selActive) {
                        outRect.set(ctxX.toInt() - 1, ctxY.toInt() - 1, ctxX.toInt() + 1, ctxY.toInt() + 1)
                        return
                    }
                    val (c0, r0, c1, r1) = selectionBounds()
                    val left = (padX + c0 * cellW).toInt()
                    val right = (padX + (c1 + 1) * cellW).toInt()
                    val top = (padY + r0 * cellH).toInt()
                    val bottom = (padY + (r1 + 1) * cellH).toInt()
                    outRect.set(min(left, right - 1), top, max(right, left + 1), bottom)
                }
            },
            ActionMode.TYPE_FLOATING,
        )
    }

    private fun cleanUrl(u: String): String = u.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')

    private fun openUrl(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(context, url, Toast.LENGTH_SHORT).show()
        }
    }

    /** OSC 8 hyperlink or a plain http(s) URL under the cell. */
    private fun urlAt(col: Int, row: Int): String? {
        val s = session ?: return null
        val f = lastFrame
        if (f != null && col in 0 until lastCols && row in 0 until lastRows) {
            val id = f.get(HEADER + lastRows + (row * lastCols + col) * 4 + 3) ushr 16
            if (id != 0) {
                val uri = s.linkUri(id)
                if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
            }
        }
        val wb = s.wordBounds(col, row)
        val text = s.selectionText(wb[0], row, wb[1], row, false).trim()
        return URL_REGEX.find(text)?.let { cleanUrl(it.value) }
    }

    private fun cellOf(x: Float, y: Float) {
        lastCol = ((x - padX) / cellW).toInt().coerceIn(0, gridCols - 1)
        lastRow = ((y - padY) / cellH).toInt().coerceIn(0, gridRows - 1)
    }

    private fun onLongPress() {
        val s = session ?: return
        if (moved || pillDown) return
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val wb = s.wordBounds(lastCol, lastRow)
        anchorLoC = wb[0]
        anchorHiC = wb[1]
        anchorRow = lastRow
        selecting = true
        setSelection(anchorLoC, anchorRow, anchorHiC, anchorRow)
        startSelectionMode()
    }

    private fun extendTouchSelection() {
        val before = lastRow < anchorRow || (lastRow == anchorRow && lastCol < anchorLoC)
        val after = lastRow > anchorRow || (lastRow == anchorRow && lastCol > anchorHiC)
        when {
            before -> setSelection(lastCol, lastRow, anchorHiC, anchorRow)
            after -> setSelection(anchorLoC, anchorRow, lastCol, lastRow)
            else -> setSelection(anchorLoC, anchorRow, anchorHiC, anchorRow)
        }
        actionMode?.invalidateContentRect()
    }

    // ---- keyboard / IME -------------------------------------------------------------------------

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        return TermInputConnection(this)
    }

    /** Treats IME composing text as live typing by sending only the difference. */
    private inner class TermInputConnection(v: View) : BaseInputConnection(v, false) {
        private var composing = ""

        private fun diffTo(new: String) {
            var i = 0
            while (i < composing.length && i < new.length && composing[i] == new[i]) i++
            repeat(composing.length - i) { sendSpecial(Native.K_BACKSPACE) }
            if (i < new.length) typeText(new.substring(i))
            composing = new
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            diffTo(text.toString())
            composing = ""
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            diffTo(text.toString())
            return true
        }

        override fun finishComposingText(): Boolean {
            composing = ""
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength) { sendSpecial(Native.K_BACKSPACE) }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) handleKeyDown(event.keyCode, event)
            return true
        }
    }

    private fun clearSticky() {
        if (stickyCtrl || stickyAlt) {
            stickyCtrl = false
            stickyAlt = false
            onStickyConsumed?.invoke()
        }
    }

    private fun stickyMods(): Int =
        (if (stickyCtrl) Native.MOD_CTRL else 0) or (if (stickyAlt) Native.MOD_ALT else 0)

    private fun onInput() {
        cursorOn = true
        if (selActive) clearSelection()
    }

    /** Text from the IME or the extra-keys bar; sticky Ctrl/Alt apply to a single character. */
    fun typeText(text: String) {
        val s = session ?: return
        onInput()
        val mods = stickyMods()
        if (mods != 0 && text.codePointCount(0, text.length) == 1) {
            s.sendKey(Native.K_CHAR, text.codePointAt(0), mods)
            clearSticky()
        } else {
            s.sendText(text)
        }
    }

    fun sendSpecial(key: Int) {
        val s = session ?: return
        onInput()
        s.sendKey(key, 0, stickyMods())
        clearSticky()
    }

    private val ignoredKeys = setOf(
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.KEYCODE_CTRL_LEFT,
        KeyEvent.KEYCODE_CTRL_RIGHT, KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT, KeyEvent.KEYCODE_CAPS_LOCK,
        KeyEvent.KEYCODE_NUM_LOCK, KeyEvent.KEYCODE_SCROLL_LOCK, KeyEvent.KEYCODE_FUNCTION,
        KeyEvent.KEYCODE_SYM, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_MENU,
    )

    private fun mapKey(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Native.K_ENTER
        KeyEvent.KEYCODE_TAB -> Native.K_TAB
        KeyEvent.KEYCODE_DEL -> Native.K_BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> Native.K_DEL
        KeyEvent.KEYCODE_ESCAPE -> Native.K_ESC
        KeyEvent.KEYCODE_DPAD_UP -> Native.K_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> Native.K_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> Native.K_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Native.K_RIGHT
        KeyEvent.KEYCODE_MOVE_HOME -> Native.K_HOME
        KeyEvent.KEYCODE_MOVE_END -> Native.K_END
        KeyEvent.KEYCODE_PAGE_UP -> Native.K_PGUP
        KeyEvent.KEYCODE_PAGE_DOWN -> Native.K_PGDN
        KeyEvent.KEYCODE_INSERT -> Native.K_INS
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> Native.K_F1 + (code - KeyEvent.KEYCODE_F1)
        else -> -1
    }

    private fun handleKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = session ?: return false
        if (keyCode in ignoredKeys) return false
        // Shift+Insert pastes, Ctrl+Insert copies (classic terminal shortcuts).
        if (keyCode == KeyEvent.KEYCODE_INSERT && event.isShiftPressed) {
            pasteClipboard()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_INSERT && event.isCtrlPressed) {
            copySelection()
            return true
        }
        onInput()
        var mods = 0
        if (event.isShiftPressed) mods = mods or Native.MOD_SHIFT
        if (event.isAltPressed) mods = mods or Native.MOD_ALT
        if (event.isCtrlPressed) mods = mods or Native.MOD_CTRL
        mods = mods or stickyMods()
        val k = mapKey(keyCode)
        if (k >= 0) {
            s.sendKey(k, 0, mods)
            clearSticky()
            return true
        }
        val meta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        val u = event.getUnicodeChar(meta)
        if (u == 0) return false
        if ((u and KeyCharacterMap.COMBINING_ACCENT) != 0) return true
        s.sendKey(Native.K_CHAR, u, mods)
        clearSticky()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        handleKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java)
            ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Pastes [text] as if typed from the clipboard (bracketed when the program asked for it). */
    fun pasteText(text: String) {
        if (text.isEmpty()) return
        onInput()
        session?.paste(text)
    }

    // ---- drag and drop (a dropped file inserts its path, like macOS Terminal) ---------------------

    private fun onDrag(e: DragEvent): Boolean {
        when (e.action) {
            DragEvent.ACTION_DRAG_STARTED -> return session != null
            DragEvent.ACTION_DRAG_ENTERED -> {
                dragActive = true
                invalidate()
            }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                dragActive = false
                invalidate()
            }
            DragEvent.ACTION_DROP -> {
                dragActive = false
                invalidate()
                return handleDrop(e)
            }
        }
        return true
    }

    private fun handleDrop(e: DragEvent): Boolean {
        val clip = e.clipData ?: return false
        val s = session ?: return false
        val uris = ArrayList<Uri>()
        val texts = ArrayList<String>()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val u = item.uri
            if (u != null) uris.add(u) else item.text?.toString()?.let { texts.add(it) }
        }
        if (uris.isEmpty()) {
            if (texts.isEmpty()) return false
            pasteText(texts.joinToString("\n"))
            return true
        }
        val permissions = try {
            (context as? Activity)?.requestDragAndDropPermissions(e)
        } catch (ex: Exception) {
            null
        }
        val linuxGuest = s.defaultTitle == "ubuntu"
        val app = context.applicationContext
        Thread({
            val r = DropPaths.resolve(app, uris, linuxGuest)
            post {
                if (r.paths.isNotEmpty()) pasteText(ShellQuote.paths(r.paths))
                if (r.paths.isEmpty()) Toast.makeText(context, "Could not get a path for the dropped item", Toast.LENGTH_SHORT).show()
                else if (r.needsStorageAccess) Toast.makeText(context, "Run setup-storage to let the shell read shared storage", Toast.LENGTH_LONG).show()
                permissions?.release()
            }
        }, "drop-paths").start()
        return true
    }

    fun pasteClipboard() {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(context)?.toString()
        if (!text.isNullOrEmpty()) session?.paste(text)
    }

    // ---- touch / mouse / wheel ------------------------------------------------------------------

    private fun metaMods(ms: Int): Int {
        var m = 0
        if ((ms and KeyEvent.META_SHIFT_ON) != 0) m = m or Native.MOD_SHIFT
        if ((ms and KeyEvent.META_ALT_ON) != 0) m = m or Native.MOD_ALT
        if ((ms and KeyEvent.META_CTRL_ON) != 0) m = m or Native.MOD_CTRL
        return m
    }

    /** Positive = towards older output. */
    private fun scrollLines(lines: Int) {
        val s = session ?: return
        val alt = (s.frameFlags and 4) != 0
        when {
            s.mouseMode != 0 -> {
                val btn = if (lines > 0) 64 else 65
                repeat(abs(lines)) { s.mouse(btn, Native.MOUSE_PRESS, lastCol, lastRow, 0) }
            }
            alt -> {
                val key = if (lines > 0) Native.K_UP else Native.K_DOWN
                repeat(abs(lines)) { s.sendKey(key, 0, 0) }
            }
            s.scroll(lines) -> invalidate()
        }
    }

    private fun handleMouse(e: MotionEvent, s: TerminalSession): Boolean {
        cellOf(e.x, e.y)
        val mods = metaMods(e.metaState)
        val shift = (mods and Native.MOD_SHIFT) != 0
        val ctrl = (mods and Native.MOD_CTRL) != 0
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                heldButton = when {
                    (e.buttonState and MotionEvent.BUTTON_SECONDARY) != 0 -> 2
                    (e.buttonState and MotionEvent.BUTTON_TERTIARY) != 0 -> 1
                    else -> 0
                }
                if (pillRect.contains(e.x, e.y)) {
                    s.scrollToBottom()
                    invalidate()
                    return true
                }
                if (heldButton == 2) {
                    // Right click opens our menu even in programs that use the mouse (tmux, vim);
                    // Shift+right click sends it to the program instead.
                    if (shift && s.mouseMode != 0) {
                        mouseReported = s.mouse(2, Native.MOUSE_PRESS, lastCol, lastRow, mods)
                        if (mouseReported) return true
                    }
                    if (rightClickMenu) showContextMenuAt(e.x, e.y) else pasteClipboard()
                    return true
                }
                mouseReported = !shift && s.mouse(heldButton, Native.MOUSE_PRESS, lastCol, lastRow, mods)
                if (mouseReported) return true
                if (heldButton == 0) {
                    if (ctrl) {
                        urlAt(lastCol, lastRow)?.let { openUrl(it); return true }
                    }
                    val now = SystemClock.uptimeMillis()
                    clickCount = if (now - lastClickTime < 400 && lastClickCol == lastCol && lastClickRow == lastRow) clickCount + 1 else 1
                    lastClickTime = now
                    lastClickCol = lastCol
                    lastClickRow = lastRow
                    clearSelection()
                    mouseSelecting = true
                    mouseMovedSel = false
                    anchorLoC = lastCol
                    anchorHiC = lastCol
                    anchorRow = lastRow
                    when (clickCount) {
                        2 -> {
                            val wb = s.wordBounds(lastCol, lastRow)
                            anchorLoC = wb[0]; anchorHiC = wb[1]
                            setSelection(wb[0], lastRow, wb[1], lastRow)
                            mouseMovedSel = true
                        }
                        3 -> {
                            val lb = s.lineBounds(lastRow)
                            setSelection(0, lb[0], max(0, lastCols - 1), lb[1])
                            mouseMovedSel = true
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (mouseReported) {
                    s.mouse(heldButton, Native.MOUSE_MOVE, lastCol, lastRow, mods)
                } else if (mouseSelecting && clickCount == 1) {
                    if (lastCol != anchorLoC || lastRow != anchorRow) mouseMovedSel = true
                    if (mouseMovedSel) setSelection(anchorLoC, anchorRow, lastCol, lastRow)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mouseReported) s.mouse(heldButton, Native.MOUSE_RELEASE, lastCol, lastRow, mods)
                if (mouseSelecting) {
                    if (selActive && mouseMovedSel) {
                        if (autoCopy) copySelection()
                    } else {
                        clearSelection()
                    }
                }
                mouseReported = false
                mouseSelecting = false
            }
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        val s = session ?: return super.onGenericMotionEvent(e)
        if (!e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return super.onGenericMotionEvent(e)
        cellOf(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v == 0f) return true
                val notches = max(1, abs(v).toInt())
                if (s.mouseMode != 0) {
                    val btn = if (v > 0) 64 else 65
                    repeat(notches) { s.mouse(btn, Native.MOUSE_PRESS, lastCol, lastRow, metaMods(e.metaState)) }
                } else {
                    scrollLines(if (v > 0) notches * 3 else -notches * 3)
                }
                return true
            }
            MotionEvent.ACTION_HOVER_MOVE -> {
                if (s.mouseMode == 4) s.mouse(3, Native.MOUSE_MOVE, lastCol, lastRow, metaMods(e.metaState))
                return true
            }
        }
        return super.onGenericMotionEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val s = session ?: return super.onTouchEvent(e)
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return handleMouse(e, s)
        scaleDetector.onTouchEvent(e)
        if (scaleDetector.isInProgress) {
            removeCallbacks(longPress)
            return true
        }
        cellOf(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                lastY = e.y
                scrollAcc = 0f
                moved = false
                pillDown = pillRect.contains(e.x, e.y)
                selecting = false
                if (!pillDown) postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                if (selecting) {
                    extendTouchSelection()
                } else {
                    if (!moved && (abs(e.x - downX) > touchSlop || abs(e.y - downY) > touchSlop)) {
                        moved = true
                        removeCallbacks(longPress)
                    }
                    if (moved && !pillDown) {
                        scrollAcc += e.y - lastY
                        val lines = (scrollAcc / cellH).toInt()
                        if (lines != 0) {
                            scrollAcc -= lines * cellH
                            scrollLines(lines)
                        }
                    }
                    lastY = e.y
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (selecting) {
                    selecting = false
                    actionMode?.invalidateContentRect()
                } else if (!moved && e.pointerCount == 1) {
                    if (pillDown && pillRect.contains(e.x, e.y)) {
                        s.scrollToBottom()
                        invalidate()
                    } else if (selActive) {
                        clearSelection()
                    } else {
                        val uri = linkOnly(lastCol, lastRow)
                        if (uri != null) openUrl(uri) else {
                            if (touchClicks && s.mouseMode != 0) {
                                s.mouse(0, Native.MOUSE_PRESS, lastCol, lastRow, 0)
                                s.mouse(0, Native.MOUSE_RELEASE, lastCol, lastRow, 0)
                            }
                            performClick()
                            showKeyboard()
                        }
                    }
                }
                pillDown = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                selecting = false
                pillDown = false
            }
        }
        return true
    }

    /** Only explicit OSC 8 hyperlinks open on a plain tap; bare URLs need long-press → Open. */
    private fun linkOnly(col: Int, row: Int): String? {
        val s = session ?: return null
        val f = lastFrame ?: return null
        if (col !in 0 until lastCols || row !in 0 until lastRows) return null
        val id = f.get(HEADER + lastRows + (row * lastCols + col) * 4 + 3) ushr 16
        if (id == 0) return null
        val uri = s.linkUri(id)
        return if (uri.startsWith("http://") || uri.startsWith("https://")) uri else null
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
