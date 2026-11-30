package io.rustterm.distro

import java.io.File
import java.util.Base64

/** A Linux distribution that can be installed as a root file system and entered with proot. */
class DistroDef(
    val id: String,
    val title: String,
    val release: String,
    /** Base URLs that each serve `oci/index.json` and `oci/blobs/rootfs.tar.gz` (tried in order). */
    val bases: List<String>,
    val shell: List<String>,
    val approxDownloadMb: Int,
    val approxDiskMb: Int,
    val configure: (root: File, fs: FsOps) -> Unit,
    // Checksum/metadata format for the vendor rootfs (legacy OCI parsing remains for tests).
    val imageFormat: ImageFormat = ImageFormat.OCI,
    val archivePath: String = "oci/blobs/rootfs.tar.gz",
    val metadataPath: String = "oci/index.json",
    /** Vendor archives compressed with xz instead of gzip. */
    val archiveXz: Boolean = false,
    /** Archives that wrap the root file system in one top-level directory. */
    val stripTopDir: String? = null,
    /** Post-install environment: package names and apt flags that differ per distribution. */
    val provision: ProvisionRules = ProvisionRules(),
)

enum class ImageFormat { OCI, SHA256SUMS, SHA256_FILE }

/** Validates vendor checksums before the installer will extract downloaded files. */
object ArchiveChecksums {
    fun lookup(text: String, name: String): OciLayer? {
        if (name.isBlank() || name.contains('/')) return null
        val line = text.lineSequence().firstNotNullOfOrNull { line ->
            val m = Regex("^([0-9a-fA-F]{64})\\s+\\*?([^\\s]+)\\s*${'$'}").matchEntire(line.trim())
            if (m != null && m.groupValues[2].removePrefix("./") == name) m.groupValues[1] else null
        } ?: return null
        return OciLayer(line.lowercase(java.util.Locale.ROOT), -1)
    }
}


class OciLayer(val sha256: String, val size: Long)

