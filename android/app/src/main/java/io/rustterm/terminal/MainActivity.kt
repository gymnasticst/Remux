package io.rustterm.terminal

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import io.rustterm.config.ClipAction
import io.rustterm.config.ClipboardShortcuts
import io.rustterm.config.KeyKind
import io.rustterm.config.KeyLayout
import io.rustterm.config.KeySpec
import io.rustterm.distro.LaunchSpec
import io.rustterm.distro.Progress
import io.rustterm.distro.Stage
import java.io.File

/**
 * macOS-style tab bar + terminal + extra keys. Sessions are owned by [SessionService]; this Activity can be
 * destroyed, resized (DeX free-form window) or re-created without touching them.
 */
class MainActivity : Activity() {
    private fun tr(s: String): String = L10n.t(this, s)
    private val stickyCtrlKey = "rustterm-sticky-ctrl"
    private val stickyAltKey = "rustterm-sticky-alt"
    private val updatesRequestedKey = "rustterm-updates-requested-this-activity"
    private val backupExportKey = "rustterm-pending-saf-export"


    private var service: SessionService? = null
    private lateinit var tabStrip: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var term: TerminalView
    private lateinit var emptyHint: TextView
    private lateinit var keysPanel: LinearLayout
    private lateinit var setupCard: SetupCard
    private val ctrlKeys = ArrayList<TextView>()
    private val altKeys = ArrayList<TextView>()
    private var installTask: Distro.Task? = null
    private var installingDef: io.rustterm.distro.DistroDef? = null
    private var current: TerminalSession? = null
    // Only detach callbacks installed by *this* Activity. A new DeX window or
    // replacement Activity may already have rewired the same service sessions.
    private val ownedExitListeners = HashMap<TerminalSession, (Int) -> Unit>()
    private val ownedEventListeners = HashMap<TerminalSession, (Char, String) -> Unit>()
    private val foregroundFailureListener: (String) -> Unit = { reason ->
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, "$reason. Sessions may stop when the app is closed.", Toast.LENGTH_LONG).show()
        }
    }
    private val handler = Handler(Looper.getMainLooper())

    private var seenVersion = 0
    private var seenThemeKey = ""
    private var storagePending = false
    private var storageDialogShowing = false
    private var pendingBackupExportName: String? = null
    private var lastBell = 0L
    private var startupFailed = false
    private var serviceBound = false
    private var pendingSpec: LaunchSpec? = null
    // When the session service is not yet bound, open the normal guest shell first.
    // Other tabs remain available while the first bootstrap session installs tools.
    private var pendingReToolsInstall: io.rustterm.distro.DistroDef? = null
    /** One update session per Activity launch; never hijack the chosen shell. */
    private var automaticUpdatesRequested = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (startupFailed) return
            try {
                service = (binder as SessionService.LocalBinder).service
                onServiceReady()
            } catch (error: Exception) {
                showStartupError(error)
            } catch (error: LinkageError) {
                showStartupError(error)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    private fun dp(v: Float) = Ui.dpi(this, v)

    // ---- lifecycle ------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KaldexApp.markStartupPhase(this, "MainActivity.onCreate")
        try {
            initializeUi(savedInstanceState)
        } catch (error: Exception) {
            showStartupError(error)
        } catch (error: LinkageError) {
            showStartupError(error)
        }
    }

    private fun initializeUi(savedInstanceState: Bundle?) {
        automaticUpdatesRequested = savedInstanceState?.getBoolean(updatesRequestedKey) ?: false
        pendingBackupExportName = savedInstanceState?.getString(backupExportKey)
        Ui.apply(this)
        Ui.styleWindow(this)
        seenVersion = Prefs.version(this)
        seenThemeKey = Prefs.themeKey(this)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        applyKeepScreenOn()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BAR)
        }

        // Tab bar (macOS style): equal-width tabs, centred titles, close button on the left, "+" on the right.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(3f), dp(4f), dp(3f))
        }
        tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) rebuildTabs() }
        }
        tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScroll.addView(tabStrip, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        topBar.addView(tabScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        val addBtn = Ui.iconButton(this, R.drawable.ic_add, Ui.TEXT, 32f, 18f).apply { setOnClickListener { plusAction() } }
        val moreBtn = Ui.iconButton(this, R.drawable.ic_more, Ui.TEXT, 32f, 18f).apply { setOnClickListener { showMenu(it) } }
        topBar.addView(addBtn, LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { marginStart = dp(4f) })
        topBar.addView(moreBtn, LinearLayout.LayoutParams(dp(32f), dp(32f)))
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)))

        term = TerminalView(this).apply {
            stickyCtrl = savedInstanceState?.getBoolean(stickyCtrlKey) ?: false
            stickyAlt = savedInstanceState?.getBoolean(stickyAltKey) ?: false
        }
        setupCard = SetupCard(this)
        val termHost = FrameLayout(this)
        termHost.addView(term, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        emptyHint = TextView(this).apply {
            text = tr("No terminal sessions\nTap + to open a new shell")
            gravity = Gravity.CENTER
            setTextColor(Ui.TEXT)
            textSize = 15f
            visibility = View.GONE
            setOnClickListener { plusAction() }
        }
        termHost.addView(emptyHint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        termHost.addView(setupCard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // The real terminal occupies the entire available area. No startup media,
        // overlay or extra view may steal PTY space or keyboard focus.
        root.addView(termHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setupCard.onInstall = { def ->
            if (Distro.isInstalled(this, def)) {
                Distro.select(this, def.id)
                setupCard.hide()
                openTab(Distro.linuxSpec(this, def))
            } else {
                Distro.select(this, def.id)
                startInstall()
            }
        }
        setupCard.onSkip = {
            Prefs.setSetupDismissed(this, true)
            setupCard.hide()
            if (service?.sessions?.isEmpty() != false) openTab(Distro.androidSpec(this))
        }
        setupCard.onCancel = { installTask?.cancel() }

        keysPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BAR)
            setPadding(dp(4f), dp(2f), dp(4f), dp(4f))
        }
        root.addView(keysPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout()
                )
                v.setPadding(i.left, i.top, i.right, i.bottom)
                insets
            }
        }

        term.onStickyConsumed = { refreshSticky() }
        rebuildKeysPanel()
        updateKeysVisibility(resources.configuration)

        // A recovery launch must never automatically create a terminal, start a service,
        // or prompt for a notification permission.
        if (intent.getBooleanExtra(EXTRA_SAFE_START, false)) {
            setupCard.hide()
            emptyHint.text = tr("Recovery mode\n\nTerminal startup is disabled.\nOpen Settings from the menu, or restart normally.")
            emptyHint.visibility = View.VISIBLE
            term.visibility = View.GONE
            scheduleStartupReady()
            return
        }

        // A fresh installation opens the regular terminal immediately; the
        // first tab streams Android-side download progress before execing PRoot.
        ensureServiceBound()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
        scheduleStartupReady()
    }

    private fun scheduleStartupReady() {
        handler.postDelayed({
            if (!startupFailed && !isFinishing && !isDestroyed) KaldexApp.markStartupReady(this)
        }, 2000)
    }

    private fun ensureServiceBound() {
        if (serviceBound) return
        KaldexApp.markStartupPhase(this, "Binding SessionService")
        if (!bindService(Intent(this, SessionService::class.java), conn, Context.BIND_AUTO_CREATE)) {
            throw IllegalStateException("Android could not bind SessionService")
        }
        serviceBound = true
    }

    /** Keep the Activity alive even if the first UI layout or service callback fails. */
    private fun showStartupError(error: Throwable) {
        startupFailed = true
        handler.removeCallbacksAndMessages(null)
        android.util.Log.e("KaldexStartup", "Startup initialization failed", error)
        KaldexApp.storeStartupError(this, error)
        val report = error.stackTraceToString().take(12_000)
        val message = TextView(this).apply {
            text = tr("RustTerm could not initialize\n\n") +
                report.take(3500) + "\n\nCopy the error and send it with the APK version."
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(dp(18f), dp(24f), dp(18f), dp(24f))
            setTextIsSelectable(true)
        }
        val copy = android.widget.Button(this).apply {
            text = tr("Copy diagnostic log")
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("Kaldex startup error", report)
                )
                Toast.makeText(this@MainActivity, tr("Diagnostic copied"), Toast.LENGTH_SHORT).show()
            }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF16161E.toInt())
            addView(copy)
            addView(message)
        }
        setContentView(android.widget.ScrollView(this).apply { addView(panel) })
    }

    override fun onResume() {
        super.onResume()
        if (startupFailed || !::term.isInitialized) return
        val v = Prefs.version(this)
        if (v != seenVersion) {
            if (Prefs.themeKey(this) != seenThemeKey) {
                recreate()
                return
            }
            seenVersion = v
            applyKeepScreenOn()
            term.applySettings()
            rebuildKeysPanel()
            updateKeysVisibility(resources.configuration)
            rebuildTabs()
        }
        if (storagePending && StorageSetup.hasAccess(this)) completeStorage()
        requestForegroundIfNeeded()
        // Returning from Android settings must restore keyboard focus without
        // forcing the IME to pop open over the terminal.
        if (current != null && term.visibility == View.VISIBLE && !term.hasFocus()) term.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(updatesRequestedKey, automaticUpdatesRequested)
        outState.putString(backupExportKey, pendingBackupExportName)
        if (::term.isInitialized) {
            outState.putBoolean(stickyCtrlKey, term.stickyCtrl)
            outState.putBoolean(stickyAltKey, term.stickyAlt)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (::term.isInitialized) TerminalMotion.reset(term)
        handler.removeCallbacksAndMessages(null)
        if (::term.isInitialized) term.attach(null)
        if (service?.onForegroundFailure === foregroundFailureListener) {
            service?.onForegroundFailure = null
        }
        ownedExitListeners.forEach { (session, listener) ->
            if (session.onExit === listener) session.onExit = null
        }
        ownedEventListeners.forEach { (session, listener) ->
            if (session.onEvent === listener) session.onEvent = null
        }
        ownedExitListeners.clear()
        ownedEventListeners.clear()
        if (serviceBound) {
            try {
                unbindService(conn)
            } catch (_: IllegalArgumentException) {
            }
            serviceBound = false
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (startupFailed || !::keysPanel.isInitialized) return
        updateKeysVisibility(newConfig)
        rebuildTabs()
    }

    private fun applyKeepScreenOn() {
        if (Prefs.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun updateKeysVisibility(config: Configuration) {
        val hide = when (Prefs.keysMode(this)) {
            1 -> false
            2 -> true
            else -> DexSupport.isDex(config) || DexSupport.hasHardwareKeyboard(config)
        }
        keysPanel.visibility = if (hide) View.GONE else View.VISIBLE
    }

    // ---- menu (actions only; every setting lives in Settings) ------------------------------------

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor, Gravity.END)
        val m = popup.menu
        if (!Distro.isInstalled(this)) m.add(0, 2, 30, "Set up Linux…")
        m.add(0, 3, 31, "New Android shell tab")
        m.add(0, 4, 32, tr("Close tab"))
        if (!StorageSetup.hasAccess(this) || !StorageSetup.isSetUp(this)) m.add(0, 5, 33, "Set up storage access…")
        m.add(0, 6, 34, tr("Settings"))
        m.add(0, 7, 35, "Exit and stop shells")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                2 -> showSetup()
                3 -> openTab(Distro.androidSpec(this))
                4 -> current?.let { closeSession(it) }
                5 -> startStorageSetup()
                6 -> openSettings()
                7 -> {
                    service?.exitAll()
                    finishAndRemoveTask()
                }
            }
            true
        }
        popup.show()
    }

    private fun openSettings() {
        startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS)
    }

    // ---- storage access (termux-setup-storage) ----------------------------------------------------

    /** A program ran `setup-storage`: confirm with the user, then ask Android for the permission. */
    private fun askStorageSetup() {
        if (storageDialogShowing) return
        if (StorageSetup.hasAccess(this)) {
            completeStorage()
            return
        }
        storageDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("Allow access to shared storage?")
            .setMessage(
                "A program in the terminal ran setup-storage. Android will ask for access to all files, then " +
                    "~/storage is created with links to Downloads, Pictures, Music, Movies, DCIM and Documents."
            )
            .setPositiveButton("Continue") { _, _ ->
                storageDialogShowing = false
                startStorageSetup()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> storageDialogShowing = false }
            .setOnCancelListener { storageDialogShowing = false }
            .show()
    }

    private fun startStorageSetup() {
        if (StorageSetup.hasAccess(this)) {
            completeStorage()
            return
        }
        storagePending = true
        StorageSetup.request(this, REQ_STORAGE)
    }

    private fun completeStorage() {
        storagePending = false
        val ok = StorageSetup.finish(this)
        Toast.makeText(this, if (ok) "Storage ready: ~/storage" else "Storage access was not granted", Toast.LENGTH_LONG).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_STORAGE -> if (storagePending) completeStorage()
            REQ_BACKUP_SAF -> {
                val archive = pendingBackupExportName
                pendingBackupExportName = null
                val tree = data?.data
                if (resultCode == RESULT_OK && tree != null && archive != null && BackupSafExport.validName(archive)) {
                    // Slow SAF providers can take time: copy and reread on a worker, not the UI thread.
                    Thread({
                        val result = runCatching { BackupSafExport.export(applicationContext, tree, archive) }
                        runOnUiThread {
                            if (!isDestroyed) Toast.makeText(this,
                                result.fold({ "RustTerm backup exported and verified" },
                                    { "Backup export failed: ${it.message}" }), Toast.LENGTH_LONG).show()
                        }
                    }, "rustterm-backup-saf-export").start()
                }
            }
            REQ_SETTINGS -> {
                data?.getStringExtra("distro_id")?.let { Distro.select(this, it) }
                when (data?.getStringExtra("action")) {
                    "install" -> showSetup()
                    "select" -> if (Distro.isInstalled(this)) openTab(Distro.linuxSpec(this))
                    "reinstall" -> removeLinux { showSetup(); startInstall() }
                    "remove" -> {
                        val name = Distro.selected(this).title
                        removeLinux { Toast.makeText(this, "$name removed", Toast.LENGTH_SHORT).show() }
                    }
                    "storage" -> startStorageSetup()
                    "rustterm_system_update" -> {
                        val def = Distro.selected(this)
                        val rootfs = Distro.rootfs(this, def)
                        when {
                            !Distro.isInstalled(this, def) ||
                                !File(rootfs, "var/lib/rustterm/rustterm-first-run").isFile ->
                                Toast.makeText(this, "Only a managed Ubuntu may be updated", Toast.LENGTH_LONG).show()
                            service?.sessions?.isNotEmpty() != false ->
                                AlertDialog.Builder(this).setTitle("Ubuntu system maintenance")
                                    .setMessage("Close all Ubuntu/terminal tabs before starting system package upgrades. Active sessions will not be stopped automatically.")
                                    .setPositiveButton(android.R.string.ok, null).show()
                            else -> {
                                runCatching {
                                    io.rustterm.distro.ReToolsGuest.ensure(this, rootfs)
                                    val normal = Distro.linuxSpec(this, def)
                                    val shell = def.shell.first()
                                    val script = "rustterm system-update; code=\$?; printf '\\nUbuntu system maintenance finished (exit %s).\\n' \"\$code\"; exit \$code"
                                    val spec = io.rustterm.distro.LaunchSpec(
                                        normal.command,
                                        normal.args.dropLast(def.shell.size) + listOf(shell, "-lc", script),
                                        normal.env + "RUSTTERM_MAINTENANCE_BOOT=1", normal.cwd,
                                        "SystemMaintenance",
                                    )
                                    openTab(spec)
                                }.onFailure { error ->
                                    Toast.makeText(this, "Cannot start maintenance: ${error.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                    "rustterm_menu", "rustterm_retry", "rustterm_update", "rustterm_status", "rustterm_doctor",
                    "rustterm_logs", "rustterm_backup", "rustterm_migrate", "rustterm_opencode" -> {
                        val action = data.getStringExtra("action") ?: return
                        val def = Distro.selected(this)
                        if (!Distro.isInstalled(this, def)) {
                            Toast.makeText(this, "Install Ubuntu before RustTerm", Toast.LENGTH_LONG).show()
                        } else {
                            runCatching {
                                io.rustterm.distro.ReToolsGuest.ensure(this, Distro.rootfs(this, def))
                                val mode = when (action) {
                                    "rustterm_menu" -> "menu"
                                    "rustterm_retry" -> "retry"
                                    "rustterm_update" -> "update"
                                    "rustterm_doctor" -> "doctor"
                                    "rustterm_logs" -> "logs"
                                    "rustterm_migrate" -> "migrate"
                                    "rustterm_backup" -> "backup"
                                    "rustterm_opencode" -> "open-opencode"
                                    else -> "status"
                                }
                                val command = io.rustterm.distro.ReToolsGuest.command(null, mode)
                                val spec = io.rustterm.distro.ReToolsGuest.asTask(
                                    Distro.linuxSpec(this, def), def, command,
                                    label = if (mode == "update") "Updates" else "RustTerm",
                                )
                                openTab(spec)
                            }.onFailure { err ->
                                AlertDialog.Builder(this)
                                    .setTitle("RustTerm")
                                    .setMessage(err.message ?: err.toString())
                                    .setPositiveButton(android.R.string.ok, null)
                                    .show()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && storagePending) completeStorage()
        if (requestCode == REQ_NOTIFICATIONS) requestForegroundIfNeeded()
    }

    // ---- Linux setup ----------------------------------------------------------------------------

    private fun showSetup() {
        setupCard.showIntro(Distro.prootAvailable(this))
    }

    private fun startInstall() {
        if (FirstRunBootstrap.isActive()) {
            Toast.makeText(this, "Finish the first-run installation before manual reinstall", Toast.LENGTH_LONG).show()
            return
        }
        if (installTask != null) return
        val def = Distro.selected(this)
        installingDef = def
        setupCard.showProgress(Progress(Stage.INDEX, 0, 0, ""))
        installTask = Distro.install(this, def, { p -> setupCard.showProgress(p) }, { err -> onInstallDone(err) })
    }

    private fun onInstallDone(err: Throwable?) {
        installTask = null
        val def = installingDef ?: Distro.selected(this)
        installingDef = null
        when {
            err == null -> {
                // A completed download does not guarantee the Ubuntu shell is usable.
                // Keep the setup screen and offer retry instead of throwing on the UI thread.
                if (!Distro.isInstalled(this, def)) {
                    setupCard.showError(
                        "${def.title} was downloaded but the Linux shell could not be verified. " +
                            "The installed files were preserved; retry setup or share a diagnostic report."
                    ) { startInstall() }
                    return
                }
                val spec = runCatching { Distro.linuxSpec(this, def) }.getOrElse { failure ->
                    setupCard.showError(
                        "${def.title} cannot be started: ${failure.message ?: failure.javaClass.simpleName}"
                    ) { startInstall() }
                    return
                }
                Distro.select(this, def.id)
                setupCard.hide()
                Toast.makeText(this, "${def.title} installed", Toast.LENGTH_SHORT).show()
                openTab(spec)
                // A large Ghidra download must never block the normal Linux tab.
                if (def.id == "ubuntu") {
                    if (service != null) startAutomaticReTools(def)
                    else pendingReToolsInstall = def // run after the first shell starts
                }
            }
            err.message == "cancelled" -> showSetup()
            else -> setupCard.showError(err.message ?: err.toString()) { startInstall() }
        }
    }

    /** Manual retry from settings; first-run auto-install stays in its first tab. */
    private fun startAutomaticReTools(def: io.rustterm.distro.DistroDef) {
        runCatching {
            io.rustterm.distro.ReToolsGuest.ensure(this, Distro.rootfs(this, def))
            val baseSpec = Distro.linuxSpec(this, def)
            // asTask only accepts validated `rustterm ...` scripts. Pass the
            // offline policy through the guest environment, not a shell prefix.
            val offlineSpec = if (BuildConfig.RUSTTERM_FULL_BUNDLE) {
                io.rustterm.distro.LaunchSpec(
                    baseSpec.command, baseSpec.args, baseSpec.env + "RUSTTERM_OFFLINE_BOOT=1",
                    baseSpec.cwd, baseSpec.title,
                )
            } else baseSpec
            val spec = io.rustterm.distro.ReToolsGuest.asTask(
                offlineSpec, def,
                if (BuildConfig.RUSTTERM_FULL_BUNDLE) "rustterm doctor"
                else io.rustterm.distro.ReToolsGuest.command("all", "install"),
            )
            openTab(spec)
        }.onFailure { failure ->
            Toast.makeText(this,
                "RE Tools setup was not started: ${failure.message}",
                Toast.LENGTH_LONG).show()
        }
    }

    /** Resume only failed or missing components; preserve the user's live shell. */
    private fun startManagedRetry(def: io.rustterm.distro.DistroDef) {
        if (!UpdatesDecision.shouldOpen(
                managed = File(Distro.rootfs(this, def), "var/lib/rustterm/rustterm-first-run").isFile,
                bootstrapPending = needsFreshBootstrap() || FirstRunBootstrap.isActive() ||
                    (service?.sessions?.any { it.defaultTitle == "SystemMaintenance" } == true),
                hasUpdatesTab = service?.sessions?.any { it.defaultTitle == "Updates" } == true,
                alreadyRequested = automaticUpdatesRequested,
            )) return
        runCatching {
            val root = Distro.rootfs(this, def)
            io.rustterm.distro.ReToolsGuest.ensure(this, root)
            val guest = Distro.linuxSpec(this, def)
            val shell = def.shell.first()
            // After Android reboot, a prior package operation may have left dpkg
            // incomplete. Never blindly resume apt until non-mutating checks pass.
            val command = "printf '\n=== RustTerm LITE safe recovery ===\n'; " +
                "if rustterm dpkg doctor; then rustterm retry; code=\$?; " +
                "else code=1; printf '%s\n' '[PAUSED] APT was not restarted: dpkg requires inspection.' " +
                "'Run: rustterm dpkg doctor' 'After reviewing the diagnosis: rustterm dpkg repair' " +
                "'Then restart the missing tools manually with: rustterm retry'; fi; " +
                "if [ \"\$code\" -eq 0 ]; then rm -f /var/lib/rustterm/first-run-pending-retry; fi; " +
                "printf '\nRustTerm recovery finished (exit %s).\n' \"\$code\"; exec $shell -l"
            val spec = io.rustterm.distro.LaunchSpec(
                guest.command,
                guest.args.dropLast(def.shell.size) + listOf(shell, "-lc", command),
                guest.env, guest.cwd, "Updates",
            )
            if (openTabInternal(spec, firstTab = false, selectTab = false)) {
                automaticUpdatesRequested = true
            }
        }.onFailure { error -> android.util.Log.e("RustTermRetry", "Could not resume missing tools", error) }
    }

    /** Managed Ubuntu installations only; older guests require explicit migration. */
    private fun startAutomaticUpdates(def: io.rustterm.distro.DistroDef) {
        val rootfs = Distro.rootfs(this, def)
        if (!UpdatesDecision.shouldOpen(
                managed = File(rootfs, "var/lib/rustterm/rustterm-first-run").isFile,
                bootstrapPending = needsFreshBootstrap() || FirstRunBootstrap.isActive() ||
                    (service?.sessions?.any { it.defaultTitle == "SystemMaintenance" } == true),
                hasUpdatesTab = service?.sessions?.any { it.defaultTitle == "Updates" } == true,
                alreadyRequested = automaticUpdatesRequested,
            )) return
        runCatching {
            io.rustterm.distro.ReToolsGuest.ensure(this, rootfs)
            val spec = io.rustterm.distro.ReToolsGuest.asTask(
                Distro.linuxSpec(this, def), def, "rustterm watch-updates",
                label = "Updates",
            )
            if (openTabInternal(spec, firstTab = false, selectTab = false)) {
                automaticUpdatesRequested = true
            }
        }.onFailure { failure ->
            android.util.Log.w("RustTermUpdates", "Cannot launch updates", failure)
        }
    }

    private fun removeLinux(then: () -> Unit) {
        if (FirstRunBootstrap.isActive()) {
            AlertDialog.Builder(this)
                .setTitle("Installation in progress")
                .setMessage("The first-run installation is still active. Close it before manually removing Ubuntu to avoid losing data.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val def = Distro.selected(this)
        service?.sessions?.filter { it.defaultTitle == def.id }?.forEach { removeSession(it) }
        Distro.remove(this, def) { err ->
            if (err != null) Toast.makeText(this, "Could not remove: ${err.message}", Toast.LENGTH_LONG).show() else then()
        }
    }

    // ---- sessions -------------------------------------------------------------------------------

    private fun onServiceReady() {
        if (startupFailed || intent.getBooleanExtra(EXTRA_SAFE_START, false)) return
        val svc = service ?: return
        // Saved Android UI state may survive process death; a new service has
        // no live update job and must be allowed to start its own fresh check.
        if (svc.sessions.isEmpty()) automaticUpdatesRequested = false
        svc.onForegroundFailure = foregroundFailureListener
        svc.sessions.forEach { wireSession(it) }
        val requested = pendingSpec
        pendingSpec = null
        if (requested != null) {
            openTab(requested)
            pendingReToolsInstall?.let { def ->
                pendingReToolsInstall = null
                startAutomaticReTools(def)
            }
            if (Distro.isInstalled(this) && !needsFreshBootstrap()) {
                val def = Distro.selected(this)
                val pending = File(Distro.rootfs(this, def),
                    "var/lib/rustterm/first-run-pending-retry").isFile
                if (pending) startManagedRetry(def) else startAutomaticUpdates(def)
            }
            return
        }
        when {
            svc.sessions.isNotEmpty() -> {
                // The foreground service may outlive the Activity. Restore the
                // user's active shell first, without opening another installer.
                switchTo(svc.restoredSelectedSession() ?: svc.sessions.last())
                requestForegroundIfNeeded()
                if (BootstrapDecision.openSetupSession(
                        pending = needsFreshBootstrap(),
                        hasSetupSession = svc.sessions.any { it.defaultTitle == "Setup" },
                        previousFailure = FirstRunBootstrap.hasFailed(this),
                    )) {
                    // A previous bootstrap tab may have been closed while a
                    // download was still running. Restore it as the first tab
                    // without hijacking the currently selected shell.
                    openBootstrapTab(svc, selectTab = false)
                }
                // A foreground service may outlive the Activity. Every new
                // launch checks managed updates without closing/switching tabs.
                if (Distro.isInstalled(this) && !needsFreshBootstrap()) {
                    val def = Distro.selected(this)
                    val pending = File(Distro.rootfs(this, def),
                        "var/lib/rustterm/first-run-pending-retry").isFile
                    if (pending) startManagedRetry(def) else startAutomaticUpdates(def)
                }
            }
            needsFreshBootstrap() -> openBootstrapTab(svc, selectTab = true)
            Distro.isInstalled(this) -> {
                openTab(Distro.linuxSpec(this))
                if (File(Distro.rootfs(this), "var/lib/rustterm/rustterm-first-run").exists()) {
                    if (File(Distro.rootfs(this), "var/lib/rustterm/first-run-pending-retry").isFile) {
                        startManagedRetry(Distro.selected(this))
                    } else {
                        startAutomaticUpdates(Distro.selected(this))
                    }
                }
            }
            else -> openTab(Distro.androidSpec(this))
        }
    }

    private fun needsFreshBootstrap(): Boolean {
        val fresh = FirstRunBootstrap.isPendingFreshInstall(this)
        return if (Distro.isInstalled(this)) {
            fresh && (!File(Distro.rootfs(this), "var/lib/rustterm/rustterm-first-run").isFile ||
                !File(Distro.rootfs(this), "var/lib/rustterm/first-run-report-ready").isFile)
        } else {
            fresh || !Prefs.setupDismissed(this)
        }
    }

    private fun openBootstrapTab(svc: SessionService, selectTab: Boolean) {
        // Never begin an installer unless its PTY watcher was created first.
        // This also prevents a silent background install after PTY launch fails.
        if (openTabInternal(FirstRunBootstrap.consoleSpec(this), firstTab = true, selectTab = selectTab)) {
            FirstRunBootstrap.consoleOpened()
            svc.startBootstrap()
        }
    }

    private fun wireSession(s: TerminalSession) {
        val exitListener: (Int) -> Unit = { onSessionExit(s) }
        val eventListener: (Char, String) -> Unit = { kind, payload -> onSessionEvent(s, kind, payload) }
        ownedExitListeners[s] = exitListener
        ownedEventListeners[s] = eventListener
        s.onExit = exitListener
        s.onEvent = eventListener
    }

    /** Events from the terminal core: titles, bell, OSC 52 clipboard and helper commands. */
    private fun onSessionEvent(s: TerminalSession, kind: Char, payload: String) {
        when (kind) {
            'T' -> rebuildTabs()
            'B' -> if (s === current) bell()
            'C' -> if (Prefs.osc52(this)) setClipboardFromOsc52(payload)
            'X' -> when {
                payload == StorageSetup.COMMAND -> askStorageSetup()
                payload.startsWith("rustterm-backup-export/") ->
                    offerBackupSafExport(payload.removePrefix("rustterm-backup-export/"))
            }
        }
    }

    /** The guest asks Android to pick a SAF folder for a verified private archive.
     * Every request requires explicit user consent; arbitrary shell paths are rejected.
     */
    private fun offerBackupSafExport(name: String) {
        if (!BackupSafExport.validName(name) || pendingBackupExportName != null) return
        AlertDialog.Builder(this)
            .setTitle("Export RustTerm backup")
            .setMessage("Choose an Android folder to save $name and its checksum manifest. Existing files are not deleted.")
            .setPositiveButton("Choose folder") { _, _ ->
                pendingBackupExportName = name
                try {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }, REQ_BACKUP_SAF)
                } catch (error: Exception) {
                    pendingBackupExportName = null
                    Toast.makeText(this, "Android folder picker unavailable: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun bell() {
        val now = SystemClock.uptimeMillis()
        if (now - lastBell < 400) return
        lastBell = now
        when (Prefs.bell(this)) {
            1 -> term.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            2 -> term.flash()
        }
    }

    /** OSC 52: the program (tmux, vim...) copied text; mirror it into the Android clipboard. */
    private fun setClipboardFromOsc52(base64: String) {
        if (base64.length > 4_000_000) return
        val text = try {
            String(Base64.decode(base64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return
        }
        if (text.isEmpty()) return
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    /** Additional tabs never relaunch an installer or automatic updates. */
    private fun plusAction() {
        if (service?.isMaintenanceActive == true) {
            Toast.makeText(this, "Ubuntu package maintenance is active; open new shells after it finishes", Toast.LENGTH_LONG).show()
            return
        }
        if (Distro.isInstalled(this)) openTab(Distro.linuxSpec(this))
        else openTab(Distro.androidSpec(this))
    }

    private fun openTab(spec: LaunchSpec) {
        openTabInternal(spec, firstTab = false, selectTab = true)
    }

    private fun openTabInternal(spec: LaunchSpec, firstTab: Boolean, selectTab: Boolean): Boolean {
        if (service?.isMaintenanceActive == true) {
            Toast.makeText(this, "System maintenance is active; the existing Ubuntu processes must remain idle", Toast.LENGTH_LONG).show()
            return false
        }
        if (intent.getBooleanExtra(EXTRA_SAFE_START, false)) {
            Toast.makeText(this, "Recovery mode: terminal startup is disabled", Toast.LENGTH_LONG).show()
            return false
        }
        val svc = service ?: run {
            pendingSpec = spec
            try {
                ensureServiceBound()
            } catch (error: Exception) {
                showStartupError(error)
            }
            return false
        }
        val s = svc.newSession(term.gridCols, term.gridRows, spec, firstTab)
        if (s == null) {
            AlertDialog.Builder(this)
                .setTitle("Could not start terminal")
                .setMessage(TerminalSession.lastStartError ?: "Unknown error starting the shell")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return false
        }
        wireSession(s)
        setupCard.hide()
        if (selectTab || current == null) switchTo(s) else rebuildTabs()
        requestForegroundIfNeeded()
        return true
    }

    private fun requestForegroundIfNeeded() {
        val svc = service ?: return
        if (svc.sessions.isEmpty() || svc.isForeground || isFinishing || isDestroyed) return
        try {
            // Permission dialogs may temporarily move MainActivity into the
            // background. Retry after returning rather than leaving a live PTY
            // permanently bound-only with no foreground notification.
            startForegroundService(Intent(this, SessionService::class.java))
        } catch (e: RuntimeException) {
            // The shell is still usable in the bound service while Android
            // disallows the background promotion. Do not kill user sessions.
            android.util.Log.w("RustTermForeground", "Foreground session unavailable", e)
        }
    }

    private fun switchTo(s: TerminalSession) {
        val changed = current !== s
        service?.rememberSelectedSession(s)
        current = s
        emptyHint.visibility = View.GONE
        term.visibility = View.VISIBLE
        // Do not animate the terminal's actual frame drawing or PTY output.
        TerminalMotion.reset(term)
        term.attach(s)
        rebuildTabs()
        TerminalMotion.onSessionChanged(term, changed && TerminalMotion.enabled(this))
        term.requestFocus()
    }

    private fun switchToIndex(i: Int) {
        service?.sessions?.getOrNull(i)?.let { switchTo(it) }
    }

    private fun cycleTab(dir: Int) {
        val list = service?.sessions ?: return
        if (list.isEmpty()) return
        val i = list.indexOf(current).let { if (it < 0) 0 else it }
        switchTo(list[(i + dir + list.size) % list.size])
    }

    private fun closeSession(s: TerminalSession) = removeSession(s)

    private fun removeSession(s: TerminalSession) {
        val svc = service ?: return
        svc.release(s)
        if (current === s) {
            current = null
            term.attach(null)
            if (svc.sessions.isNotEmpty()) {
                switchTo(svc.sessions.last())
                return
            }
        }
        if (svc.sessions.isEmpty()) {
            // Only the explicit "Exit and stop shells" menu action closes the app.
            // A shell exit (including Android killing a child process) must not
            // silently finish the entire Activity/task.
            term.visibility = View.GONE
            emptyHint.visibility = View.VISIBLE
        }
        rebuildTabs()
    }

    private fun onSessionExit(s: TerminalSession) {
        val code = s.exitCode ?: 0
        val quickFailure = code != 0 && SystemClock.elapsedRealtime() - s.startedAt < 5000
        val output = if (quickFailure) s.screenText().trim().takeLast(700) else ""
        val kind = s.defaultTitle
        removeSession(s)
        if (quickFailure && !isFinishing && !isDestroyed) showStartFailure(kind, code, output)
    }

    private fun showStartFailure(kind: String, code: Int, output: String) {
        val hint = if (kind == Distro.selected(this).id) {
            "${Distro.selected(this).title} could not start. Try Settings → Terminal → Compatibility mode, or reinstall ${Distro.selected(this).title}.\n\n"
        } else {
            ""
        }
        AlertDialog.Builder(this)
            .setTitle("The shell exited immediately (code $code)")
            .setMessage(hint + output.ifEmpty { "(no output)" })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ---- tabs (macOS style) ---------------------------------------------------------------------

    private fun tabWidthPx(n: Int): Int {
        val avail = if (tabScroll.width > 0) tabScroll.width else resources.displayMetrics.widthPixels - dp(90f)
        val separators = dp(1f) * (n - 1).coerceAtLeast(0)
        return ((avail - separators) / n.coerceAtLeast(1)).coerceIn(dp(96f), dp(220f))
    }

    private fun tabView(s: TerminalSession, index: Int, active: Boolean, widthPx: Int): View {
        val r = Ui.dp(this, 8f)
        val box = FrameLayout(this).apply {
            background = Ui.ripple(if (active) Ui.rounded(Ui.SURFACE_HI, r) else null, r)
            isClickable = true
            isFocusable = true
            setOnClickListener { switchTo(s) }
            setOnLongClickListener {
                showTabMenu(it, s)
                true
            }
        }
        val label = TextView(this).apply {
            text = s.label(index)
            textSize = 12.5f
            gravity = Gravity.CENTER
            typeface = Ui.mono(this@MainActivity).regular
            setTextColor(if (active) Ui.TEXT else Ui.MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(26f), 0, dp(26f), 0)
        }
        box.addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val close = ImageView(this).apply {
            setImageDrawable(Ui.tinted(this@MainActivity, R.drawable.ic_close, if (active) Ui.TEXT else Ui.MUTED))
            val p = dp(6f)
            setPadding(p, p, p, p)
            background = Ui.ripple(null, null)
            visibility = if (active) View.VISIBLE else View.GONE
            setOnClickListener { closeSession(s) }
        }
        box.addView(close, FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(4f) })
        // The close button of other tabs appears on hover (mouse in DeX), as in macOS.
        box.setOnHoverListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> close.visibility = View.VISIBLE
                MotionEvent.ACTION_HOVER_EXIT -> if (!active) close.visibility = View.GONE
            }
            false
        }
        // Mouse: middle click closes, right click opens the tab menu.
        box.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN && e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
                when {
                    (e.buttonState and MotionEvent.BUTTON_TERTIARY) != 0 -> {
                        closeSession(s)
                        return@setOnTouchListener true
                    }
                    (e.buttonState and MotionEvent.BUTTON_SECONDARY) != 0 -> {
                        showTabMenu(v, s)
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }
        box.layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.MATCH_PARENT)
        return box
    }

    private fun showTabMenu(anchor: View, s: TerminalSession) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, tr("Rename"))
        popup.menu.add(0, 2, 1, tr("Close"))
        popup.menu.add(0, 3, 2, tr("Close other tabs"))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> renameTab(s)
                2 -> closeSession(s)
                3 -> service?.sessions?.filter { it !== s }?.forEach { removeSession(it) }
            }
            true
        }
        popup.show()
    }

    private fun renameTab(s: TerminalSession) {
        val index = service?.sessions?.indexOf(s) ?: 0
        val input = EditText(this).apply {
            setText(s.customTitle ?: s.label(index))
            setSelectAllOnFocus(true)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Rename tab"))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                s.customTitle = input.text.toString().trim().ifEmpty { null }
                rebuildTabs()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun rebuildTabs() {
        if (!::tabStrip.isInitialized) return
        tabStrip.removeAllViews()
        val sessions = service?.sessions ?: return
        val w = tabWidthPx(sessions.size)
        var activeView: View? = null
        sessions.forEachIndexed { i, s ->
            val active = s === current
            val v = tabView(s, i, active, w)
            if (active) activeView = v
            tabStrip.addView(v)
            val next = sessions.getOrNull(i + 1)
            if (next != null && !active && next !== current) {
                tabStrip.addView(
                    View(this).apply { setBackgroundColor(Ui.DIVIDER) },
                    LinearLayout.LayoutParams(dp(1f), dp(14f)),
                )
            } else if (next != null) {
                tabStrip.addView(View(this), LinearLayout.LayoutParams(dp(1f), dp(14f)))
            }
        }
        activeView?.let { v -> tabScroll.post { tabScroll.smoothScrollTo(maxOf(0, v.left - dp(24f)), 0) } }
    }

    // ---- extra keys -----------------------------------------------------------------------------

    private fun refreshSticky() {
        ctrlKeys.forEach { paintSticky(it, term.stickyCtrl) }
        altKeys.forEach { paintSticky(it, term.stickyAlt) }
    }

    private fun paintSticky(v: TextView, on: Boolean) {
        val r = dp(10f).toFloat()
        v.background = Ui.ripple(Ui.rounded(if (on) Ui.ACCENT else Ui.SURFACE, r), r)
        v.setTextColor(if (on) Ui.ON_ACCENT else Ui.TEXT)
    }

    private fun attachKeyBehavior(v: View, repeat: Boolean, action: () -> Unit) {
        var repeater: Runnable? = null
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    if (Prefs.haptics(this)) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    action()
                    if (repeat) {
                        val r = object : Runnable {
                            override fun run() {
                                action()
                                handler.postDelayed(this, 55)
                            }
                        }
                        repeater = r
                        handler.postDelayed(r, 380)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    repeater?.let { handler.removeCallbacks(it) }
                    repeater = null
                }
            }
            true
        }
    }

    private fun perform(k: KeySpec) {
        when (k.kind) {
            KeyKind.SPECIAL -> term.sendSpecial(k.code)
            KeyKind.TEXT -> term.typeText(k.text)
            KeyKind.CTRL -> {
                term.stickyCtrl = !term.stickyCtrl
                refreshSticky()
            }
            KeyKind.ALT -> {
                term.stickyAlt = !term.stickyAlt
                refreshSticky()
            }
            KeyKind.COPY -> copySelection()
            KeyKind.PASTE -> term.pasteClipboard()
            KeyKind.SELECT_ALL -> term.selectAll()
            KeyKind.COMBO -> term.sendCombo(k.text, k.ctrl, k.alt)
            KeyKind.KEYBOARD -> term.toggleKeyboard()
        }
    }

    private fun copySelection() {
        if (term.copySelection()) {
            term.clearSelection()
            Toast.makeText(this, android.R.string.copy, Toast.LENGTH_SHORT).show()
        }
    }

    private fun rebuildKeysPanel() {
        keysPanel.removeAllViews()
        ctrlKeys.clear()
        altKeys.clear()
        val rows = KeyLayout.parse(Prefs.keysLayout(this)).ifEmpty { KeyLayout.parse(KeyLayout.DEFAULT) }
        val mono = Ui.mono(this).bold
        val radius = dp(10f).toFloat()
        for (row in rows) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (k in row) {
                val v = TextView(this).apply {
                    text = k.label
                    textSize = if (k.label.length > 4) 11f else 12.5f
                    typeface = mono
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setTextColor(Ui.TEXT)
                    background = Ui.ripple(Ui.rounded(Ui.SURFACE, radius), radius)
                    isClickable = true
                }
                attachKeyBehavior(v, k.repeat) { perform(k) }
                if (k.kind == KeyKind.CTRL) ctrlKeys.add(v)
                if (k.kind == KeyKind.ALT) altKeys.add(v)
                r.addView(v, LinearLayout.LayoutParams(0, dp(42f), 1f).apply { setMargins(dp(3f), dp(3f), dp(3f), dp(3f)) })
            }
            keysPanel.addView(r)
        }
        refreshSticky()
    }

    // ---- hardware keyboard shortcuts (DeX) --------------------------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Hardware/IME keys can arrive while onCreate is still building the UI,
        // while the first-run setup card is displayed, or on the recovery screen.
        // Never access lateinit `term` until it exists and owns an active session;
        // otherwise the first key event throws UninitializedPropertyAccessException.
        if (startupFailed || !::term.isInitialized) return super.dispatchKeyEvent(event)
        if (current == null || term.visibility != View.VISIBLE) return super.dispatchKeyEvent(event)

        if (event.action == KeyEvent.ACTION_DOWN) {
            val ctrl = event.isCtrlPressed
            val shift = event.isShiftPressed
            val alt = event.isAltPressed
            val meta = event.isMetaPressed
            val code = event.keyCode

            val key: Char? = when (code) {
                KeyEvent.KEYCODE_C -> 'c'
                KeyEvent.KEYCODE_V -> 'v'
                KeyEvent.KEYCODE_A -> 'a'
                KeyEvent.KEYCODE_INSERT -> 'i'
                else -> null
            }
            val action = ClipboardShortcuts.decide(Prefs.copyMode(this), key, ctrl, shift, alt, meta, term.hasSelection())
            if (action != null) {
                when (action) {
                    ClipAction.COPY -> if (event.repeatCount == 0) copySelection()
                    ClipAction.PASTE -> term.pasteClipboard()
                    ClipAction.SELECT_ALL -> if (event.repeatCount == 0) term.selectAll()
                }
                return true
            }

            if ((ctrl || meta) && !alt) {
                when (code) {
                    KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> {
                        term.zoomBy(1.1f)
                        return true
                    }
                    KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                        term.zoomBy(1f / 1.1f)
                        return true
                    }
                    KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> if (!shift) {
                        term.resetZoom()
                        return true
                    }
                }
            }
            if (event.repeatCount == 0) {
                val tabMod = (ctrl && shift) || (meta && !ctrl)
                when {
                    tabMod && code == KeyEvent.KEYCODE_T -> {
                        plusAction()
                        return true
                    }
                    tabMod && code == KeyEvent.KEYCODE_W -> {
                        current?.let { closeSession(it) }
                        return true
                    }
                    meta && !ctrl && code == KeyEvent.KEYCODE_COMMA -> {
                        openSettings()
                        return true
                    }
                    ctrl && code == KeyEvent.KEYCODE_TAB -> {
                        cycleTab(if (shift) -1 else 1)
                        return true
                    }
                    (alt || meta) && !ctrl && code in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> {
                        switchToIndex(code - KeyEvent.KEYCODE_1)
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        const val EXTRA_SAFE_START = "io.rustterm.terminal.SAFE_START"
        private const val REQ_STORAGE = 61
        private const val REQ_SETTINGS = 62
        private const val REQ_NOTIFICATIONS = 63
        private const val REQ_BACKUP_SAF = 64
    }
}
