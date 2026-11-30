package io.rustterm.terminal

import android.system.Os
import io.rustterm.distro.FsOps
import java.io.File

/** Real symlinks, hard links and permission bits through android.system.Os. */
object AndroidFs : FsOps {
    override fun symlink(target: String, link: File) = Os.symlink(target, link.absolutePath)
    override fun hardlink(existing: File, link: File) = Os.link(existing.absolutePath, link.absolutePath)
    override fun chmod(file: File, mode: Int) = Os.chmod(file.absolutePath, mode)
}
