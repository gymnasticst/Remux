package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A stable per-rootfs backing directory for PRoot's --link2symlink emulation.
 *
 * dpkg takes hard-link backups (including statoverride-old) before replacing its
 * databases.  The Android app cannot rely on the host filesystem allowing real
 * hardlinks, so PRoot emulates them with an on-disk link2symlink store.
 *
 * Keep the store *inside* the rootfs: it must travel with rootfs backups, or
 * the generated links can become dangling after a restore or app migration.
 * Existing stores are NEVER cleared, renamed or chmodded here.
 *
 * Only a real directory is accepted.  An attacker-controlled symlink must not
 * redirect PRoot's raw-host filesystem operations outside the container.
 */
object Link2SymlinkStore {
    private const val DIR = ".l2s"

    fun prepare(rootfs: File, fs: FsOps): File? {
        val rootPath = rootfs.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(rootPath)) return null

        val store = File(rootfs, DIR)
        val path = store.toPath()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) store else null
        }

        if (!store.mkdir()) return null
        // New stores are private to the app's UID; the PRoot process inherits it.
        try {
            fs.chmod(store, 0x1C0) // 0700
        } catch (failure: Exception) {
            // A failed setup must not turn into a guest launch crash.  Do not
            // use a partially configured store as the target of PRoot writes.
            runCatching { store.delete() } // only an empty directory we just made
            return null
        }
        return if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) store else null
    }
}
