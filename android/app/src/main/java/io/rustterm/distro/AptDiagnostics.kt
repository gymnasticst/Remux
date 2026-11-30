package io.rustterm.distro

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Optional read-only diagnostic command. Never runs apt upgrade or modifies dpkg state. */
object AptDiagnostics {
    const val SCRIPT_NAME = "termai-apt-diagnose"
    private const val SIGNATURE = "# TermAI APT diagnostics (managed by TermAI)"
    val script = """#!/bin/sh
$SIGNATURE
# Collect the FIRST error, not only the summary returned by apt.
set -u
umask 077
if [ -d "${'$'}HOME/storage/downloads" ] && [ -w "${'$'}HOME/storage/downloads" ]; then
  output_dir="${'$'}HOME/storage/downloads"
elif [ -d /sdcard/Download ] && [ -w /sdcard/Download ]; then
  output_dir=/sdcard/Download
else
  output_dir="${'$'}HOME/.cache/termai"
fi
mkdir -p "${'$'}output_dir" || exit 1
report=$(mktemp "${'$'}output_dir/termai-apt-$(date +%Y%m%d-%H%M%S)-XXXXXX.txt") || exit 1
{
  echo '=== DATE AND SYSTEM ==='
  date -Is
  cat /etc/os-release 2>/dev/null
  echo '=== MOUNTS AND PERMISSIONS ==='
  ls -ld / /tmp /var/tmp /var/lib/dpkg /usr/bin/dpkg 2>&1
  df -h / /tmp 2>&1
  echo '=== DPKG ==='
  /usr/bin/dpkg --version 2>&1
  /usr/bin/dpkg --audit 2>&1
  echo '=== DBUS PACKAGE STATUS (read-only) ==='
  dpkg-query -W -f='${'$'}{Status} ${'$'}{Version}\n' dbus 2>&1 || :
  echo '=== PROOT LINK2SYMLINK BACKING STORE ==='
  ls -ld /.l2s 2>&1 || :
  echo '=== STATOOVERRIDE FILE METADATA (no contents read) ==='
  ls -ld /var/lib/dpkg/statoverride /var/lib/dpkg/statoverride-old 2>&1 || :
  echo '=== DPKG BACKUP FILE OPERATIONS (disposable test files only) ==='
  # dpkg-statoverride creates *-old backups; under PRoot a file may be writable
  # while hard links or renames are rejected by the underlying Android FS.
  # Never touch real status/statoverride databases or clear the pending package.
  probe=$(mktemp -d /var/lib/dpkg/.termai-probe.XXXXXXXX 2>/dev/null) || probe=''
  if [ -n "${'$'}probe" ]; then
    if printf 'termai-test\n' > "${'$'}probe/source"; then
      echo 'write: OK'
      if ln "${'$'}probe/source" "${'$'}probe/hardlink" 2>&1; then
        echo 'hardlink: OK'
      else
        echo 'hardlink: FAILED (possible PRoot/filesystem incompatibility)'
      fi
      if mv "${'$'}probe/source" "${'$'}probe/renamed" 2>&1; then
        echo 'rename: OK'
      else
        echo 'rename: FAILED (possible PRoot/filesystem incompatibility)'
      fi
    else
      echo 'write: FAILED'
    fi
    rm -f -- "${'$'}probe/source" "${'$'}probe/hardlink" "${'$'}probe/renamed"
    rmdir -- "${'$'}probe" 2>&1 || echo 'WARNING: temporary probe directory needs manual inspection'
  else
    echo 'Cannot create temporary probe directory in /var/lib/dpkg'
  fi
  echo '=== DPKG SIBLING HARDLINK (disposable files, actual db untouched) ==='
  # Reproduce dpkg's hard-link backup in the same parent directory as statoverride,
  # without linking, renaming or modifying any real database files.
  source_file=$(mktemp /var/lib/dpkg/.termai-link.XXXXXXXX 2>/dev/null) || source_file=''
  if [ -n "${'$'}source_file" ]; then
    backup_file="${'$'}source_file-old"
    if ln -- "${'$'}source_file" "${'$'}backup_file" 2>&1; then
      echo 'sibling-hardlink: OK'
    else
      echo 'sibling-hardlink: FAILED (possible PRoot hardlink emulation error)'
    fi
    rm -f -- "${'$'}source_file" "${'$'}backup_file"
  else
    echo 'sibling-hardlink: COULD NOT CREATE TEST FILE'
  fi
  echo '=== APT CHECK (no packages changed) ==='
  apt-get check 2>&1
  echo '=== APT SANDBOX AND DPKG PATH ==='
  apt-config dump 2>/dev/null | grep -E '^(APT::Sandbox::User|Dir::Bin::dpkg|Dpkg::Use-Pty) ' || :
  echo '=== APT TERMINAL LOG ==='
  tail -n 160 /var/log/apt/term.log 2>&1
  echo '=== APT HISTORY ==='
  tail -n 70 /var/log/apt/history.log 2>&1
  echo '=== DPKG LOG ==='
  tail -n 100 /var/log/dpkg.log 2>&1
} > "${'$'}report" 2>&1
printf 'TermAI diagnostics saved: %s\n' "${'$'}report"
echo 'Review the report before sharing; package logs may contain private details.'
"""

    /** Install without following a symlink or replacing a user-owned command. */
    fun ensure(rootfs: File, fs: FsOps) {
        if (!rootfs.isDirectory || Files.isSymbolicLink(rootfs.toPath())) return
        var dir = rootfs
        for (component in listOf("usr", "local", "bin")) {
            dir = File(dir, component)
            if (Files.isSymbolicLink(dir.toPath())) return
            if (!dir.exists()) {
                if (!dir.mkdir()) return
                fs.chmod(dir, 0x1ED) // new directories must be traversable in the guest
            }
            if (!dir.isDirectory) return
        }
        val file = File(dir, SCRIPT_NAME)
        if (Files.isSymbolicLink(file.toPath())) return
        if (file.exists()) {
            if (!file.isFile || file.length() > 32_768 || !file.readText().contains(SIGNATURE)) return
            if (file.readText() == script) return
        }
        file.writeText(script)
        fs.chmod(file, 0x1ED) // 0755
    }
}
