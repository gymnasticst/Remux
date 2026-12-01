package io.rustterm.terminal

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.rustterm.distro.DistroCatalog
import io.rustterm.distro.Provisioning
import io.rustterm.distro.DistroDef
import io.rustterm.distro.Ubuntu
import java.io.File
import io.rustterm.distro.DistroInstaller
import io.rustterm.distro.Launch
import io.rustterm.distro.LaunchSpec
import io.rustterm.distro.Progress
import io.rustterm.distro.GuestGroups
import io.rustterm.distro.LegacyGuestHooks
import io.rustterm.distro.GuestMaintenance
import io.rustterm.distro.Link2SymlinkStore
import io.rustterm.distro.AptDiagnostics
import io.rustterm.distro.GuestShellPath
import android.system.Os

/** Where the Linux root file system lives and how shells are launched in it (or in plain Android). */
object Distro {
    /** Copied once from the pre-rename store, so an existing install keeps its guest and settings. */
    internal fun prefs(ctx: Context): android.content.SharedPreferences {
        val current = ctx.getSharedPreferences("rustterm-distros", Context.MODE_PRIVATE)
        if (current.all.isEmpty()) {
            val legacy = ctx.getSharedPreferences("kaldex-distros", Context.MODE_PRIVATE)
            if (legacy.all.isNotEmpty()) {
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
            }
        }
        return current
    }

    fun selected(ctx: Context): DistroDef = DistroCatalog.byId(prefs(ctx).getString("selected", null))

    fun select(ctx: Context, id: String) {
        // Ignore stale result IDs from an Activity created by an older build.
        // Never switch to a removed guest or crash while handling its callback.
        if (!DistroCatalog.has(id)) return
        prefs(ctx).edit().putString("selected", id).apply()
    }

    fun installed(ctx: Context): List<DistroDef> = DistroCatalog.all.filter { isInstalled(ctx, it) }

    private val main = Handler(Looper.getMainLooper())

    fun base(ctx: Context, def: DistroDef = selected(ctx)) = File(ctx.filesDir, def.id)
    fun rootfs(ctx: Context, def: DistroDef = selected(ctx)) = File(base(ctx, def), "rootfs")
    private fun prootTmp(ctx: Context, def: DistroDef) = File(base(ctx, def), "tmp")
    private fun nativeDir(ctx: Context) = ctx.applicationInfo.nativeLibraryDir

    fun prootAvailable(ctx: Context) = File(nativeDir(ctx), "libproot.so").exists()

    fun isInstalled(ctx: Context, def: DistroDef = selected(ctx)): Boolean = runCatching {
        val r = rootfs(ctx, def)
        val marker = File(r, ".installed")
        marker.isFile && marker.useLines { it.firstOrNull() == def.id } &&
            GuestShellPath.isUsable(r, def.shell.first())
    }.getOrDefault(false)

    fun sizeOnDisk(ctx: Context, def: DistroDef = selected(ctx)): Long =
        base(ctx, def).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun env(vararg names: String): List<String> =
        names.mapNotNull { n -> System.getenv(n)?.let { "$n=$it" } }

    fun linuxSpec(ctx: Context, def: DistroDef = selected(ctx)): LaunchSpec {
        require(DistroCatalog.has(def.id)) { "Unknown guest ${def.id}" }
        require(isInstalled(ctx, def)) { "${def.title} is not installed" }
        val tmp = prootTmp(ctx, def)
        tmp.mkdirs()
        runCatching { StorageSetup.installHelpers(ctx) }
        // First-run permission may be granted before the Linux rootfs exists.
        // Populate ~/storage when this guest is opened; never modify user files on failure.
        if (StorageSetup.hasAccess(ctx)) runCatching { StorageSetup.finish(ctx) }
        // Existing guests finish the first-run long before this feature existed, so the
        // base installer is dropped in here and started by the login shell hook.
        if (!File(rootfs(ctx, def), Provisioning.MARKER).isFile) {
            runCatching { Provisioning.ensure(def, rootfs(ctx, def), AndroidFs) }
        }
        // Apply safe filesystem compatibility fixes to previously installed guests as well.
        runCatching { Provisioning.ensureMarks(rootfs(ctx, def), AndroidFs) }
        runCatching { GuestMaintenance.prepare(rootfs(ctx, def), AndroidFs) { Os.stat(it.absolutePath).st_mode } }
        runCatching { AptDiagnostics.ensure(rootfs(ctx, def), AndroidFs) }
        // Reuse a stable PRoot hard-link backing store across tabs and package upgrades.
        // Never delete it: files in the guest may reference its content.
        val linkStore = runCatching { Link2SymlinkStore.prepare(rootfs(ctx, def), AndroidFs) }.getOrNull()
        // Android's public android.system.Os API does not expose getgroups().
        // The kernel reports the process's supplementary groups in /proc/self/status.
        // Keep the primary GID as a fallback when procfs cannot be read.
        runCatching {
            val gids = GuestGroups.currentGids(File("/proc/self/status"), Os.getgid())
            GuestGroups.ensure(rootfs(ctx, def), gids)
        }
        // Retire the auto-install hook shipped in older builds, preserving Linux and user data.
        runCatching { LegacyGuestHooks.retire(rootfs(ctx, def)) }
        val storage = StorageSetup.primary().takeIf { File("/storage").isDirectory && File(it).exists() }
        // Archive storage belongs to Android, not to the ${def.title} rootfs. It
        // survives explicit distro reinstall and is never deleted with the guest.
        val privateBackups = BackupSafExport.privateDirectory(ctx)
        require(!java.nio.file.Files.isSymbolicLink(File(rootfs(ctx, def), "mnt").toPath())) { "Unsafe ${def.title} mnt directory" }
        val guestBackupMount = File(rootfs(ctx, def), "mnt/rustterm-backups")
        require(!java.nio.file.Files.isSymbolicLink(guestBackupMount.toPath())) { "Unsafe ${def.title} backup mount" }
        require(guestBackupMount.isDirectory || guestBackupMount.mkdirs()) { "Cannot prepare ${def.title} backup mount" }
        val launch = Launch.guest(
            def, nativeDir(ctx), rootfs(ctx, def), tmp,
            env("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_ART_ROOT"),
            noSeccomp = Prefs.noSeccomp(ctx),
            link2symlinkStore = linkStore,
            sharedStorage = storage,
            privateBackups = privateBackups,
        )
        // Explicit per-session environment; no mutation of user shell dotfiles.
        val appearance = listOf(
            "RUSTTERM_COLOR=${if (Prefs.colorfulOutput(ctx)) 1 else 0}",
            "RUSTTERM_COMPACT=${if (Prefs.compactProgress(ctx)) 1 else 0}",
            "RUSTTERM_WELCOME=${if (Prefs.terminalGreeting(ctx)) 1 else 0}",
        )
        return LaunchSpec(launch.command, launch.args, launch.env + appearance, launch.cwd, launch.title)
    }

