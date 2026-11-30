package io.rustterm.app

import android.content.Context
import android.content.res.Configuration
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardHide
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
import io.rustterm.term.SessionManager
import io.rustterm.term.TerminalSession
import io.rustterm.ui.Palettes
import io.rustterm.ui.SettingsSheet
import io.rustterm.ui.SettingsStore
import io.rustterm.ui.TerminalCanvas
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var store: SettingsStore
    private lateinit var sessions: SessionManager
    private var ready by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = SettingsStore(this)
        sessions = SessionManager(filesDir)
        ready = filesDir.resolve("debian/bin/bash").exists()

        setContent {
            val settings = store.settings
            val palette = settings.palette
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = palette.accent,
                    onPrimary = palette.background,
                    background = palette.background,
                    onBackground = palette.foreground,
                    surface = palette.background,
                    onSurface = palette.foreground,
                ),
            ) {
                RustTermScreen(
                    sessions = sessions,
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
            sessions.active?.write(bytes)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        sessions.closeAll()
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
    sessions: SessionManager,
    store: SettingsStore,
    ready: Boolean,
    onReady: () -> Unit,
) {
    val settings = store.settings
    val palette = settings.palette
    val tabs: List<TerminalSession> by sessions.tabs.collectAsState()
    val activeId: Long? by sessions.activeId.collectAsState()
    val session = tabs.firstOrNull { it.id == activeId }
    val frame by (session?.frame?.collectAsState() ?: remember { mutableStateOf<io.rustterm.term.ScreenFrame?>(null) })
    val title by (session?.title?.collectAsState() ?: remember { mutableStateOf("") })
    val mode by (session?.mode?.collectAsState() ?: remember { mutableStateOf(-1) })
    val context = LocalContext.current
    val density = LocalDensity.current
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    var showSettings by remember { mutableStateOf(false) }
    var installStatus by remember { mutableStateOf<DebianInstaller.Status?>(null) }
    var installError by remember { mutableStateOf<String?>(null) }
    var restartPending by remember { mutableStateOf(false) }
    var autoInstallStarted by remember { mutableStateOf(false) }

    // First launch: install Debian once, bind storage, then every launch goes
    // straight into the PRoot shell — no button press needed.
    LaunchedEffect(ready) {
        if (!ready && !autoInstallStarted) {
            autoInstallStarted = true
            installError = null
            installStatus = DebianInstaller.Status("Starting", 0f)
            val target = sessions.create("setup")
            val result = target.installDebian(context) { installStatus = it }
            if (result.isSuccess) {
                installStatus = DebianInstaller.Status("Installing Node.js 24 and base packages", 0.96f)
                val code = target.provisionDebian()
                installStatus = DebianInstaller.Status("Mounting shared storage", 0.99f)
                target.setupStorage()
                installStatus = null
                if (code == 0) {
                    onReady()
                    restartPending = true
                    sessions.close(target.id)
                } else {
                    installError = "package setup exited with code $code"
                }
            } else {
                installStatus = null
                installError = result.exceptionOrNull()?.message ?: "installation failed"
            }
        }
    }

    // With a physical keyboard (DeX, laptop dock) the IME field only eats
    // keys: keep it unfocused so hardware input flows through dispatchKeyEvent.
    val hasHardwareKeys = remember {
        context.resources.configuration.keyboard != Configuration.KEYBOARD_NOKEYS ||
            context.resources.configuration.navigation != Configuration.NAVIGATION_NONAV
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(palette.background)) {
        val (cellWidth, cellHeight) = remember(settings.fontSizeSp) { cellSize(context, settings.fontSizeSp) }
        val cols = (with(density) { maxWidth.toPx() } / cellWidth).toInt().coerceIn(20, 400)
        val rows = (with(density) { maxHeight.toPx() } / cellHeight).toInt().coerceIn(5, 200)

        LaunchedEffect(ready, rows, cols, activeId) {
            if (!ready) return@LaunchedEffect
            when {
                session == null -> sessions.create("").start(rows, cols, useProot = true)
                restartPending -> {
                    session.restart(rows, cols, useProot = true)
                    restartPending = false
                }
                session.mode.value == -1 -> session.start(rows, cols, useProot = true)
                else -> session.resize(rows, cols)
            }
        }

        Column(Modifier.fillMaxSize()) {
            TabBar(
                tabs = tabs,
                activeId = activeId,
                mode = mode,
                palette = palette,
                onSelect = { sessions.select(it) },
                onClose = { sessions.close(it) },
                onNewTab = { sessions.create("").start(rows, cols, useProot = true) },
                onPaste = {
                    val text = clipboard.getText()?.text
                    if (!text.isNullOrEmpty()) session?.write(text)
                },
                onStorage = {
                    scope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            session?.setupStorage()
                        }
                        session?.write(
                            when (result) {
                                0 -> "\r\n\u001b[32mstorage: mounted /sdcard into Debian (restart the tab to apply)\u001b[0m\r\n"
                                else -> "\r\n\u001b[31mstorage setup failed (code $result)\u001b[0m\r\n"
                            },
                        )
                    }
                },
                onHideKeyboard = { keyboard?.hide() },
                onSettings = { showSettings = true },
            )

            Box(Modifier.weight(1f)) {
                TerminalCanvas(
                    frame = frame,
                    settings = settings,
                    onInput = { bytes -> session?.write(bytes) },
                    onScrollLines = { session?.scrollBy(it) },
                    onScrollToBottom = { session?.scrollToBottom() },
                    onFocusRequest = {
                        if (!hasHardwareKeys) {
                            focusRequester.requestFocus()
                            keyboard?.show()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                if (!hasHardwareKeys) {
                    TerminalInputField(
                        onText = { text -> session?.write(text) },
                        onBackspace = { session?.write(byteArrayOf(0x7f)) },
                        focusRequester = focusRequester,
                        modifier = Modifier.size(1.dp),
                    )
                }
            }

            if (settings.extraKeys) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.background.copy(alpha = 0.85f))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(KeyMapper.extraKeys.size) { index ->
                        val (label, bytes) = KeyMapper.extraKeys[index]
                        ExtraKey(label, palette.accent, palette.foreground) {
                            session?.write(bytes)
                        }
                    }
                    item {
                        ExtraKey("⏎", palette.accent, palette.foreground) { session?.write("\r") }
                    }
                }
            }
        }

        if (!ready) {
            InstallCard(
                status = installStatus,
                error = installError,
                onRetry = { autoInstallStarted = false },
                palette = palette,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }

    if (showSettings) {
        SettingsSheet(store = store, onDismiss = { showSettings = false })
    }
}

@Composable
private fun TabBar(
    tabs: List<TerminalSession>,
    activeId: Long?,
    mode: Int,
    palette: io.rustterm.ui.TerminalPalette,
    onSelect: (Long) -> Unit,
    onClose: (Long) -> Unit,
    onNewTab: () -> Unit,
    onPaste: () -> Unit,
    onStorage: () -> Unit,
    onHideKeyboard: () -> Unit,
    onSettings: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.background.copy(alpha = 0.92f))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { tab ->
                val selected = tab.id == activeId
                val tabTitle by tab.title.collectAsState()
                Row(
                    modifier = Modifier
                        .background(
                            if (selected) palette.accent.copy(alpha = 0.25f) else Color.Transparent,
                            RoundedCornerShape(6.dp),
                        )
                        .clickable { onSelect(tab.id) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        tabTitle.ifEmpty { tab.name },
                        color = if (selected) palette.foreground else palette.foreground.copy(alpha = 0.55f),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                    IconButton(onClick = { onClose(tab.id) }, modifier = Modifier.size(20.dp)) {
                        Icon(
                            Icons.Filled.Close,
                            "Close tab",
                            tint = palette.foreground.copy(alpha = 0.5f),
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
            IconButton(onClick = onNewTab, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Filled.Add, "New tab", tint = palette.foreground.copy(alpha = 0.7f))
            }
        }

        ModeBadge(mode, palette)
        IconButton(onClick = onPaste, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Filled.ContentPaste, "Paste", tint = palette.foreground.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
        }
        IconButton(onClick = onStorage, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Filled.FolderOpen, "Setup storage", tint = palette.foreground.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
        }
        IconButton(onClick = onHideKeyboard, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Filled.KeyboardHide, "Hide keyboard", tint = palette.foreground.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
        }
        IconButton(onClick = onSettings, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Filled.Settings, "Settings", tint = palette.foreground.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ModeBadge(mode: Int, palette: io.rustterm.ui.TerminalPalette) {
    val (label, color) = when (mode) {
        1 -> "debian" to Color(0xFF69F0AE)
        0 -> "android" to Color(0xFFFFB74D)
        else -> "" to palette.foreground
    }
    if (label.isNotEmpty()) {
        Box(
            modifier = Modifier
                .background(color.copy(alpha = 0.18f), RoundedCornerShape(4.dp))
                .padding(horizontal = 5.dp, vertical = 2.dp),
        ) {
            Text(label, color = color, fontSize = 9.sp, maxLines = 1)
        }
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
    onRetry: () -> Unit,
    palette: io.rustterm.ui.TerminalPalette,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.padding(24.dp)) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Setting up Debian", style = MaterialTheme.typography.titleMedium)
            Text(
                "First launch downloads a Debian userland and PRoot, installs Node.js 24 and mounts shared storage. This happens only once.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
            if (status != null) {
                LinearProgressIndicator(
                    progress = { status.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${status.step}: ${(status.fraction * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
            } else if (error != null) {
                Text(error, color = Color(0xFFFF6B6B), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                Button(onClick = onRetry) { Text("Retry") }
            } else {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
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
