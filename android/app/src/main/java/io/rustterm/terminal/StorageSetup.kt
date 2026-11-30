package io.rustterm.terminal

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import io.rustterm.config.StoragePaths

/**
 * Access to shared storage, modelled on termux-setup-storage: a `setup-storage` command (also named
 * `termux-setup-storage`) asks the app for the permission and creates `~/storage` with links to
 * shared, downloads, dcim, pictures, music, movies, documents and external-N.
 */
object StorageSetup {
    /** The command a helper script sends through OSC 7701. */
    const val COMMAND = "setup-storage"

    private const val SCRIPT = """#!/bin/sh
# Ask RustTerm to set up access to shared storage (same idea as termux-setup-storage).
# Creates ~/storage with shared, downloads, dcim, pictures, music, movies, documents and external-N links.
if [ ! -t 1 ]; then
  echo "setup-storage must be run in a terminal" >&2
  exit 1
fi
mkdir -p "${'$'}HOME/storage" 2>/dev/null
rm -f "${'$'}HOME/storage/.ready"
printf '\033]7701;setup-storage\007'
echo "RustTerm: confirm the dialog, then allow access to all files for RustTerm."
i=0
while [ ${'$'}i -lt 120 ]; do
  if [ -e "${'$'}HOME/storage/.ready" ]; then
    echo "Done. Shared storage is in ~/storage (shared, downloads, dcim, pictures, music, movies, documents)."
    exit 0
  fi
  sleep 1
  i=${'$'}((i + 1))
done
echo "Timed out: storage access was not granted. Run setup-storage again." >&2
exit 1
"""

    fun primary(): String = Environment.getExternalStorageDirectory().absolutePath

    fun hasAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    /** Opens the system screen (or dialog) where the user grants access. */
    fun request(activity: Activity, requestCode: Int) {
        if (Build.VERSION.SDK_INT >= 30) {
            val uri = Uri.parse("package:${activity.packageName}")
            try {
                activity.startActivityForResult(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri), requestCode)
            } catch (e: Exception) {
                activity.startActivityForResult(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), requestCode)
            }
        } else {
            activity.requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), requestCode,
            )
        }
    }

    private fun externalAppDirs(ctx: Context): List<String> =
        ctx.getExternalFilesDirs(null).drop(1).filterNotNull().map { it.absolutePath }

    /** Home directories that exist: plain Android shell, and the Ubuntu guest's /root when installed. */
    fun homes(ctx: Context): List<File> {
        val list = ArrayList<File>()
        list += ctx.filesDir
        // Granting access before installing Linux only creates the Android home links.
        // Later, install the same links into every already-installed guest without altering rootfs data.
        for (def in Distro.installed(ctx)) list += File(Distro.rootfs(ctx, def), "root")
        return list
    }

    /** Creates the `<home>/storage` links and the `.ready` marker the helper script waits for. */
    fun createLinks(home: File) {
        val dir = File(home, "storage")
        dir.mkdirs()
        val ctxDirs = externalDirs
        for ((name, target) in StoragePaths.links(primary(), ctxDirs)) {
            val link = File(dir, name)
            val p = link.toPath()
            if (Files.isSymbolicLink(p)) {
                if (Files.readSymbolicLink(p).toString() == target) continue
                Files.delete(p)
            } else if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                // Never replace a real file/directory belonging to the Linux user.
                throw java.io.IOException("Cannot create storage link: ${link.absolutePath} exists and is not a symbolic link")
            }
            Os.symlink(target, link.absolutePath)
        }
        File(dir, ".ready").writeText("1\n")
    }

    private var externalDirs: List<String> = emptyList()

    /** Links in every existing home; returns true on success. */
    fun finish(ctx: Context): Boolean {
        if (!hasAccess(ctx)) return false
        externalDirs = externalAppDirs(ctx)
        for (h in homes(ctx)) {
            try {
                createLinks(h)
            } catch (e: Exception) {
                return false
            }
        }
        return true
    }

    /** Writes the helper commands into the Android shell's bin directory and into Ubuntu (when installed). */
    fun installHelpers(ctx: Context) {
        val targets = ArrayList<File>()
        targets += File(ctx.filesDir, "bin")
        if (Distro.isInstalled(ctx)) targets += File(Distro.rootfs(ctx), "usr/local/bin")
        for (dir in targets) {
            dir.mkdirs()
            for (name in listOf("setup-storage", "termux-setup-storage")) {
                val f = File(dir, name)
                if (!f.isFile || f.readText() != SCRIPT) {
                    val p = f.toPath()
                    if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) Files.delete(p)
                    f.writeText(SCRIPT)
                }
                Os.chmod(f.absolutePath, 0x1ED) // 0755
            }
        }
    }

    /** Whether `~/storage` was already created for the Android shell. */
    fun isSetUp(ctx: Context): Boolean = File(ctx.filesDir, "storage/shared").let { Files.isSymbolicLink(it.toPath()) }
}