    fun androidSpec(ctx: Context): LaunchSpec {
        val home = ctx.filesDir.absolutePath
        runCatching { StorageSetup.installHelpers(ctx) }
        val e = ArrayList<String>()
        e += "TERM=xterm-256color"
        e += "COLORTERM=truecolor"
        e += "LANG=en_US.UTF-8"
        e += "HOME=$home"
        e += "TMPDIR=${ctx.cacheDir.absolutePath}"
        e += "SHELL=/system/bin/sh"
        e += "PATH=$home/bin:/system/bin:/system/xbin:/vendor/bin"
        e += env(
            "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ASSETS", "ANDROID_STORAGE", "ANDROID_I18N_ROOT",
            "ANDROID_TZDATA_ROOT", "ANDROID_ART_ROOT", "EXTERNAL_STORAGE", "BOOTCLASSPATH",
        )
        return LaunchSpec("/system/bin/sh", listOf("sh"), e, home, "shell")
    }

    class Task {
        @Volatile var cancelled = false
        fun cancel() {
            cancelled = true
        }
    }

    /** Downloads and unpacks the distribution on a worker thread. Callbacks run on the main thread. */
    fun install(ctx: Context, def: DistroDef, onProgress: (Progress) -> Unit, onDone: (Throwable?) -> Unit): Task {
        require(DistroCatalog.has(def.id)) { "Unknown guest ${def.id}" }
        val task = Task()
        val app = ctx.applicationContext
        Thread({
            var failure: Throwable? = null
            try {
                base(app, def).mkdirs()
                if (rootfs(app, def).exists()) {
                    throw io.rustterm.distro.InstallException(
                        "Existing ${def.title} files preserved. Export a backup and explicitly remove or migrate ${def.title} before reinstalling."
                    )
                }
                val installer = DistroInstaller(AndroidFs)
                val report: (Progress) -> Unit = { p -> main.post { onProgress(p) } }
                val cache = File(app.cacheDir, "rootfs-download")
                if (BuildConfig.RUSTTERM_FULL_BUNDLE && def.id == Ubuntu.def.id) {
                    val archive = "bootstrap/ubuntu-rustterm-full.tar.gz"
                    val digestFile = "bootstrap/ubuntu-rustterm-full.tar.gz.sha256"
                    val digest = app.assets.open(digestFile).bufferedReader().use { it.readText().trim() }
                    // A FULL APK must have its bundled image; never degrade
                    // silently to the lite network-first installer.
                    installer.installBundled(
                        def, rootfs(app, def), cache,
                        { app.assets.open(archive) }, digest, report, { task.cancelled },
                    )
                } else {
                    installer.install(def, rootfs(app, def), cache, report, { task.cancelled })
                }
                // Never report install success if a prepared guest cannot actually be selected.
                if (!isInstalled(app, def)) {
                    throw IllegalStateException("${def.title}: guest shell or installation marker is unavailable after extraction")
                }
            } catch (t: Throwable) {
                failure = t
            }
            main.post { onDone(failure) }
        }, "distro-install").start()
        return task
    }

    fun remove(ctx: Context, def: DistroDef, onDone: (Throwable?) -> Unit) {
        require(DistroCatalog.has(def.id)) { "Unknown guest ${def.id}" }
        val app = ctx.applicationContext
        Thread({
            var failure: Throwable? = null
            try {
                DistroInstaller.deleteTree(base(app, def))
            } catch (t: Throwable) {
                failure = t
            }
            main.post { onDone(failure) }
        }, "distro-remove").start()
    }
}
