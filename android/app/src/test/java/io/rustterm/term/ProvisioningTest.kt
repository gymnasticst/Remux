package io.rustterm.term

import io.rustterm.distro.DistroCatalog
import io.rustterm.distro.Provisioning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProvisioningTest {
    private val ubuntu = DistroCatalog.byId("ubuntu")

    @Test
    fun basePackagesCoverTheDevelopmentSet() {
        val packages = Provisioning.packages(ubuntu)
        for (name in listOf("git", "curl", "wget", "ca-certificates", "python3", "python3-venv", "build-essential", "jq", "ripgrep")) {
            assertTrue("missing $name", packages.contains(name))
        }
        assertEquals(packages.size, packages.distinct().size)
    }

    @Test
    fun nodeComesFromTheOfficialCheckedArm64Archive() {
        val script = Provisioning.script(ubuntu)
        assertTrue(script.contains("https://nodejs.org/dist/latest-v24.x"))
        assertTrue(script.contains("sha256sum -c"))
        assertTrue(script.contains("linux-arm64"))
        assertTrue(script.contains("-ge 24"))
    }

    @Test
    fun everyDistributionGetsTheSameProvisioningFlow() {
        for (def in DistroCatalog.all) {
            val script = Provisioning.script(def)
            assertTrue("${def.id}: apt update", script.contains("apt-get update -y"))
            assertTrue("${def.id}: apt install", script.contains("apt-get install -y --no-install-recommends"))
            assertTrue("${def.id}: marker", script.contains(Provisioning.MARKER))
            assertTrue("${def.id}: node", script.contains("latest-v24.x"))
        }
    }

    @Test
    fun kaliUsesRollingReleaseRules() {
        val script = Provisioning.script(DistroCatalog.byId("kali"))
        assertTrue(script.contains("--allow-releaseinfo-change"))
        assertTrue(script.contains("netcat-traditional"))
    }

    @Test
    fun aptStageStreamsOutputAndRetriesOnEmptyLists() {
        val script = Provisioning.script(ubuntu)
        assertTrue(script.contains("NEEDRESTART_MODE=a"))
        assertTrue(script.contains("--force-confdef"))
        assertTrue(script.contains("| tee -a"))
        assertTrue(script.contains("retrying once"))
        assertTrue(script.contains("free space"))
    }

    @Test
    fun generatedScriptParsesAsBash() {
        val file = File.createTempFile("rustterm-provision", ".sh")
        try {
            file.writeText(Provisioning.script(DistroCatalog.byId("kali")))
            val process = ProcessBuilder("bash", "-n", file.absolutePath).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
        } finally {
            file.delete()
        }
    }
}
