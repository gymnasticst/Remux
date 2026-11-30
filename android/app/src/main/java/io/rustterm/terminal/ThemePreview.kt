package io.rustterm.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import kotlin.math.ceil

/** A small terminal sample drawn with the current theme, font, line height and cursor settings. */
class ThemePreview(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val rect = RectF()

    private class Seg(val text: String, val color: Int, val bold: Boolean = false, val selected: Boolean = false)

    private fun lines(): List<List<Seg>> {
        val t = Palette.table
        val fg = Palette.DEFAULT_FG
        val bright = Prefs.boldBright(context)
        fun blueBold() = if (bright) t[12] else t[4]
        return listOf(
            listOf(Seg("~/project", t[4]), Seg(" $ ", fg), Seg("ls --color", fg)),
            listOf(Seg("src/", blueBold(), true), Seg("  ", fg), Seg("docs/", t[4]), Seg("  README.md", fg), Seg("  build.sh", t[2])),
            listOf(Seg("~/project", t[4]), Seg(" $ ", fg), Seg("git status -sb", fg)),
            listOf(Seg("## main...origin/main", t[6])),
            listOf(Seg(" M", t[3]), Seg(" src/main.kt", fg, selected = true)),
            listOf(Seg("??", t[1]), Seg(" notes.txt", fg)),
            listOf(Seg("~/project", t[4]), Seg(" $ ", fg)),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec((172 * density).toInt(), MeasureSpec.EXACTLY))
    }

    override fun onDraw(canvas: Canvas) {
        val fonts = FontCatalog.terminal(context)
        val pad = 14 * density
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        fill.color = Palette.DEFAULT_BG
        canvas.drawRoundRect(rect, 16 * density, 16 * density, fill)
        fill.style = Paint.Style.STROKE
        fill.strokeWidth = density
        fill.color = Ui.DIVIDER
        rect.inset(density / 2, density / 2)
        canvas.drawRoundRect(rect, 16 * density, 16 * density, fill)
        fill.style = Paint.Style.FILL

        val wanted = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics) * Prefs.fontScale(context)
        paint.typeface = fonts.regular
        paint.textSize = wanted
        paint.fontFeatureSettings = if (Prefs.ligatures(context)) null else "\"liga\" 0, \"calt\" 0"
        val cols = 34f
        val fit = (width - 2 * pad) / (paint.measureText("M") * cols)
        val size = if (fit < 1f) wanted * fit else wanted
        paint.textSize = size
        val cw = paint.measureText("M")
        val fm = paint.fontMetrics
        val natural = ceil(fm.descent - fm.ascent + fm.leading)
        val lh = ceil(natural * Prefs.lineHeight(context))
        val base = -fm.ascent + (lh - natural) / 2f
        val rows = lines()
        val maxRows = ((height - 2 * pad) / lh).toInt().coerceAtLeast(1)
        var y = pad
        var lastX = pad
        var lastY = pad
        for ((i, row) in rows.take(maxRows).withIndex()) {
            var x = pad
            for (seg in row) {
                if (seg.selected) {
                    fill.color = Palette.SELECTION
                    canvas.drawRect(x, y, x + cw * seg.text.length, y + lh, fill)
                }
                paint.typeface = if (seg.bold) fonts.bold else fonts.regular
                paint.color = seg.color
                canvas.drawText(seg.text, x, y + base, paint)
                x += cw * seg.text.length
            }
            lastX = x
            lastY = y
            y += lh
        }
        val thick = maxOf(2f * density, cw / 7f)
        fill.color = Palette.CURSOR
        when (Prefs.cursorStyle(context)) {
            2 -> canvas.drawRect(lastX, lastY + lh - thick, lastX + cw, lastY + lh, fill)
            3 -> canvas.drawRect(lastX, lastY, lastX + thick, lastY + lh, fill)
            else -> canvas.drawRect(lastX, lastY, lastX + cw, lastY + lh, fill)
        }
    }

    fun refresh() = invalidate()
}
