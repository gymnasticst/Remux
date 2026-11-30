package io.rustterm.distro

import java.io.File

/** Everything needed to start a shell on a PTY. */
class LaunchSpec(
    val command: String,
    val args: List<String>,
    val env: List<String>,
    val cwd: String,
    val title: String,
)

object Launch {
    const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /**
     * A distribution under proot. proot and its loader live in the app's native library directory because
     * that is the only place Android lets an app execute files from.
     * [noSeccomp] disables PRoot's seccomp acceleration as an opt-in fallback for incompatible kernels.
     * This mode can interfere with dpkg/APT on some devices; keep it off unless needed.
     */
    fun guest(
        def: DistroDef,
        nativeLibDir: String,
        rootfs: File,
        prootTmp: File,
        androidEnv: List<String> = emptyList(),
        noSeccomp: Boolean = false,
        /** Trusted, existing, non-symlink backing directory prepared by Link2SymlinkStore. */
        link2symlinkStore: File? = null,
        /** Host path of the primary shared-storage volume (e.g. /storage/emulated/0), or null to bind nothing. */
        sharedStorage: String? = null,
        /** Android-private backup directory mounted outside the Ubuntu rootfs. */
        privateBackups: File? = null,
    ): LaunchSpec {
        val args = ArrayList<String>()
        args += listOf(
            "proot", "--kill-on-exit", "--link2symlink", "-L", "-0",
            "-r", rootfs.absolutePath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", File(rootfs, "tmp").absolutePath + ":/dev/shm",
            // New Termux PRoot (5.1.107.102) rejects --tcsetsf2tcsets.
            // Do not pass retired flags to its parser: Ubuntu must reach /bin/bash.
        )
        if (link2symlinkStore != null) {
            // PRoot intermediates refer to the absolute *host* path of this
            // directory. Bind that path to itself in the guest, so valid
            // backing targets remain reachable after chroot translation.
            val hostStore = link2symlinkStore.absolutePath
            args += listOf("-b", "$hostStore:$hostStore")
        }
        if (sharedStorage != null) {
            // Same paths as on Android, so the links in ~/storage work unchanged inside the guest.
            args += listOf("-b", "/storage", "-b", "$sharedStorage:/sdcard")
        }
        if (privateBackups != null) {
            require(privateBackups.isDirectory && !java.nio.file.Files.isSymbolicLink(privateBackups.toPath()))
            args += listOf("-b", "${privateBackups.absolutePath}:/mnt/rustterm-backups")
        }
        args += listOf("-w", "/root")
        args += def.shell
        val env = ArrayList<String>()
        env += "PROOT_TMP_DIR=${prootTmp.absolutePath}"
        env += "PROOT_LOADER=$nativeLibDir/libproot-loader.so"
        // Ubuntu is ARM64-only. Do not point a new PRoot at the old 2023 32-bit loader.
        // PRoot 5.1.107.102's official aarch64 package supplies the 64-bit loader.
        if (File(nativeLibDir, "libproot-loader32.so").isFile)
            env += "PROOT_LOADER_32=$nativeLibDir/libproot-loader32.so"
        // Android's dynamic linker needs Termux's two runtime libraries next to PRoot.
        env += "LD_LIBRARY_PATH=$nativeLibDir"
        if (link2symlinkStore != null) env += "PROOT_L2S_DIR=${link2symlinkStore.absolutePath}"
        if (noSeccomp) env += "PROOT_NO_SECCOMP=1"
        env += "HOME=/root"
        env += "USER=root"
        env += "LOGNAME=root"
        env += "SHELL=${def.shell.first()}"
        env += "TERM=xterm-256color"
        env += "COLORTERM=truecolor"
        env += "LANG=C.UTF-8"
        // Ubuntu uses dpkg/debconf. DEBIAN_FRONTEND is the standard *Ubuntu*
        // debconf variable; it does NOT select or install the Debian distribution.
        // Minimal Ubuntu Base images have no dialog/Term::ReadLine. Maintainer
        // scripts can otherwise prompt or fall back to teletype.
        // A user can still select an interactive frontend for an individual command.
        env += "DEBIAN_FRONTEND=noninteractive"
        env += "DEBCONF_NONINTERACTIVE_SEEN=true"
        env += "TZ=Etc/UTC"
        env += "TMPDIR=/tmp"
        env += "PATH=$GUEST_PATH"
        env += androidEnv
        return LaunchSpec("$nativeLibDir/libproot.so", args, env, prootTmp.absolutePath, def.id)
    }
}
