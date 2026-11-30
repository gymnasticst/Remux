package io.rustterm.app

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.rustterm.install.DebianInstaller
import io.rustterm.term.KeyMapper
import io.rustterm.term.TerminalSession
import io.rustterm.ui.Palettes
import io.rustterm.ui.SettingsSheet
import io.rustterm.ui.SettingsStore
import io.rustterm.ui.TerminalCanvas
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var store: SettingsStore
    private lateinit var session: TerminalSession
    private var ready by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = SettingsStore(this)
        session = TerminalSession(filesDir)
        ready = session.ready()

        setContent {
            val settings = store.settings
            val palette = settings.palette
            val scheme = darkColorScheme(
                primary = palette.accent,
                onPrimary = palette.background,
                background = palette.background,
                onBackground = palette.foreground,
                surface = palette.background,
                onSurface = palette.foreground,
            )
            MaterialTheme(colorScheme = scheme) {
                RustTermScreen(
                    session = session,
                    store = store,
                    ready = ready,
                    onReady = { ready = true },
                )
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val bytes = KeyMapper.map(event)
        if (bytes != null) {
            session.write(bytes)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        session.close()
        super.onDestroy()
    }
}

private fun cellSize(context: Context, fontSizeSp: Float): Pair<Float, Float> {
    val paint = Paint().apply {
        typeface = Typeface.MONOSPACE
        textSize = fontSizeSp * context.resources.displayMetrics.scaledDensity
    }
    val metrics = paint.fontMetrics
    return paint.measureText("M").coerceAtLeast(1f) to (metrics.descent - metrics.ascent).coerceAtLeast(1f)
}

@Composable
private fun RustTermScreen(
    session: TerminalSession,
    store: SettingsStore,
    ready: Boolean,
    onReady: () -> Unit,
) {
    val settings = store.settings
    val palette = settings.palette
    val frame by session.frame.collectAsState()
    val title by session.title.collectAsState()
    val context = LocalContext.current
    val density = LocalDensity.current
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    var showSettings by remember { mutableStateOf(false) }
    var installStatus by remember { mutableStateOf<DebianInstaller.Status?>(null) }
    var installError by remember { mutableStateOf<String?>(null) }
    var started by remember { mutableStateOf(false) }

    BoxWithConstraints(Modifier.fillMaxSize().background(palette.background)) {
        val (cellWidth, cellHeight) = remember(settings.fontSizeSp) { cellSize(context, settings.fontSizeSp) }
        val cols = (with(density) { maxWidth.toPx() } / cellWidth).toInt().coerceIn(20, 400)
        val rows = (with(density) { maxHeight.toPx() } / cellHeight).toInt().coerceIn(5, 200)

        LaunchedEffect(ready, rows, cols) {
            if (!ready) return@LaunchedEffect
            if (!started) {
                started = session.start(rows, cols, useProot = true)
                if (!started) started = session.start(rows, cols, useProot = false)
            } else {
                session.resize(rows, cols)
            }
        }

        TerminalCanvas(
            frame = frame,
            settings = settings,
            onInput = { bytes -> session.write(bytes) },
            onScrollLines = { session.scrollBy(it) },
            onScrollToBottom = { session.scrollToBottom() },
            onFocusRequest = {
                focusRequester.requestFocus()
                keyboard?.show()
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Hidden field that receives IME text; hardware keys go through
        // dispatchKeyEvent in the activity.
        TerminalInputField(
            onText = { text -> session.write(text) },
            onBackspace = { session.write(byteArrayOf(0x7f)) },
            focusRequester = focusRequester,
            modifier = Modifier.size(1.dp),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.background.copy(alpha = 0.82f))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).background(palette.accent, RoundedCornerShape(4.dp)))
            Spacer(Modifier.width(8.dp))
            Text(
                text = title.ifEmpty { "rustterm" },
                color = palette.foreground.copy(alpha = 0.75f),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = {
                val text = clipboard.getText()?.text
                if (!text.isNullOrEmpty()) session.write(text)
            }) {
                Icon(Icons.Filled.ContentPaste, "Paste", tint = palette.foreground.copy(alpha = 0.7f))
            }
            IconButton(onClick = {
                focusRequester.requestFocus()
                keyboard?.show()
            }) {
                Icon(Icons.Filled.Keyboard, "Keyboard", tint = palette.foreground.copy(alpha = 0.7f))
            }
            IconButton(onClick = { showSettings = true }) {
                Icon(Icons.Filled.Settings, "Settings", tint = palette.foreground.copy(alpha = 0.7f))
            }
        }

        if (settings.extraKeys) {
            LazyRow(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(palette.background.copy(alpha = 0.85f))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(KeyMapper.extraKeys.size) { index ->
                    val (label, bytes) = KeyMapper.extraKeys[index]
                    ExtraKey(label, palette.accent, palette.foreground) {
                        session.write(bytes)
                    }
                }
                item {
                    ExtraKey("⏎", palette.accent, palette.foreground) { session.write("\r") }
                }
            }
        }

        if (!ready) {
            InstallCard(
                status = installStatus,
                error = installError,
                palette = palette,
                onInstall = {
                    installError = null
                    scope.launch {
                        installStatus = DebianInstaller.Status("Starting", 0f)
                        val result = session.installDebian(context) { installStatus = it }
                        installStatus = null
                        if (result.isSuccess) {
                            installStatus = DebianInstaller.Status("Installing Node.js 24 and base packages", 0.96f)
                            val code = session.provisionDebian()
                            if (code != 0) {
                                installError = "package setup exited with code $code"
                            }
                            installStatus = null
                            onReady()
                        } else {
                            installError = result.exceptionOrNull()?.message ?: "installation failed"
                        }
                    }
                },
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }

    if (showSettings) {
        SettingsSheet(store = store, onDismiss = { showSettings = false })
    }
}

@Composable
private fun ExtraKey(label: String, accent: Color, foreground: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .background(accent.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(label, color = foreground.copy(alpha = 0.9f), fontSize = 12.sp)
    }
}

@Composable
private fun InstallCard(
    status: DebianInstaller.Status?,
    error: String?,
    palette: io.rustterm.ui.TerminalPalette,
    onInstall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.padding(24.dp)) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Debian is not installed", style = MaterialTheme.typography.titleMedium)
            Text(
                "RustTerm downloads a Debian userland and PRoot, then runs it inside the terminal.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
            if (status != null) {
                LinearProgressIndicator(
                    progress = { status.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${status.step}: ${(status.fraction * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
            } else {
                Button(onClick = onInstall) { Text("Install Debian") }
            }
            error?.let {
                Text(it, color = Color(0xFFFF6B6B), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun TerminalInputField(
    onText: (String) -> Unit,
    onBackspace: () -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    var value by remember { mutableStateOf("") }
    BasicTextField(
        value = value,
        onValueChange = { next ->
            if (next.length > value.length) {
                onText(next.substring(value.length))
            } else if (next.length < value.length) {
                repeat(value.length - next.length) { onBackspace() }
            }
            value = if (next.length > 128) "" else next
        },
        modifier = modifier.focusRequester(focusRequester),
        textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
        cursorBrush = SolidColor(Color.Transparent),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Default,
            autoCorrectEnabled = false,
        ),
    )
}
