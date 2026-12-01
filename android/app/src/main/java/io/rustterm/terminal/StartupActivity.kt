package io.rustterm.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Lightweight launcher: the user can recover a startup crash without entering
 * the MainActivity/SessionService code that may have caused it in the first place.
 * This screen uses only platform views, no theme fonts, native libraries or PTYs.
 */
class StartupActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiLocale.wrap(newBase))
    }
    companion object {
        private const val STORAGE_ONBOARDING = "remux-first-run-storage"
        private const val STORAGE_DECIDED = "storage-choice-made"
        private const val DISTRO_DECIDED = "distro-choice-made"
        private const val STORAGE_REQUEST_PENDING = "storage-request-pending"
        private const val REQ_FIRST_RUN_STORAGE = 73
    }
    private fun tr(s: String): String = L10n.t(this, s)

    private var storageRequestPending = false

    private fun firstRunStorageNeeded(): Boolean {
        val freshLinuxSetup = Distro.installed(this).isEmpty() && !Prefs.setupDismissed(this)
        val asked = getSharedPreferences(STORAGE_ONBOARDING, MODE_PRIVATE)
            .getBoolean(STORAGE_DECIDED, false)
        return FirstRunStorageFlow.shouldOffer(freshLinuxSetup, StorageSetup.hasAccess(this), asked)
    }

    /** Never show the same first-run permission prompt again after the user chooses either option. */
    private fun recordStorageDecision() {
        getSharedPreferences(STORAGE_ONBOARDING, MODE_PRIVATE).edit()
            .putBoolean(STORAGE_DECIDED, true).apply()
    }

    private fun distroPrefs() = Distro.prefs(this)

    private fun firstRunDistroNeeded(): Boolean =
        Distro.installed(this).isEmpty() && !Prefs.setupDismissed(this) &&
            !distroPrefs().getBoolean(DISTRO_DECIDED, false)

    private fun recordDistroDecision() {
        distroPrefs().edit().putBoolean(DISTRO_DECIDED, true).apply()
    }

    /**
     * First launch picks the Linux guest: Ubuntu (default), Debian or Kali.
     * The choice is stored, so a returning user is asked only once.
     */
    private fun showDistroOnboarding() {
        fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
        val surface = Color.rgb(22, 22, 30)
        val accent = Color.rgb(124, 224, 195)
        val muted = Color.rgb(176, 176, 184)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(28))
            setBackgroundColor(Color.rgb(10, 10, 10))
        }
        column.addView(TextView(this).apply {
            text = tr("Choose your Linux")
            textSize = 23f
            setTextColor(Color.WHITE)
        })
        column.addView(TextView(this).apply {
            text = tr("Remux installs one distribution now. You can remove it and install another later from Settings.")
            textSize = 15f
            setTextColor(muted)
            setPadding(0, dp(10), 0, dp(20))
        })
        io.rustterm.distro.DistroCatalog.all.forEachIndexed { index, def ->
            val recommended = index == 0
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                minimumHeight = dp(84)
                isClickable = true
                isFocusable = true
                contentDescription = "${def.title} ${def.release}, " +
                    if (recommended) tr("recommended") else tr("choose")
                background = GradientDrawable().apply {
                    setColor(surface)
                    setStroke(dp(if (recommended) 2 else 1), if (recommended) accent else Color.rgb(48, 48, 56))
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener {
                    Distro.select(this@StartupActivity, def.id)
                    recordDistroDecision()
                    // Storage consent stays its own step; it applies to every guest.
                    if (firstRunStorageNeeded()) showStorageOnboarding() else openApp(safe = false)
                }
            }
            card.addView(TextView(this).apply {
                text = "${def.title} ${def.release}"
                textSize = 18f
                setTextColor(Color.WHITE)
            })
            card.addView(TextView(this).apply {
                text = when (def.id) {
                    "debian" -> tr("Stable base for servers and everyday work.")
                    "kali" -> tr("Security toolkit image with nmap and Metasploit available.")
                    else -> tr("Recommended: newest packages and the widest documentation.")
                }
                textSize = 14f
                setTextColor(muted)
                setPadding(0, dp(4), 0, dp(6))
            })
            card.addView(TextView(this).apply {
                text = "≈${def.approxDownloadMb} MB " + tr("download") +
                    "  ·  ≈${def.approxDiskMb} MB " + tr("installed")
                textSize = 13f
                setTextColor(if (recommended) accent else muted)
            })
            column.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) })
        }
        column.addView(TextView(this).apply {
            text = tr("Every image is checked against its vendor SHA-256 before it is unpacked.")
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(8), 0, 0)
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    /** First-run storage consent runs before MainActivity displays Linux installation. */
    private fun showStorageOnboarding() {
        fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(28))
            setBackgroundColor(Color.rgb(10, 10, 10))
        }
        column.addView(TextView(this).apply {
            text = "Setup Shared Storage"
            textSize = 23f
            setTextColor(Color.WHITE)
        })
        column.addView(TextView(this).apply {
            text = tr("Before installing Linux, Remux can request access to shared storage. " +
                "This lets Linux use Downloads, Documents and other shared folders via ~/storage. " +
                "Android requires you to enable All files access in Settings; Remux cannot grant it itself. " +
                "You can skip this step and install Linux without shared storage, then enable it later in Settings.")
            textSize = 15f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(16), 0, dp(16))
        })
        column.addView(Button(this).apply {
            text = tr("Open Android access settings")
            setOnClickListener {
                recordStorageDecision()
                storageRequestPending = true
                try {
                    StorageSetup.request(this@StartupActivity, REQ_FIRST_RUN_STORAGE)
                } catch (error: Exception) {
                    storageRequestPending = false
                    android.util.Log.w("RemuxStorage", "Cannot open Android storage settings", error)
                    // The app must remain usable even if OEM firmware has no settings activity.
                    openApp(safe = false)
                }
            }
        })
        column.addView(Button(this).apply {
            text = tr("Install Linux without shared storage")
            setOnClickListener {
                recordStorageDecision()
                openApp(safe = false)
            }
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    private fun completeFirstRunStorage() {
        if (!storageRequestPending) return
        storageRequestPending = false
        if (StorageSetup.hasAccess(this)) {
            // The Linux rootfs may not exist yet. Distro.linuxSpec will create its links later.
            runCatching { StorageSetup.finish(this) }
                .onFailure { android.util.Log.w("RemuxStorage", "Shared storage links not ready", it) }
        }
        openApp(safe = false)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FIRST_RUN_STORAGE) completeFirstRunStorage()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_FIRST_RUN_STORAGE) completeFirstRunStorage()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        storageRequestPending = savedInstanceState?.getBoolean(STORAGE_REQUEST_PENDING) ?: false
        val earlierCrash = RemuxApp.takeLastCrash(this)
        val androidExit = RemuxApp.takePreviousProcessExit(this)
        val unfinished = RemuxApp.previousIncompleteStartup(this)
        val report = listOfNotNull(earlierCrash, androidExit, unfinished)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n\n---\n\n")
        if (report.isNotEmpty()) {
            // Recovery always takes precedence; no permission flow should conceal a crash.
            showRecovery(report)
        } else {
            // Offer the guest picker once, then shared-storage setup, then the terminal.
            // Skipping remains possible; never silently grant Android permissions.
            when {
                storageRequestPending -> showStorageOnboarding()
                firstRunDistroNeeded() -> showDistroOnboarding()
                firstRunStorageNeeded() -> showStorageOnboarding()
                else -> openApp(safe = false)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // System Settings may recreate our Activity before it delivers a result.
        // Restore the pending permission request rather than trapping the user
        // on the onboarding screen after they return.
        if (storageRequestPending) completeFirstRunStorage()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STORAGE_REQUEST_PENDING, storageRequestPending)
        super.onSaveInstanceState(outState)
    }

    private fun openApp(safe: Boolean) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            if (safe) putExtra(MainActivity.EXTRA_SAFE_START, true)
        })
        finish()
    }

    private fun showRecovery(report: String) {
        fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setBackgroundColor(Color.rgb(22, 22, 30))
        }
        column.addView(TextView(this).apply {
            text = tr("Remux startup recovery")
            textSize = 23f
            setTextColor(Color.WHITE)
        })
        column.addView(TextView(this).apply {
            text = tr("Android recorded an unexpected termination or an unfinished startup. ") +
                tr("The error report below can identify whether the app crashed or was killed by the system.")
            textSize = 15f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(12), 0, dp(16))
        })
        column.addView(Button(this).apply {
            text = tr("Copy diagnostic log")
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("Remux startup diagnostics", report)
                )
            }
        })
        column.addView(Button(this).apply {
            text = tr("Open without starting terminal")
            setOnClickListener { openApp(safe = true) }
        })
        column.addView(Button(this).apply {
            text = tr("Try normal startup")
            setOnClickListener { openApp(safe = false) }
        })
        column.addView(TextView(this).apply {
            text = report.take(16_000)
            textSize = 12f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(0, dp(20), 0, 0)
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }
}
