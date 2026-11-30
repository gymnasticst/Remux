package io.rustterm.terminal

import android.content.Context
import android.util.Log
import io.rustterm.distro.DistroDef
import io.rustterm.distro.LaunchSpec
import io.rustterm.distro.ReToolsGuest
import io.rustterm.distro.Progress
import io.rustterm.distro.Stage
import io.rustterm.distro.Ubuntu
import java.io.File

/**
 * A single PTY remains visible during the Android-host guest download and the
 * guest tool installation. The host viewer execs a prepared PRoot launch
 * script only after the verified rootfs exists. A process crash leaves no
 * trusted completion marker; the next launch verifies the image again.
 */
internal object FirstRunBootstrap {
    private const val TAG = "RustTermBootstrap"
    private val lock = Any()
    private var started = false
    private var downloading = false
    private var watcherAttached = false

    /** A PTY watcher may be recreated without launching a second download. */
    fun consoleOpened() = synchronized(lock) { watcherAttached = true }

    /** Called when the setup PTY exits, including after the guest installer. */
    fun consoleExited() = synchronized(lock) {
        watcherAttached = false
        if (!downloading) started = false
    }

    fun hasFailed(ctx: Context): Boolean = failureFile(ctx).isFile

    /** A manual reinstall must never race an active first-run installer. */
    fun isActive(): Boolean = synchronized(lock) { started }

    private fun dir(ctx: Context) = File(ctx.filesDir, "bootstrap")
    private fun logFile(ctx: Context) = File(dir(ctx), "progress.log")
    private fun launchFile(ctx: Context) = File(dir(ctx), "enter-ubuntu.sh")
    private fun claimedFile(ctx: Context) = File(dir(ctx), "enter-ubuntu.claimed.sh")
    private fun failureFile(ctx: Context) = File(dir(ctx), "bootstrap-failed")
    private fun intentFile(ctx: Context) = File(dir(ctx), "new-rootfs-install.intent")
    private const val INTENT_MAGIC = "RUSTTERM_NEW_ROOTFS_V1"

    /** Only our own previously started fresh Ubuntu install may resume global bootstrap. */
    fun isPendingFreshInstall(ctx: Context): Boolean =
        runCatching { intentFile(ctx).isFile && intentFile(ctx).readText() == INTENT_MAGIC + "\n" }
            .getOrDefault(false)
    private fun quote(text: String): String = "'" + text.replace("'", "'\"'\"'") + "'"

    fun consoleSpec(ctx: Context): LaunchSpec {
        val folder = dir(ctx).apply { mkdirs() }
        // A previous failed watcher has become an Android diagnostic shell.
        // Clear its failure marker BEFORE starting a replacement watcher.
        failureFile(ctx).delete()
        val watcher = File(folder, "watch.sh")
        // Never execute text from logs; only the application-created launch script.
        watcher.writeText("""#!/system/bin/sh
LOG=${quote(logFile(ctx).absolutePath)}
READY=${quote(launchFile(ctx).absolutePath)}
CLAIM=${quote(claimedFile(ctx).absolutePath)}
FAILED=${quote(failureFile(ctx).absolutePath)}
offset=0
printf '\033[1;35m◆ RUSTTERM\033[0m  \033[36m${Distro.selected(ctx).title} ${Distro.selected(ctx).release} • setup\033[0m\n'
while :; do
  if [ -f "${'$'}LOG" ]; then
    size=${'$'}(wc -c < "${'$'}LOG")
    if [ "${'$'}size" -lt "${'$'}offset" ]; then offset=0; fi
    if [ "${'$'}size" -gt "${'$'}offset" ]; then
      tail -c +${'$'}((offset + 1)) "${'$'}LOG"
      offset=${'$'}size
    fi
  fi
  if [ -f "${'$'}READY" ]; then
    # Only one terminal can consume the installer handoff. A crashed PTY
    # leaves a stale claim that the next verified bootstrap clears.
    if mv "${'$'}READY" "${'$'}CLAIM" 2>/dev/null; then
      printf '\n%s\n' '[RustTerm] ${Distro.selected(ctx).title} ready; installing global tools...'
      exec /system/bin/sh "${'$'}CLAIM"
    fi
  fi
  if [ -f "${'$'}FAILED" ]; then
    printf '\n%s\n' '[RustTerm] Installation paused. Restart RustTerm to retry.'
    printf '%s\n' '[RustTerm] Android shell is available for diagnostics.'
    exec /system/bin/sh
  fi
  sleep 1
done
""".trimIndent() + "\n")
        val host = Distro.androidSpec(ctx)
        return LaunchSpec(host.command, listOf("sh", watcher.absolutePath), host.env, host.cwd, "Setup")
    }

