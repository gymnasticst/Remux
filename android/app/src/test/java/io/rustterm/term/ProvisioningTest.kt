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
    fun nodeComesFromTheOfficialCheckedArchiveForEachArch() {
        val script = Provisioning.script(ubuntu)
        assertTrue(script.contains("https://nodejs.org/dist/latest-v24.x"))
        assertTrue(script.contains("sha256sum -c"))
        assertTrue(script.contains("linux-\${arch}"))
        assertTrue(script.contains("-ge 24"))
        assertEquals("node-v24.11.0-linux-arm64.tar.xz", selectedNodeArchive(script, "aarch64"))
        assertEquals("node-v24.11.0-linux-x64.tar.xz", selectedNodeArchive(script, "x86_64"))
    }

    /** Runs the arch mapping and the SHASUMS lookup from the generated script against a fixture list. */
    private fun selectedNodeArchive(script: String, machine: String): String {
        val archLine = script.lines().firstOrNull { it.trimStart().startsWith("arch=") }
            ?: throw AssertionError("arch lookup missing from the generated script")
        val nameLine = script.lines().firstOrNull { it.trimStart().startsWith("name=") }
            ?: throw AssertionError("SHASUMS lookup missing from the generated script")
        val dir = File.createTempFile("remux-shasums", "").apply { delete(); mkdirs() }
        try {
            File(dir, "SHASUMS256.txt").writeText(
                """
                aaaa  node-v24.11.0-linux-armv7l.tar.xz
                bbbb  node-v24.11.0-linux-arm64.tar.xz
                cccc  node-v24.11.0-linux-x64.tar.xz
                dddd  node-v24.11.0-linux-x64.msi
                """.trimIndent() + "\n"
            )
            val harness = File(dir, "pick.sh")
            harness.writeText(
                """
                set -eu
                MACHINE=${'$'}1
                uname() { printf '%s\n' "${'$'}MACHINE"; }
                tmp=${dir.absolutePath}
                ${archLine.trim()}
                ${nameLine.trim()}
                printf '%s\n' "${'$'}name"
                """.trimIndent() + "\n"
            )
            val process = ProcessBuilder("bash", harness.absolutePath, machine)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
            return output.trim()
        } finally {
            dir.deleteRecursively()
        }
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
        val file = File.createTempFile("remux-provision", ".sh")
        try {
            file.writeText(Provisioning.script(DistroCatalog.byId("kali")))
            val process = ProcessBuilder("bash", "-n", file.absolutePath).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
        } finally {
            file.delete()
        }
    }

    /** A transient apt failure must be retried: the loop runs under `set -e`, so the call is guarded. */
    @Test
    fun aptStageRetriesOnceAfterATransientFailure() {
        val script = Provisioning.script(ubuntu)
        val loop = Regex("attempts=0\\nwhile :; do\\n(?:.*\\n)*?done\\n").find(script)?.value
            ?: throw AssertionError("retry loop missing from the generated script")
        val harness = """
            set -eu
            LOG=/dev/null
            log() { printf '%s\n' "${'$'}*"; }
            install_calls=0
            install_packages() {
              install_calls=${'$'}((install_calls + 1))
              [ "${'$'}install_calls" -ge 2 ]
            }
            updates=0
            update_lists() { updates=${'$'}((updates + 1)); }
            LOOP_BODY
            printf 'calls=%s updates=%s attempts=%s\n' "${'$'}install_calls" "${'$'}updates" "${'$'}attempts"
        """.trimIndent().replace("LOOP_BODY", loop.trimEnd())
        val file = File.createTempFile("remux-retry", ".sh")
        try {
            file.writeText(harness)
            val process = ProcessBuilder("bash", file.absolutePath).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            assertEquals(output, 0, code)
            assertTrue(output, output.contains("calls=2 updates=1 attempts=2"))
        } finally {
            file.delete()
        }
    }

    /** apt writes to the log, so a failed update must print the log tail in the terminal. */
    @Test
    fun aptUpdateFailurePrintsTheLogTail() {
        val script = Provisioning.script(ubuntu)
        val function = Regex("(?s)update_lists\\(\\) \\{\\n.*?\\n\\}\\n").find(script)?.value
            ?: throw AssertionError("update_lists missing from the generated script")
        val dir = File.createTempFile("remux-tail", ".d").apply { delete(); mkdirs() }
        val logFile = File(dir, "provision.log")
        val harness = dir.resolve("harness.sh")
        try {
            harness.writeText(
                """
                set -eu
                LOG=${'$'}1
                APT_FLAGS=""
                log() { printf '[Remux] %s\n' "${'$'}*"; }
                apt-get() {
                  printf 'E: Failed to fetch http://archive.ubuntu.com/ubuntu/dists/noble/InRelease: Could not resolve host\n' >> "${'$'}LOG"
                  return 100
                }
                FUNCTION_BODY
                update_lists
                """.trimIndent().replace("FUNCTION_BODY", function.trimEnd())
            )
            val process = ProcessBuilder("bash", harness.absolutePath, logFile.absolutePath)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            assertTrue(output, code != 0)
            assertTrue(output, output.contains("Could not resolve host"))
            assertTrue(output, output.contains("apt-get update failed"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Two failed installs must stop the script and show the apt log tail, not just name the log file. */
    @Test
    fun aptInstallFailureAfterRetryPrintsTheLogTail() {
        val script = Provisioning.script(ubuntu)
        val loop = Regex("attempts=0\\nwhile :; do\\n(?:.*\\n)*?done\\n").find(script)?.value
            ?: throw AssertionError("retry loop missing from the generated script")
        val dir = File.createTempFile("remux-install-tail", ".d").apply { delete(); mkdirs() }
        val logFile = File(dir, "provision.log")
        val harness = dir.resolve("harness.sh")
        try {
            harness.writeText(
                """
                set -eu
                LOG=${'$'}1
                log() { printf '[Remux] %s\n' "${'$'}*"; }
                install_calls=0
                install_packages() {
                  install_calls=${'$'}((install_calls + 1))
                  printf 'E: Unable to fetch some archives, maybe run apt-get update\n' >> "${'$'}LOG"
                  return 100
                }
                updates=0
                update_lists() { updates=${'$'}((updates + 1)); }
                LOOP_BODY
                printf 'unreachable calls=%s updates=%s\n' "${'$'}install_calls" "${'$'}updates"
                """.trimIndent().replace("LOOP_BODY", loop.trimEnd())
            )
            val process = ProcessBuilder("bash", harness.absolutePath, logFile.absolutePath)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            assertTrue(output, code != 0)
            assertTrue(output, output.contains("package installation failed"))
            assertTrue(output, output.contains("Unable to fetch some archives"))
            assertTrue(output, !output.contains("unreachable"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A guest provisioned before the rename keeps its marker, so the installer must not run again. */
    @Test
    fun legacyMarkerFromTheOldAppNameIsNotReprovisioned() {
        val dir = File.createTempFile("remux-profile", ".d").apply { delete(); mkdirs() }
        try {
            val legacy = File(dir, Provisioning.LEGACY_MARKER.removePrefix("/"))
            legacy.parentFile.mkdirs()
            legacy.writeText("2026-01-01T00:00:00Z\n")
            val installer = File(dir, "usr/local/bin/remux-base-provision")
            installer.parentFile.mkdirs()
            installer.writeText("#!/bin/sh\nprintf 'RAN\\n'\n")
            installer.setExecutable(true)
            val profile = File(dir, "profile.sh")
            profile.writeText(
                Provisioning.PROFILE_TEXT
                    .replace("/var/", "${dir.absolutePath}/var/")
                    .replace("/usr/", "${dir.absolutePath}/usr/")
            )
            val process = ProcessBuilder("bash", "-c", "source ${profile.absolutePath}")
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
            assertTrue(output, !output.contains("RAN"))
            assertTrue(File(dir, "var/lib/remux/base-provisioned").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
