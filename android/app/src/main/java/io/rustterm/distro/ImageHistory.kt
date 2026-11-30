package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant

/** Only runs on a new staging rootfs, never on a user's already installed Linux system. */
object ImageHistory {
    private val logs = listOf("var/log/apt/term.log", "var/log/apt/history.log", "var/log/dpkg.log")

    fun prepareNewInstall(root: File, fs: FsOps, clock: () -> Instant = { Instant.now() }) {
        val rootPath = root.canonicalFile.toPath()
        if (Files.isSymbolicLink(root.toPath())) return
        for (name in logs) {
            var file = root
            var safe = true
            for (part in name.split('/')) {
                file = File(file, part)
                if (Files.isSymbolicLink(file.toPath())) { safe = false; break }
            }
            if (!safe || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            if (!file.canonicalFile.toPath().startsWith(rootPath)) continue
            val imageCopy = File(file.parentFile, "${file.name}.image-history")
            if (Files.exists(imageCopy.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            // Keep the source image history separately for debugging, but start guest logs clean.
            if (!file.renameTo(imageCopy)) continue
            file.writeText("")
            fs.chmod(file, 0x1A4) // 0644
        }
        RootWriter(root, fs).write("etc/termai-installed-at", "${clock()}\n")
    }
}
