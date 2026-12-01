package io.rustterm.term

import io.rustterm.distro.GuestShellPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestShellPathTest {
    @Test
    fun resolvesAbsoluteSymlinksInsideTheGuest() {
        val root = Files.createTempDirectory("guest").toFile()
        File(root, "bin").mkdirs()
        Files.createSymbolicLink(File(root, "bin/sh").toPath(), File("/bin/busybox").toPath())
        val busybox = File(root, "bin/busybox")
        busybox.writeText("#!/bin/sh\n")
        busybox.setExecutable(true)

        assertTrue(GuestShellPath.isUsable(root, "/bin/sh"))
    }

    @Test
    fun rejectsPathsThatEscapeTheRootfs() {
        val root = Files.createTempDirectory("guest").toFile()
        File(root, "bin").mkdirs()
        assertFalse(GuestShellPath.isUsable(root, "/../../etc/passwd"))
        assertFalse(GuestShellPath.isUsable(root, "bin/sh"))
    }
}
