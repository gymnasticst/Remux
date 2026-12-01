package io.rustterm.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import io.rustterm.distro.LaunchSpec

/** Keeps terminal sessions alive across Activity recreation, window resizes and backgrounding. */
class SessionService : Service() {

    inner class LocalBinder : Binder() {
        val service: SessionService get() = this@SessionService
    }

    private val binder = LocalBinder()
    private var foreground = false
    private val main = Handler(Looper.getMainLooper())
    /** Set by the Activity: notifications are suppressed while the terminal is on screen. */
    @Volatile var uiVisible = false
    /** True only if Android actually accepted startForeground(). */
    val isForeground: Boolean get() = foreground
    var foregroundError: String? = null
        private set
    /** Optional Activity notification; never used to own a shell's lifetime. */
    var onForegroundFailure: ((String) -> Unit)? = null
    val sessions = ArrayList<TerminalSession>()
    /** Exclusive APT maintenance may run only when no other guest session exists. */
    private var systemMaintenanceSession: TerminalSession? = null
    val isMaintenanceActive: Boolean get() = systemMaintenanceSession != null
    /** Remains valid while the Activity is recreated; never persists across process death. */
    private var selectedSession: TerminalSession? = null

    fun rememberSelectedSession(session: TerminalSession) {
        if (sessions.any { it === session }) selectedSession = session
    }

    fun restoredSelectedSession(): TerminalSession? = SessionChoice.restore(sessions, selectedSession)

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        // Binding to show the first-run setup screen must not start an FGS.
        // Foreground access is requested only after a shell was actually created.
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "RustTerm terminal sessions", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(COMMAND_CHANNEL, "Command results", NotificationManager.IMPORTANCE_DEFAULT)
            )
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot create notification channel", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT) {
            exitAll()
        } else if (sessions.isNotEmpty()) {
            try {
                if (foreground) updateNotification() else enterForeground()
                foregroundError = null
            } catch (e: RuntimeException) {
                // Android's FGS start deadline still applies when promotion fails;
                // stopping the started service avoids killing the whole process.
                foregroundError = "Android rejected background terminal mode: ${e.message ?: e.javaClass.simpleName}"
                Log.e(TAG, foregroundError, e)
                try {
                    onForegroundFailure?.invoke(foregroundError!!)
                } catch (callbackError: RuntimeException) {
                    Log.w(TAG, "Foreground failure callback failed", callbackError)
                } finally {
                    stopSelfResult(startId)
                }
            }
        } else {
            // The shell exited before this callback: no FGS is required.
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    /** Service-owned first-run operation survives Activity recreation. */
    fun startBootstrap() = FirstRunBootstrap.start(applicationContext)

    fun newSession(cols: Int, rows: Int, spec: LaunchSpec, firstTab: Boolean = false): TerminalSession? {
        if (!SessionAdmission.allow(sessions.size, systemMaintenanceSession != null,
                                    spec.title == "SystemMaintenance")) return null
        val s = TerminalSession.start(spec, cols, rows, Prefs.scrollbackMb(this) * 1024 * 1024) ?: return null
        if (spec.title == "SystemMaintenance") systemMaintenanceSession = s
        s.onOwnerExit = { release(s) }
        s.onCommandFinished = { code, seconds -> main.post { notifyCommandFinished(s, code, seconds) } }
        if (firstTab) sessions.add(0, s) else sessions.add(s)
        updateNotification()
        return s
    }

    fun release(session: TerminalSession) {
        if (!sessions.remove(session)) return // a UI close and a PTY exit can both arrive
        if (systemMaintenanceSession === session) systemMaintenanceSession = null
        // This service owns setup-session completion even while no Activity is
        // bound. The next launch can then resume without a stale in-memory lock.
        if (session.defaultTitle == "Setup") FirstRunBootstrap.consoleExited()
        selectedSession = SessionChoice.restore(sessions, selectedSession)
        session.onOwnerExit = null
        session.onCommandFinished = null
        session.release()
        if (sessions.isEmpty()) {
            leaveForeground()
            stopSelf()
        } else updateNotification()
    }

    fun exitAll() {
        sessions.toList().forEach {
            if (it.defaultTitle == "Setup") FirstRunBootstrap.consoleExited()
            it.onOwnerExit = null
            it.release()
        }
        sessions.clear()
        systemMaintenanceSession = null
        selectedSession = null
        leaveForeground()
        stopSelf()
    }

    private fun leaveForeground() {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
    }

    override fun onDestroy() {
        Log.w(TAG, "SessionService destroyed with ${sessions.size} active sessions; foreground=$foreground")
        sessions.toList().forEach {
            if (it.defaultTitle == "Setup") FirstRunBootstrap.consoleExited()
            it.onOwnerExit = null
            it.release()
        }
        sessions.clear()
        systemMaintenanceSession = null
        selectedSession = null
        leaveForeground()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping away the Activity is not an explicit request to stop shell jobs.
        // A started foreground service remains eligible to run in the background.
        Log.i(TAG, "Task removed; retaining ${sessions.size} terminal sessions")
        super.onTaskRemoved(rootIntent)
    }

    /** Posts "command finished" only when the app is in the background and the command was long. */
    private fun notifyCommandFinished(session: TerminalSession, code: Int, seconds: Long) {
        if (uiVisible || seconds < MIN_COMMAND_SECONDS) return
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = if (code == 0) L10n.t(this, "Command finished") else L10n.t(this, "Command failed") + " ($code)"
        val text = session.title + " · " + seconds + " " + L10n.t(this, "s")
        val notification = Notification.Builder(this, COMMAND_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(COMMAND_NOTIF_BASE + session.id, notification)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot post the command notification", e)
        }
    }

    private fun buildNotification(): Notification {
        val exit = PendingIntent.getService(
            this, 0, Intent(this, SessionService::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = sessions.size
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(L10n.t(this, "Terminal sessions") + ": $n")
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), L10n.t(this, "Exit"), exit
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private fun enterForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        foreground = true
    }

    private fun updateNotification() {
        if (!foreground) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot update notification", e)
        }
    }

    companion object {
        private const val TAG = "RustTermService"
        private const val CHANNEL_ID = "sessions"
        private const val COMMAND_CHANNEL = "commands"
        private const val COMMAND_NOTIF_BASE = 1000
        private const val MIN_COMMAND_SECONDS = 5L
        private const val NOTIF_ID = 1
        const val ACTION_EXIT = "io.rustterm.terminal.EXIT"
    }
}
