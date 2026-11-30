package io.rustterm.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import io.rustterm.term.ScreenFrame
import kotlin.math.ceil

private const val ATTR_BOLD = 1
private const val ATTR_DIM = 2
private const val ATTR_ITALIC = 4
private const val ATTR_UNDERLINE = 8
private const val ATTR_BLINK = 16
private const val ATTR_REVERSE = 32
private const val ATTR_STRIKE = 64

/** Turns the core's packed colour into a Compose colour. */
fun resolveColor(packed: Int, default: Color, palette: TerminalPalette): Color = when {
    packed == -1 -> default
    (packed ushr 24) == 1 -> palette.color(packed and 0xff)
    else -> Color(0xFF000000.toInt() or (packed and 0xFFFFFF))
}

@Composable
fun TerminalCanvas(
    frame: ScreenFrame?,
    settings: TerminalSettings,
    onInput: (ByteArray) -> Unit,
    onScrollLines: (Int) -> Unit,
    onScrollToBottom: () -> Unit,
    onFocusRequest: () -> Unit,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    val palette = settings.palette
    val density = LocalDensity.current

    val blink by rememberInfiniteTransition(label = "cursor").animateFloat(
        initialValue = 1f,
        targetValue = 0.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(560, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "cursorAlpha",
    )

    val paint = remember(settings.fontSizeSp, palette) {
        android.graphics.Paint().apply {
            isAntiAlias = true
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = with(density) { settings.fontSizeSp.sp.toPx() }
        }
    }

    val fontMetrics = paint.fontMetrics
    val cellHeight = (fontMetrics.descent - fontMetrics.ascent).coerceAtLeast(1f)
    val cellWidth = paint.measureText("M").coerceAtLeast(1f)

    val backgroundColor = palette.background.copy(alpha = settings.backgroundOpacity)
    val cursorColor = palette.cursor

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onFocusRequest() })
            }
            .pointerInput(cellHeight) {
                var accumulated = 0f
                detectVerticalDragGestures(
                    onDragStart = { accumulated = 0f },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        accumulated += dragAmount
                        val lines = (accumulated / cellHeight).toInt()
                        if (lines != 0) {
                            onScrollLines(lines)
                            accumulated -= lines * cellHeight
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Scroll) {
                            val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                            if (delta != 0f) {
                                onScrollLines(if (delta > 0f) 3 else -3)
                            }
                        }
                    }
                }
            },
    ) {
        drawRect(Brush.verticalGradient(palette.gradient))
        val nativeCanvas = drawContext.canvas.nativeCanvas

        if (frame != null) {
            val visibleRows = ceil(size.height / cellHeight).toInt().coerceAtLeast(1)
            val rows = minOf(frame.rows, visibleRows)
            val topPad = if (rows < visibleRows) size.height - rows * cellHeight else 0f

            for (row in 0 until rows) {
                val y = topPad + row * cellHeight
                for (col in 0 until frame.cols) {
                    val index = row * frame.cols + col
                    val attrs = frame.attrs[index].toInt()
                    var fg = resolveColor(frame.fg[index], palette.foreground, palette)
                    var bg = resolveColor(frame.bg[index], Color.Transparent, palette)
                    if (attrs and ATTR_REVERSE != 0) {
                        val swapped = if (bg == Color.Transparent) backgroundColor else bg
                        bg = fg
                        fg = swapped
                    }
                    if (attrs and ATTR_DIM != 0) fg = fg.copy(alpha = 0.6f)
                    val x = col * cellWidth

                    if (bg != Color.Transparent) {
                        drawRect(bg, Offset(x, y), Size(cellWidth, cellHeight))
                    }

                    val code = frame.chars[index]
                    if (code != ' '.code && code != 0) {
                        val glyph = String(Character.toChars(code))
                        paint.color = fg.toArgb()
                        paint.isFakeBoldText = attrs and ATTR_BOLD != 0
                        paint.isUnderlineText = attrs and ATTR_UNDERLINE != 0
                        paint.isStrikeThruText = attrs and ATTR_STRIKE != 0
                        paint.textSkewX = if (attrs and ATTR_ITALIC != 0) -0.25f else 0f
                        val baseline = y - fontMetrics.ascent
                        nativeCanvas.drawText(glyph, x, baseline, paint)
                    }
                }
            }

            if (frame.cursorVisible) {
                val cRow = frame.cursorRow.coerceIn(0, frame.rows - 1)
                val cCol = frame.cursorCol.coerceIn(0, frame.cols - 1)
                val x = cCol * cellWidth
                val y = topPad + cRow * cellHeight
                val alpha = if (settings.animations) blink else 1f
                val color = cursorColor.copy(alpha = alpha)
                when (settings.cursorStyle) {
                    CursorStyle.Block -> drawRect(color.copy(alpha = alpha * 0.55f), Offset(x, y), Size(cellWidth, cellHeight))
                    CursorStyle.Underline -> drawRect(color, Offset(x, y + cellHeight - 2f), Size(cellWidth, 2f))
                    CursorStyle.Bar -> drawRect(color, Offset(x, y), Size(2f, cellHeight))
                }
            }

            // Scrollback indicator.
            if (frame.rows > visibleRows) {
                val ratio = visibleRows.toFloat() / frame.rows
                val barHeight = size.height * ratio
                val scrolled = (frame.rows - visibleRows).toFloat() / frame.rows
                drawRect(
                    palette.accent.copy(alpha = 0.45f),
                    Offset(size.width - 4f, size.height * scrolled),
                    Size(4f, barHeight),
                )
            }
        }
    }
}
