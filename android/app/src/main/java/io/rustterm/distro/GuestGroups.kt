package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Resolve host Android supplementary group IDs inside a PRoot guest without changing Android credentials. */
object GuestGroups {
    /** Android exposes supplementary group IDs through procfs, not Os.getgroups(). */
    fun parseSupplementaryGids(procStatus: String): List<Int> {
        val groups = procStatus.lineSequence()
            .firstOrNull { it.startsWith("Groups:") }
            ?.substringAfter(':')
            ?: return emptyList()
        return groups.trim().split(Regex("\\s+"))
            .mapNotNull { it.toIntOrNull()?.takeIf { gid -> gid >= 0 } }
            .distinct()
    }

    /** Include primary GID even when procfs is unavailable or has no supplementary groups. */
    fun currentGids(procStatusFile: File, primaryGid: Int): List<Int> {
        val additional = runCatching { parseSupplementaryGids(procStatusFile.readText()) }
            .getOrDefault(emptyList())
        return (additional + primaryGid).filter { it >= 0 }.distinct()
    }

    /** Pure parser/generator so registration can be regression-tested off-device. */
    fun additionalEntries(existing: String, gids: List<Int>): String {
        val groups = existing.lineSequence().mapNotNull { line ->
            val parts = line.split(':')
            if (parts.size >= 3) parts[2].toIntOrNull()?.let { it to parts[0] } else null
        }.toMap()
        val names = existing.lineSequence().map { it.substringBefore(':') }.toMutableSet()
        val result = StringBuilder()
        for (gid in gids.distinct().sorted()) {
            if (gid < 0 || gid in groups) continue
            val base = when (gid) {
                3003 -> "android_inet"
                9997 -> "android_everybody"
                else -> "android_gid_$gid"
            }
            var name = base
            var suffix = 1
            while (!names.add(name)) name = "${base}_${suffix++}"
            result.append(name).append(":x:").append(gid).append(":\n")
        }
        return result.toString()
    }

    @Synchronized
    fun ensure(rootfs: File, gids: List<Int>) {
        val groupFile = File(rootfs, "etc/group")
        // Avoid following a guest-controlled symlink into files outside rootfs.
        if (!Files.isRegularFile(groupFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        if (!groupFile.canonicalFile.toPath().startsWith(rootfs.canonicalFile.toPath())) return
        val existing = groupFile.readText()
        val missing = additionalEntries(existing, gids)
        if (missing.isEmpty()) return
        groupFile.appendText((if (existing.isNotEmpty() && !existing.endsWith("\n")) "\n" else "") + missing)
    }
}
