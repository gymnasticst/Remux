package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** One-time retirement of our old guest shell hooks, not a guest-package uninstaller.
 * Never remove a user-modified file or traverse symlinks from the guest rootfs.
 */
object LegacyGuestHooks {
    private val ownedFiles = mapOf(
        "etc/profile.d/80-termai.sh" to listOf("# Start TermAI installation after the first Linux login"),
        "usr/local/bin/termai" to listOf("# TermAI launcher: one command"),
        "usr/local/bin/kaldex-ai" to listOf(
            "# TermAI launcher: one command",
            "# Installed inside one PRoot guest by Kaldex",
        ),
    )

    fun retire(rootfs: File) {
        if (!rootfs.isDirectory || Files.isSymbolicLink(rootfs.toPath())) return
        val root = rootfs.canonicalFile.toPath()
        for ((relative, markers) in ownedFiles) {
            var file = rootfs
            var safe = true
            for (part in relative.split('/')) {
                file = File(file, part)
                if (Files.isSymbolicLink(file.toPath())) { safe = false; break }
            }
            if (!safe || !file.canonicalFile.toPath().startsWith(root)) continue
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            // These were tiny shell scripts; never read or delete an unexpected large file.
            if (file.length() > 8192L || file.length() < markers.minOf { it.length }) continue
            if (markers.any { it in file.readText() }) file.delete()
        }
    }
}