object OciIndex {
    /**
     * Reads the layer digest of a single-layer image from an OCI `index.json` whose manifest descriptor
     * embeds the manifest (`"data"`), as published by debuerreotype. Returns null for anything else.
     */
    fun parseLayer(indexJson: String): OciLayer? {
        val data = Regex("\"data\"\\s*:\\s*\"([A-Za-z0-9+/=]+)\"").find(indexJson)?.groupValues?.get(1) ?: return null
        val manifest = try {
            String(Base64.getDecoder().decode(data), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val layers = Regex("\"layers\"\\s*:\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL).find(manifest)?.groupValues?.get(1) ?: return null
        val digests = Regex("\"digest\"\\s*:\\s*\"sha256:([0-9a-f]{64})\"").findAll(layers).toList()
        if (digests.size != 1) return null
        val size = Regex("\"size\"\\s*:\\s*(\\d+)").find(layers)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        return OciLayer(digests[0].groupValues[1], size)
    }
}

/** Writes small configuration files into a root file system under construction. */
class RootWriter(private val root: File, private val fs: FsOps) {
    fun write(rel: String, text: String, mode: Int = 0x1A4) {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        val p = f.toPath()
        if (java.nio.file.Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) java.nio.file.Files.delete(p)
        f.writeText(text)
        fs.chmod(f, mode)
    }

    fun dir(rel: String, mode: Int) {
        val d = File(root, rel)
        d.mkdirs()
        fs.chmod(d, mode)
    }
}

/** Official Ubuntu Base 24.04 LTS ARM64 tarballs and checksum manifests. */
object Ubuntu {
    private const val ARCHIVE = "ubuntu-base-24.04.5-base-arm64.tar.gz"
    val def = DistroDef(
        id = "ubuntu", title = "Ubuntu", release = "24.04 LTS (noble)",
        bases = listOf(
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release",
            "https://cdimages.ubuntu.com/ubuntu-base/releases/24.04/release",
        ),
        shell = listOf("/bin/bash", "-l"),
        approxDownloadMb = 30, approxDiskMb = 140,
        configure = ::configure,
        imageFormat = ImageFormat.SHA256SUMS,
        archivePath = ARCHIVE, metadataPath = "SHA256SUMS",
    )

    fun configure(root: File, fs: FsOps) {
        // Configure Ubuntu independently. Do not call Debian.configure(): it
        // injected Debian-specific profile and filenames into every Ubuntu image.
        val w = RootWriter(root, fs)
        w.write("etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        w.write("etc/hosts", "127.0.0.1 localhost localhost.localdomain\n::1 localhost ip6-localhost\n")
        w.write("etc/hostname", "rustterm-ubuntu\n")
        w.write("etc/apt/apt.conf.d/99rustterm-proot", "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n")
        w.write("etc/apt/apt.conf.d/99rustterm-output", "Dpkg::Use-Pty \"0\";\n")
        w.write("etc/timezone", "Etc/UTC\n")
        w.write("etc/dpkg/dpkg.cfg.d/99rustterm-unsafe-io", "force-unsafe-io\n")
        w.write("usr/sbin/policy-rc.d", "#!/bin/sh\nexit 101\n", 0x1ED)
        w.dir(".", 0x1ED)
        w.dir("tmp", 0x3FF)
        w.dir("var/tmp", 0x3FF)
        w.dir("root", 0x1C0)
        w.dir("etc/profile.d", 0x1ED)
        AptDiagnostics.ensure(root, fs)
        if (!File(root, "etc/apt/sources.list").isFile &&
            !File(root, "etc/apt/sources.list.d/ubuntu.sources").isFile) {
            w.write("etc/apt/sources.list.d/rustterm-ubuntu.sources", """
            Types: deb
            URIs: http://ports.ubuntu.com/ubuntu-ports
            Suites: noble noble-updates noble-backports
            Components: main restricted universe multiverse
            Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg

            Types: deb
            URIs: http://ports.ubuntu.com/ubuntu-ports
            Suites: noble-security
            Components: main restricted universe multiverse
            Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
        """.trimIndent() + "\n")
        }
        w.write("etc/profile.d/rustterm-ubuntu.sh", """
            alias ll='ls -lah'
            export EDITOR=nano
            if [ ! -e "${'$'}HOME/.rustterm-ubuntu-hint" ]; then
              echo "Ubuntu 24.04 LTS in RustTerm. Base packages and Node.js 24 install automatically."
              echo "Add more with: apt install <package>"
              : > "${'$'}HOME/.rustterm-ubuntu-hint"
            fi
        """.trimIndent() + "\n", 0x1ED)
    }
}

/** Official Debian ARM64 container rootfs published by the debuerreotype project. */
object Debian {
    private const val BASE = "https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/dist-arm64v8/bookworm"
    val def = DistroDef(
        id = "debian", title = "Debian", release = "12 (bookworm)",
        bases = listOf(BASE),
        shell = listOf("/bin/bash", "-l"),
        approxDownloadMb = 48, approxDiskMb = 220,
        configure = ::configure,
        imageFormat = ImageFormat.OCI,
        archivePath = "oci/blobs/rootfs.tar.gz", metadataPath = "oci/index.json",
    )

    fun configure(root: File, fs: FsOps) {
        val w = RootWriter(root, fs)
        w.write("etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        w.write("etc/hosts", "127.0.0.1 localhost localhost.localdomain\n::1 localhost ip6-localhost\n")
        w.write("etc/hostname", "rustterm-debian\n")
        w.write("etc/apt/apt.conf.d/99rustterm-proot", "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n")
        w.write("etc/apt/apt.conf.d/99rustterm-output", "Dpkg::Use-Pty \"0\";\n")
        w.write("etc/timezone", "Etc/UTC\n")
        w.write("etc/dpkg/dpkg.cfg.d/99rustterm-unsafe-io", "force-unsafe-io\n")
        w.write("usr/sbin/policy-rc.d", "#!/bin/sh\nexit 101\n", 0x1ED)
        w.dir(".", 0x1ED)
        w.dir("tmp", 0x3FF)
        w.dir("var/tmp", 0x3FF)
        w.dir("root", 0x1C0)
        w.dir("etc/profile.d", 0x1ED)
        AptDiagnostics.ensure(root, fs)
        if (!File(root, "etc/apt/sources.list").isFile &&
            !File(root, "etc/apt/sources.list.d/debian.sources").isFile) {
            w.write("etc/apt/sources.list.d/rustterm-debian.list", """
            deb http://deb.debian.org/debian bookworm main contrib non-free-firmware
            deb http://deb.debian.org/debian bookworm-updates main contrib non-free-firmware
            deb http://security.debian.org/debian-security bookworm-security main contrib non-free-firmware
        """.trimIndent() + "\n")
        }
        w.write("etc/profile.d/rustterm-debian.sh", """
            alias ll='ls -lah'
            export EDITOR=nano
            if [ ! -e "${'$'}HOME/.rustterm-debian-hint" ]; then
              echo "Debian 12 (bookworm) in RustTerm. Base packages and Node.js 24 install automatically."
              echo "Add more with: apt install <package>"
              : > "${'$'}HOME/.rustterm-debian-hint"
            fi
        """.trimIndent() + "\n", 0x1ED)
    }
}

/** Kali NetHunter minimal ARM64 root file system with the official checksum manifest. */
object Kali {
    private const val ARCHIVE = "kali-nethunter-rootfs-minimal-arm64.tar.xz"
    val def = DistroDef(
        id = "kali", title = "Kali", release = "rolling (NetHunter minimal)",
        bases = listOf("https://kali.download/nethunter-images/current/rootfs"),
        shell = listOf("/bin/bash", "-l"),
        approxDownloadMb = 119, approxDiskMb = 700,
        configure = ::configure,
        imageFormat = ImageFormat.SHA256SUMS,
        archivePath = ARCHIVE, metadataPath = "SHA256SUMS",
        archiveXz = true, stripTopDir = "kali-arm64",
        // Rolling release: apt must accept changed release metadata, and Kali names netcat explicitly.
        provision = ProvisionRules(
            extraPackages = listOf("netcat-traditional"),
            aptFlags = "--allow-releaseinfo-change",
        ),
    )

    fun configure(root: File, fs: FsOps) {
        val w = RootWriter(root, fs)
        w.write("etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        w.write("etc/hosts", "127.0.0.1 localhost localhost.localdomain\n::1 localhost ip6-localhost\n")
        w.write("etc/hostname", "rustterm-kali\n")
        w.write("etc/apt/apt.conf.d/99rustterm-proot", "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n")
        w.write("etc/apt/apt.conf.d/99rustterm-output", "Dpkg::Use-Pty \"0\";\n")
        w.write("etc/timezone", "Etc/UTC\n")
        w.write("etc/dpkg/dpkg.cfg.d/99rustterm-unsafe-io", "force-unsafe-io\n")
        w.write("usr/sbin/policy-rc.d", "#!/bin/sh\nexit 101\n", 0x1ED)
        w.dir(".", 0x1ED)
        w.dir("tmp", 0x3FF)
        w.dir("var/tmp", 0x3FF)
        w.dir("root", 0x1C0)
        w.dir("etc/profile.d", 0x1ED)
        AptDiagnostics.ensure(root, fs)
        // The NetHunter image already ships kali-rolling sources and its keyring.
        if (!File(root, "etc/apt/sources.list").isFile &&
            !File(root, "etc/apt/sources.list.d/kali.sources").isFile) {
            w.write("etc/apt/sources.list.d/rustterm-kali.list", """
            deb http://http.kali.org/kali kali-rolling main contrib non-free non-free-firmware
        """.trimIndent() + "\n")
        }
        w.write("etc/profile.d/rustterm-kali.sh", """
            alias ll='ls -lah'
            export EDITOR=nano
            if [ ! -e "${'$'}HOME/.rustterm-kali-hint" ]; then
              echo "Kali rolling in RustTerm. Base packages and Node.js 24 install automatically."
              echo "Extra tools: apt install nmap sqlmap"
              : > "${'$'}HOME/.rustterm-kali-hint"
            fi
        """.trimIndent() + "\n", 0x1ED)
    }
}

/** Installable guests. The first entry is the default for fresh installations. */
object DistroCatalog {
    val all: List<DistroDef> = listOf(Ubuntu.def, Debian.def, Kali.def)
    fun byId(id: String?): DistroDef = all.firstOrNull { it.id == id } ?: Ubuntu.def
    fun has(id: String?): Boolean = all.any { it.id == id }
}
