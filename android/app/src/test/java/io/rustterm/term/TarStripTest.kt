package io.rustterm.term

import io.rustterm.distro.FsOps
import io.rustterm.distro.TarExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/** Kali's rootfs tarball wraps everything in one directory; stripping it must not touch link targets. */
class TarStripTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fs = object : FsOps {
        override fun symlink(target: String, link: File) {
            Files.createSymbolicLink(link.toPath(), File(target).toPath())
        }

        override fun hardlink(existing: File, link: File) {
            Files.createLink(link.toPath(), existing.toPath())
        }

        override fun chmod(file: File, mode: Int) = Unit
    }

    @Test
    fun stripTopDirKeepsRelativeAndAbsoluteLinkTargets() {
        val archive = tar(
            entry("kali-arm64/", type = '5'),
            entry("kali-arm64/usr/", type = '5'),
            entry("kali-arm64/etc/", type = '5'),
            entry("kali-arm64/bin", type = '2', link = "usr/bin"),
            entry("kali-arm64/etc/mtab", type = '2', link = "/proc/mounts"),
            entry("kali-arm64/lib", type = '2', link = "kali-arm64/usr/lib"),
        )
        val dest = tmp.newFolder("rootfs")

        TarExtractor.extract(ByteArrayInputStream(archive), dest, fs, stripTopDir = "kali-arm64")

        val bin = dest.toPath().resolve("bin")
        val mtab = dest.toPath().resolve("etc/mtab")
        val lib = dest.toPath().resolve("lib")
        assertTrue("bin must stay a symlink", Files.isSymbolicLink(bin))
        assertTrue("etc/mtab must stay a symlink", Files.isSymbolicLink(mtab))
        assertTrue("lib must stay a symlink", Files.isSymbolicLink(lib))
        assertEquals("usr/bin", Files.readSymbolicLink(bin).toString())
        assertEquals("/proc/mounts", Files.readSymbolicLink(mtab).toString())
        assertEquals("usr/lib", Files.readSymbolicLink(lib).toString())
    }

    private val chmodFs = object : FsOps {
        override fun symlink(target: String, link: File) {
            Files.createSymbolicLink(link.toPath(), File(target).toPath())
        }

        override fun hardlink(existing: File, link: File) {
            Files.createLink(link.toPath(), existing.toPath())
        }

        override fun chmod(file: File, mode: Int) {
            Files.setAttribute(file.toPath(), "unix:mode", mode)
        }
    }

    private val noLinksFs = object : FsOps {
        override fun symlink(target: String, link: File) {
            Files.createSymbolicLink(link.toPath(), File(target).toPath())
        }

        override fun hardlink(existing: File, link: File) {
            throw java.io.IOException("hard links not permitted")
        }

        override fun chmod(file: File, mode: Int) {
            Files.setAttribute(file.toPath(), "unix:mode", mode)
        }
    }

    private fun unixMode(file: File): Int =
        Files.getAttribute(file.toPath(), "unix:mode") as Int

    @Test
    fun extractionKeepsExecuteBitsOnFilesAndDirectories() {
        val archive = tar(
            entry("root/", type = '5'),
            entry("root/bin/", type = '5'),
            entry("root/bin/tool", data = "#!/bin/sh\n".toByteArray()),
            entry("root/etc/", type = '5', mode = 0b110_101_101), // 0755 directory in the header
        )
        val dest = tmp.newFolder("exec")

        TarExtractor.extract(ByteArrayInputStream(archive), dest, chmodFs, stripTopDir = "root")

        assertTrue("file keeps its execute bit", unixMode(File(dest, "bin/tool")) and 0x40 != 0)
        assertTrue("directory keeps its execute bit", unixMode(File(dest, "bin")) and 0x40 != 0)
        assertTrue("plain directory keeps its execute bit", unixMode(File(dest, "etc")) and 0x40 != 0)
    }

    @Test
    fun hardLinkCopyFallbackKeepsTheExecuteBit() {
        val archive = tar(
            entry("tools/", type = '5'),
            entry("tools/tool", data = "#!/bin/sh\n".toByteArray()),
            entry("tools/tool-alias", type = '1', link = "tools/tool"),
        )
        val dest = tmp.newFolder("fallback")

        TarExtractor.extract(ByteArrayInputStream(archive), dest, noLinksFs, stripTopDir = null)

        val alias = File(dest, "tools/tool-alias")
        assertTrue("copy fallback produced the hard link entry", alias.isFile)
        assertTrue("copied file keeps its execute bit", unixMode(alias) and 0x40 != 0)
    }

    private class Entry(
        val name: String,
        val type: Char,
        val link: String = "",
        val data: ByteArray = ByteArray(0),
        val mode: Int = 0b111_101_101,
    )

    private fun entry(
        name: String,
        type: Char = '0',
        link: String = "",
        data: ByteArray = ByteArray(0),
        mode: Int = 0b111_101_101,
    ) =
        Entry(name, type, link, data, mode)

    private fun tar(vararg entries: Entry): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            val header = ByteArray(512)
            put(header, 0, 100, e.name)
            put(header, 100, 8, octal(e.mode.toLong()))
            put(header, 108, 8, octal(0))
            put(header, 116, 8, octal(0))
            put(header, 124, 12, octal(e.data.size.toLong()))
            put(header, 136, 12, octal(0))
            header[156] = e.type.code.toByte()
            put(header, 157, 100, e.link)
            put(header, 257, 6, "ustar")
            put(header, 263, 2, "00")
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            var sum = 0
            for (b in header) sum += b.toInt() and 0xff
            put(header, 148, 7, octal(sum.toLong()))
            header[155] = ' '.code.toByte()
            out.write(header)
            if (e.data.isNotEmpty()) {
                out.write(e.data)
                val pad = (512 - e.data.size % 512) % 512
                out.write(ByteArray(pad))
            }
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun put(header: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, header, offset, minOf(bytes.size, length))
    }

    private fun octal(value: Long): String = java.lang.Long.toOctalString(value).padStart(7, '0')
}