    fun start(ctx: Context) {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val app = ctx.applicationContext
        try {
            dir(app).apply { require(mkdirs() || isDirectory) { "Cannot create bootstrap directory" } }
            launchFile(app).delete()
            claimedFile(app).delete()
            failureFile(app).delete()
            val def = Distro.selected(app)
            logFile(app).writeText("[RustTerm] Checking ${def.title} installation state...\n")
            if (Distro.isInstalled(app, def)) {
                if (isPendingFreshInstall(app)) {
                    completeGuest(app, def)
                } else {
                    append(app, "[RustTerm] Existing ${def.title} preserved. Explicit migration is required.\n")
                    failureFile(app).writeText("failed\n")
                    synchronized(lock) { started = false }
                }
                return
            }
            // A broken or incomplete pre-existing rootfs may hold user files.
            // Never overwrite it because .installed or the shell is missing.
            if (Distro.rootfs(app, def).exists()) {
                markFailure(app, IllegalStateException(
                    "Existing ${def.title} files were found but could not be verified. " +
                        "They were preserved. Repair or migrate the environment explicitly."
                ))
                return
            }
            // A provenance marker belongs only to a genuinely new rootfs.
            intentFile(app).writeText(INTENT_MAGIC + "\n")
            synchronized(lock) { downloading = true }
            Distro.install(app, def, { progress -> append(app, describe(def, progress)) }, { error ->
                if (error == null) {
                    completeGuest(app, def)
                } else {
                    markFailure(app, error)
                }
                synchronized(lock) {
                    downloading = false
                    if (!watcherAttached) started = false
                }
            })
        } catch (error: Exception) {
            // This includes setup I/O failures before the download thread starts.
            // The viewer must not spin forever after an exception on the UI thread.
            markFailure(app, error)
        }
    }

    private fun markFailure(ctx: Context, error: Throwable) {
        Log.e(TAG, "First-run installation failed", error)
        runCatching {
            append(ctx, "\n[ERROR] ${error.message ?: error.javaClass.simpleName}\n" +
                "[RustTerm] Setup will resume on the next application start.\n")
        }.onFailure { Log.e(TAG, "Cannot append installation failure log", it) }
        runCatching { failureFile(ctx).writeText("failed\n") }
            .onFailure { Log.e(TAG, "Cannot publish bootstrap failure marker", it) }
        synchronized(lock) {
            downloading = false
            started = false
        }
    }

    /** One terminal status line per phase. Percentages appear only for measured downloads. */
    private fun describe(def: DistroDef, progress: Progress): String = when (progress.stage) {
        Stage.INDEX -> "\r\u001B[2K[${def.title}] Checking download mirrors..."
        Stage.DOWNLOAD -> if (progress.total > 0) {
            // Avoid overflow for an incorrectly reported archive length.
            val percent = (progress.done.toDouble() / progress.total * 100).toInt().coerceIn(0, 100)
            val filled = percent / 5
            "\r\u001B[2K\u001B[36m[" + "#".repeat(filled) + "-".repeat(20 - filled) +
                "] $percent%\u001B[0m ${def.title} ${progress.done / 1024} / ${progress.total / 1024} KiB"
        } else "\r\u001B[2K[${def.title}] ${if (def.id == Ubuntu.def.id && BuildConfig.RUSTTERM_FULL_BUNDLE) "Copied from APK" else "Downloaded"} ${progress.done / 1024} KiB"
        Stage.VERIFY -> "\r\u001B[2K[${def.title}] Verifying image checksum..."
        Stage.EXTRACT -> "\r\u001B[2K[${def.title}] Extracting files: ${progress.done} (total unknown)"
        Stage.CONFIGURE -> "\r\u001B[2K[${def.title}] Configuring verified rootfs..."
        Stage.DONE -> "\r\u001B[2K[${def.title}] Rootfs ready.\n"
    }

    private fun append(ctx: Context, message: String) = synchronized(lock) {
        logFile(ctx).appendText(message)
    }

