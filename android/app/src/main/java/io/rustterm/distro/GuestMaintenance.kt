package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Small, non-destructive repairs for rootfs metadata inherited from distribution tarballs.
 * No package database files or user shell configuration are rewritten.
 */
object GuestMaintenance {
    /** Maintainer helpers dpkg executes directly; a lost owner execute bit makes every apt run fail with exit 126. */
    private val DPKG_HELPERS = listOf(
        "usr/share/debconf/frontend",
        "usr/sbin/dpkg-preconfigure",
        "usr/sbin/dpkg-reconfigure",
    )

    private fun directory(root: File, relative: String): File? {
        var current = root
        if (Files.isSymbolicLink(current.toPath())) return null
        for (segment in relative.split('/').filter { it.isNotEmpty() }) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) return null
            if (!current.exists() && !current.mkdir()) return null
            if (!current.isDirectory) return null
        }
        return current.takeIf { it.isDirectory }
    }

    /** Existing regular file under rootfs, without creating anything or following links. */
    private fun regularFile(root: File, relative: String): File? {
        var current = root
        for (segment in relative.split('/').filter { it.isNotEmpty() }) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) return null
        }
        return current.takeIf { it.isFile }
    }

    /** Restore executable traversal of / and POSIX sticky temporary directories.
     * Keep existing write/ownership bits on /; do not loosen /root or /var/lib/dpkg.
     * Also restore the packaged 0755 on maintainer helpers that lost the owner execute bit.
     */
    fun prepare(
        rootfs: File,
        fs: FsOps,
        modeOf: (File) -> Int = {
            Files.getAttribute(it.toPath(), "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
        },
    ) {
        if (!rootfs.isDirectory || Files.isSymbolicLink(rootfs.toPath())) return
        val rootMode = modeOf(rootfs)
        val rootPermissions = rootMode and 0xFFF
        val needed = rootPermissions or 0x6D // owner search + group/other r-x, as on a normal Linux /
        if (needed != rootPermissions) fs.chmod(rootfs, needed)

        for (path in listOf("tmp", "var/tmp")) {
            val dir = directory(rootfs, path) ?: continue
            val current = modeOf(dir) and 0xFFF
            if (current != 0x3FF) fs.chmod(dir, 0x3FF) // 01777
        }

        for (path in DPKG_HELPERS) {
            val helper = regularFile(rootfs, path) ?: continue
            val current = modeOf(helper) and 0xFFF
            if (current and 0x40 == 0) fs.chmod(helper, current or 0x1ED) // packaged 0755, other bits kept
        }
    }
}
