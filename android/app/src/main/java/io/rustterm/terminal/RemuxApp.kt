package io.rustterm.terminal

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import kotlin.system.exitProcess

/** Preserves the last fatal JVM exception locally, for diagnosis after an unexpected exit. */
class RemuxApp : Application() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiLocale.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        migrateLegacyPreferences(this)
        // Record the start before any terminal work. A SIGKILL/SIGSEGV won't run
        // onDestroy or the JVM exception handler; Android 11+ can still tell us
        // why the *previous* app process disappeared on the next launch.
        try {
            val pref = getSharedPreferences(DIAGNOSTICS, MODE_PRIVATE)
            val last = pref.getLong(LAST_START, 0L)
            pref.edit().putLong(PREVIOUS_START, last)
                .putLong(LAST_START, System.currentTimeMillis()).commit()
        } catch (e: RuntimeException) {
            // A damaged preferences file must never crash the Application before
            // the recovery launcher has had a chance to open.
            Log.e("RemuxCrash", "Could not record application start", e)
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val stack = error.stackTraceToString().take(24_000)
                File(filesDir, CRASH_FILE).writeText(
                    "Thread: ${thread.name}\nAndroid: ${android.os.Build.VERSION.RELEASE} " +
                        "(API ${android.os.Build.VERSION.SDK_INT})\n\n$stack"
                )
            } catch (_: Exception) {
                // Never hide the original exception if storage is unavailable.
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Log.e("RemuxCrash", "Uncaught exception", error)
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    companion object {
        /** Old builds stored every setting under the "kaldex" name. */
        private fun migrateLegacyPreferences(context: Context) {
            try {
                val legacy = context.getSharedPreferences("kaldex", Context.MODE_PRIVATE)
                val current = context.getSharedPreferences("rustterm", Context.MODE_PRIVATE)
                if (current.all.isNotEmpty() || legacy.all.isEmpty()) return
                val editor = current.edit()
                for ((key, value) in legacy.all) when (value) {
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                }
                editor.commit()
                legacy.edit().clear().apply()
            } catch (_: RuntimeException) {
                // Losing old preferences is better than refusing to start.
            }
        }

        private const val CRASH_FILE = "last-crash.log"
        private const val DIAGNOSTICS = "process-diagnostics"
        private const val LAST_START = "last-start"
        private const val PREVIOUS_START = "previous-start"
        private const val LAST_REPORTED = "last-reported"
        private const val STARTUP_PHASE = "startup-phase"
        private const val STARTUP_PHASE_AT = "startup-phase-at"

        /** Synchronous: the process may terminate immediately after the next operation. */
        fun markStartupPhase(context: Context, phase: String) {
            try {
                context.getSharedPreferences(DIAGNOSTICS, Context.MODE_PRIVATE).edit()
                    .putString(STARTUP_PHASE, phase)
                    .putLong(STARTUP_PHASE_AT, System.currentTimeMillis())
                    .commit()
            } catch (e: RuntimeException) {
                Log.e("RemuxCrash", "Could not record startup phase: $phase", e)
            }
        }

        fun markStartupReady(context: Context) = markStartupPhase(context, "ready")

        fun previousIncompleteStartup(context: Context): String? = try {
            val sp = context.getSharedPreferences(DIAGNOSTICS, Context.MODE_PRIVATE)
            val phase = sp.getString(STARTUP_PHASE, null)
            val stamp = sp.getLong(STARTUP_PHASE_AT, 0L)
            val age = System.currentTimeMillis() - stamp
            if (phase == null || phase == "ready" || stamp <= 0L || age < 0L || age > 24L * 60 * 60 * 1000) {
                null
            } else {
                "Previous launch stopped before startup completed. Last stage: $phase"
            }
        } catch (e: RuntimeException) {
            Log.e("RemuxCrash", "Could not inspect startup phase", e)
            null
        }

        fun storeStartupError(context: Context, error: Throwable) {
            try {
                File(context.filesDir, CRASH_FILE).writeText(
                    "Recoverable startup error (${error.javaClass.name}):\n" + error.stackTraceToString().take(24_000)
                )
                markStartupPhase(context, "startup-error")
            } catch (e: Exception) {
                Log.e("RemuxCrash", "Failed to save startup diagnostic", e)
            }
        }

        /** Android's exit history supplements the JVM handler for native crashes and OS kills. */
        fun takePreviousProcessExit(context: Context): String? {
            if (Build.VERSION.SDK_INT < 30) return null
            return try {
                val pref = context.getSharedPreferences(DIAGNOSTICS, Context.MODE_PRIVATE)
                val previousStart = pref.getLong(PREVIOUS_START, 0L)
                if (previousStart == 0L) return null
                val lastReported = pref.getLong(LAST_REPORTED, 0L)
                val activityManager = context.getSystemService(ActivityManager::class.java) ?: return null
                val exit = activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .firstOrNull {
                        it.processName == context.packageName &&
                            it.timestamp >= previousStart && it.timestamp > lastReported &&
                            it.reason in setOf(
                                ApplicationExitInfo.REASON_CRASH,
                                ApplicationExitInfo.REASON_CRASH_NATIVE,
                                ApplicationExitInfo.REASON_ANR,
                                ApplicationExitInfo.REASON_LOW_MEMORY,
                                ApplicationExitInfo.REASON_SIGNALED,
                                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
                            )
                    } ?: return null
                pref.edit().putLong(LAST_REPORTED, exit.timestamp).apply()
                val reason = when (exit.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "Uncaught Java/Kotlin exception"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash (SIGSEGV/SIGABRT)"
                    ApplicationExitInfo.REASON_ANR -> "App not responding (ANR)"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "Android terminated the process due to low memory"
                    ApplicationExitInfo.REASON_SIGNALED -> "Process terminated by signal"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Excessive resource usage"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Process initialization failed"
                    else -> "Unexpected process termination"
                }
                "Android recorded the previous app process exit:\n" +
                    "Reason: $reason\n" +
                    "Status/signal: ${exit.status}\n" +
                    "Time (Unix ms): ${exit.timestamp}\n" +
                    "Details: ${exit.description?.take(450) ?: "not provided"}\n\n" +
                    "This is Android's recorded process-exit reason, not a full native stack trace."
            } catch (e: RuntimeException) {
                Log.w("RemuxCrash", "Cannot inspect Android process exit history", e)
                null
            }
        }

        fun takeLastCrash(context: Context): String? {
            val file = File(context.filesDir, CRASH_FILE)
            if (!file.isFile) return null
            return try {
                val report = file.readText().take(24_000)
                file.delete()
                report
            } catch (e: Exception) {
                Log.w("RemuxCrash", "Cannot read last crash", e)
                null
            }
        }
    }
}