    private fun completeGuest(ctx: Context, def: DistroDef) {
        try {
            require(isPendingFreshInstall(ctx)) { "Existing ${def.title} is not managed by first-run installation" }
            val root = Distro.rootfs(ctx, def)
            ReToolsGuest.ensure(ctx, root)
            // This marker identifies *new managed installs*; existing guests
            // are deliberately not migrated just because an APK changed.
            val managed = File(root, "var/lib/rustterm/rustterm-first-run")
            managed.parentFile?.mkdirs()
            if (!managed.exists()) managed.writeText("RUSTTERM_MANAGED_2026\n")
            val spec = Distro.linuxSpec(ctx, def)
            val shell = def.shell
            require(spec.args.takeLast(shell.size) == shell)
            val report = "/var/log/rustterm-first-run.log"
            // The Full APK bundles only the Ubuntu image; other guests run a
            // plain APT setup in the terminal instead.
            val bundled = BuildConfig.RUSTTERM_FULL_BUNDLE && def.id == Ubuntu.def.id
            val prebuilt = bundled && File(root, "var/lib/rustterm/prebuilt-full-ready").isFile
            if (bundled && !prebuilt) {
                throw IllegalStateException("Full APK image is missing its verified-ready marker; no fallback APT installation")
            }
            // The RE toolchain is managed for Ubuntu only; the base environment
            // (packages + Node.js) is installed for every distribution.
            val toolchain = if (def.id == Ubuntu.def.id) {
                "printf '%s\\n' '=== RustTerm initial global tool installation / safe resume ==='; " +
                    "if rustterm dpkg doctor; then RUSTTERM_COMPACT=1 rustterm install all; " +
                    "else printf '%s\\n' '[PAUSED] dpkg check failed. No automatic APT retry.' " +
                    "'Run rustterm dpkg doctor; inspect the result before rustterm dpkg repair.'; false; fi"
            } else {
                "printf '%s\\n' '=== ${def.title}: base environment ready. RE tooling is Ubuntu-only. ==='"
            }
            val initialAction = if (prebuilt) {
                "printf '%s\\n' '=== Checking bundled RustTerm Full ==='; RUSTTERM_OFFLINE_BOOT=1 rustterm doctor"
            } else {
                "printf '%s\\n' '=== RustTerm base packages and Node.js 24 ==='; " +
                    "/usr/local/bin/rustterm-base-provision; provision=${'$'}?; " +
                    "if [ \"${'$'}provision\" -ne 0 ]; then " +
                    "printf '%s\\n' '[PAUSED] Base package installation failed; it resumes on the next start.' " +
                    "'Log: /var/log/rustterm-base-provision.log'; false; else $toolchain; fi"
            }
            val followUpDoctor = when {
                prebuilt -> "RUSTTERM_OFFLINE_BOOT=1 rustterm doctor"
                def.id == Ubuntu.def.id -> "rustterm doctor"
                else -> "true"
            }
            val guest = """
                mkdir -p /var/log
                { $initialAction; } 2>&1 | tee -a $report
                code=${'$'}{PIPESTATUS[0]}
                printf '\n=== Installation result: %s ===\n' "${'$'}code" | tee -a $report
                mkdir -p /var/lib/rustterm
                if [ "${'$'}code" -eq 0 ]; then
                    rm -f /var/lib/rustterm/first-run-pending-retry
                else
                    printf 'pending\n' > /var/lib/rustterm/first-run-pending-retry
                    printf '%s\n' 'Installation incomplete; use rustterm dpkg doctor before retry. No user files were removed.' | tee -a $report
                fi
                $followUpDoctor 2>&1 | tee -a $report
                mkdir -p /var/lib/rustterm
                printf 'report ready\n' > /var/lib/rustterm/first-run-report-ready
                printf '\nReport: $report\n'
                printf 'Press Enter to open the ${def.title} shell...'
                read -r _
                exec /bin/bash -l
            """.trimIndent()
            val args = spec.args.dropLast(shell.size) + listOf("/bin/bash", "-lc", guest)
            val assignments = spec.env.joinToString("\n") { item ->
                val key = item.substringBefore('=')
                require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")))
                "export $key=${quote(item.substringAfter('='))}"
            }
            // LaunchSpec.args[0] is argv[0], not an extra argument to PRoot.
            // The shell supplies its own argv[0] when executing an absolute binary.
            val script = "#!/system/bin/sh\n" + assignments +
                "\ncd ${quote(spec.cwd)} || exit 1\nexec " +
                (listOf(spec.command) + args.drop(1)).joinToString(" ") { quote(it) } + "\n"
            val ready = launchFile(ctx)
            val staging = File(ready.parentFile, "enter-ubuntu.tmp")
            staging.writeText(script)
            require(staging.renameTo(ready)) { "Cannot publish ${def.title} launch script" }
            append(ctx, if (prebuilt) "\n[${def.title}] Verified bundled rootfs; checking preinstalled tools.\n"
                else "\n[${def.title}] Verified rootfs; installing base packages and Node.js 24.\n")
            synchronized(lock) { if (!watcherAttached && !downloading) started = false }
        } catch (error: Exception) {
            Log.e(TAG, "Cannot complete ${def.title} bootstrap", error)
            append(ctx, "\n[ERROR] ${error.message ?: error.javaClass.simpleName}\n")
            failureFile(ctx).writeText("failed\n")
            synchronized(lock) { started = false }
        }
    }
}
