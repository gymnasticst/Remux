package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Resolves a guest executable without following guest absolute symlinks on the Android host.
 * Alpine's /bin/sh often points to /bin/busybox; File.exists() follows that link into
 * Android's own /bin and incorrectly reports that Alpine has no shell.
 *
 * This is only an installation/readiness check. PRoot performs guest path translation
 * when the executable is actually launched.
 */
object GuestShellPath {
    fun isUsable(rootfs: File, absoluteGuestPath: String): Boolean {
        if (!absoluteGuestPath.startsWith('/')) return false
        val root = rootfs.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return false
        val remaining = java.util.ArrayDeque<String>()
        absoluteGuestPath.split('/').forEach { remaining.addLast(it) }
        var current: Path = root
        var links = 0
        while (remaining.isNotEmpty()) {
            val piece = remaining.removeFirst()
            when (piece) {
                "", "." -> continue
                ".." -> {
                    if (current != root) current = current.parent
                    continue
                }
            }
            val next = current.resolve(piece)
            if (!next.startsWith(root)) return false
            if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) return false
            if (Files.isSymbolicLink(next)) {
                if (++links > 40) return false
                val linkTarget = Files.readSymbolicLink(next).toString()
                if (linkTarget.startsWith('/')) current = root
                val suffix = remaining.toList()
                remaining.clear()
                linkTarget.split('/').forEach { remaining.addLast(it) }
                suffix.forEach { remaining.addLast(it) }
            } else if (remaining.isEmpty()) {
                return Files.isRegularFile(next, LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(next)
            } else {
                if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) return false
                current = next
            }
        }
        return false
    }
}
