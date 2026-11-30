package io.rustterm.distro

import android.content.Context
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** Installs only app-managed launch scripts. On fresh Ubuntu installs,
 * MainActivity explicitly launches the RE toolchain in a separate terminal tab. */
object ReToolsGuest {
    private const val SIGNATURE = "TERMAI_RETOOLS_MANAGED_V1"
    private val scripts = mapOf(
        "retools/rustterm" to "usr/local/bin/rustterm",
        "retools/welcome.sh" to "etc/profile.d/rustterm-welcome.sh",
        "retools/retools.py" to "usr/local/lib/rustterm/retools.py",
        "retools/retools_managed.py" to "usr/local/lib/rustterm/retools_managed.py",
        "retools/rustterm_backup.py" to "usr/local/lib/rustterm/rustterm_backup.py",
        "retools/rustterm_select.py" to "usr/local/lib/rustterm/rustterm_select.py",
        "retools/rustterm-agent.mjs" to "usr/local/lib/rustterm/rustterm-agent.mjs",
    )
    val supported = listOf("terminal-shell", "opencode", "rea", "ghidra", "jadx", "kuna", "electron", "apktool", "adb", "nuclei",
        "radare2", "binutils", "file", "hexedit", "yara", "exiftool", "sqlite", "aapt", "apksigner", "zipalign",
        "ffuf", "gobuster", "sqlmap", "whatweb", "binwalk", "squashfs-tools", "device-tree-compiler", "u-boot-tools",
        "sleuthkit", "foremost", "hashdeep", "testdisk", "nmap", "tshark", "dnsutils", "netcat", "git", "curl",
        "jq", "ripgrep", "python-venv", "build-tools", "backup-crypto", "httpx", "subfinder", "katana", "ubi_reader", "mcp", "global-config")

    private fun safeDirectory(root: File, rel: String): File {
        var p = root
        for (part in rel.split('/')) {
            require(part.isNotEmpty() && part != "." && part != "..")
            p = File(p, part)
            val path = p.toPath()
            require(!Files.isSymbolicLink(path)) { "Cannot install RE Tools through symlink: $rel" }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) require(p.mkdir()) { "Cannot create ${p.path}" }
            require(p.isDirectory) { "Not a directory: ${p.path}" }
        }
        return p
    }

    fun ensure(ctx: Context, rootfs: File) {
        for ((asset, destination) in scripts) {
            val file = File(rootfs, destination)
            safeDirectory(rootfs, destination.substringBeforeLast('/'))
            require(!Files.isSymbolicLink(file.toPath())) { "Refusing to overwrite symlink: $destination" }
            val contents = ctx.assets.open(asset).use { it.readBytes() }
            // Never overwrite a user-provided command or script.
            if (file.exists()) {
                val existing = file.readText()
                require(SIGNATURE in existing) { "User file preserved: $destination" }
                if (file.readBytes().contentEquals(contents)) continue
            }
            val tmp = File(file.parentFile, file.name + ".new-rustterm")
            require(!Files.isSymbolicLink(tmp.toPath()))
            tmp.outputStream().use { it.write(contents) }
            Os.chmod(tmp.absolutePath, if (destination.endsWith(".py")) 0x1A4 else 0x1ED)
            require(tmp.renameTo(file)) { "Failed to install $destination" }
        }
        refreshOwnedShellAppearance(ctx, rootfs)
    }

    /**
     * Update only our signed .zshrc when the APK supplies a new appearance.
     * Existing user-created or edited shell profiles are never changed.
     * No APT access is needed, so this also works while dpkg is unhealthy.
     */
    private fun refreshOwnedShellAppearance(ctx: Context, rootfs: File) {
        val home = File(rootfs, "root")
        if (!home.isDirectory || Files.isSymbolicLink(home.toPath())) return
        val file = File(home, ".zshrc")
        val signature = File(home, "..zshrc.rustterm-sha256")
        if (!file.isFile || !signature.isFile ||
            Files.isSymbolicLink(file.toPath()) || Files.isSymbolicLink(signature.toPath())) return
        val existing = file.readBytes()
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        if (digest(existing) != signature.readText().trim()) return
        val updated = ctx.assets.open("retools/managed-zshrc").use { it.readBytes() }
        if (!String(updated, Charsets.UTF_8).startsWith("# $SIGNATURE")) return
        if (existing.contentEquals(updated)) return
        val temp = File.createTempFile(".rustterm-zsh-", ".tmp", home)
        try {
            temp.outputStream().use { output ->
                output.write(updated)
                output.fd.sync()
            }
            Os.chmod(temp.absolutePath, 0x180) // 0600, matching the managed .zshrc
            require(temp.renameTo(file)) { "Cannot refresh the signed RustTerm shell appearance" }
            // The signature update is written atomically as well. If this fails,
            // future refreshes safely stop instead of overwriting unknown data.
            val sigTemp = File.createTempFile(".rustterm-sign-", ".tmp", home)
            try {
                sigTemp.writeText(digest(updated) + "\n")
                Os.chmod(sigTemp.absolutePath, 0x180)
                require(sigTemp.renameTo(signature)) { "Cannot update RustTerm shell signature" }
            } finally {
                sigTemp.delete()
            }
        } finally {
            temp.delete()
        }
    }

    /** Shell command is built from a closed whitelist; no user-supplied shell fragment. */
    fun command(requested: String?, mode: String): String {
        require(mode in setOf("install", "update", "retry", "status", "doctor", "setup-opencode", "connect-rea", "open-opencode", "menu", "logs", "backup", "migrate", "system-update"))
        val tools = (requested ?: "").split(',').filter { it.isNotBlank() }
        require(tools.all { it in supported || (it == "all" && tools.size == 1) }) { "Unknown RE tool" }
        return when (mode) {
            "install" -> {
                require(tools.isNotEmpty()) { "No tools selected" }
                "rustterm install ${tools.joinToString(" ")}"
            }
            else -> "rustterm $mode"
        }
    }

    /** Run install in a dedicated interactive terminal, return to a shell when finished. */
    fun asTask(spec: LaunchSpec, def: DistroDef, script: String, label: String = "retools"): LaunchSpec {
        require(script.startsWith("rustterm "))
        require(spec.args.takeLast(def.shell.size) == def.shell)
        val shell = def.shell.first()
        val run = "$script; code=\$?; printf '\\nRE Tools finished (exit %s).\\n' \"\$code\"; exec $shell -l"
        return LaunchSpec(
            spec.command,
            spec.args.dropLast(def.shell.size) + listOf(shell, "-lc", run),
            spec.env,
            spec.cwd,
            label,
        )
    }
}
