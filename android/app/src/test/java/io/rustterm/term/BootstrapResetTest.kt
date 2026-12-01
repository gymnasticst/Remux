package io.rustterm.term

import io.rustterm.terminal.FirstRunBootstrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BootstrapResetTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun resetDropsEveryStaleSetupArtifact() {
        val folder = tmp.newFolder("bootstrap")
        listOf(
            "new-rootfs-install.intent",
            "bootstrap-failed",
            "progress.log",
            "enter-ubuntu.sh",
            "enter-ubuntu.claimed.sh",
            "watch.sh",
        ).forEach { File(folder, it).writeText("stale") }
        File(folder, "logs").mkdirs()
        File(File(folder, "logs"), "watcher.log").writeText("stale")

        FirstRunBootstrap.resetDir(folder)

        assertEquals(emptyList<String>(), folder.list()!!.toList())
        assertFalse(File(folder, "new-rootfs-install.intent").exists())
    }

    @Test
    fun resetOnAMissingFolderDoesNotFail() {
        FirstRunBootstrap.resetDir(File(tmp.root, "absent"))
    }
}
