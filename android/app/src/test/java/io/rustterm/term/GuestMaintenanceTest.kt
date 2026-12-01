package io.rustterm.term

import io.rustterm.distro.FsOps
import io.rustterm.distro.GuestMaintenance
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** dpkg execs its maintainer helpers directly; a lost owner execute bit aborts every apt run with exit 126. */
class GuestMaintenanceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fs = object : FsOps {
        override fun symlink(target: String, link: File) = Unit
        override fun hardlink(existing: File, link: File) = Unit
        override fun chmod(file: File, mode: Int) {
            Files.setAttribute(file.toPath(), "unix:mode", mode)
        }
    }

    private fun unixMode(file: File): Int = (Files.getAttribute(file.toPath(), "unix:mode") as Int) and 0xFFF

    private fun helper(root: File, path: String): File =
        File(root, path).apply {
            parentFile?.mkdirs()
            writeText("#!/bin/sh\n")
        }

    @Test
    fun prepareRestoresTheExecuteBitOnHelpersThatLostIt() {
        val rootfs = tmp.newFolder("rootfs")
        val frontend = helper(rootfs, "usr/share/debconf/frontend")
        val preconfigure = helper(rootfs, "usr/sbin/dpkg-preconfigure")
        Files.setAttribute(frontend.toPath(), "unix:mode", 0x1A4) // 0644
        Files.setAttribute(preconfigure.toPath(), "unix:mode", 0x1A4)

        GuestMaintenance.prepare(rootfs, fs)

        assertEquals(0x1ED, unixMode(frontend)) // 0755
        assertEquals(0x1ED, unixMode(preconfigure))
    }

    @Test
    fun prepareLeavesExecutableHelpersAndSymlinkedHelpersAlone() {
        val rootfs = tmp.newFolder("rootfs")
        val reconfigure = helper(rootfs, "usr/sbin/dpkg-reconfigure")
        Files.setAttribute(reconfigure.toPath(), "unix:mode", 0x1E9) // 0751, already executable
        val real = helper(rootfs, "opt/frontend-real")
        Files.setAttribute(real.toPath(), "unix:mode", 0x1A4) // 0644
        val link = File(rootfs, "usr/share/debconf/frontend")
        link.parentFile?.mkdirs()
        Files.createSymbolicLink(link.toPath(), File("../../../opt/frontend-real").toPath())

        GuestMaintenance.prepare(rootfs, fs)

        assertEquals(0x1E9, unixMode(reconfigure))
        assertEquals("the symlink target must not be chmodded", 0x1A4, unixMode(real))
        assertEquals("the symlink must stay a symlink", true, Files.isSymbolicLink(link.toPath()))
    }
}
