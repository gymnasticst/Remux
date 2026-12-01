package io.rustterm.distro

import java.io.File

/** Packages every guest receives after installation, plus the distro-specific additions. */
class ProvisionRules(
    /** Packages only this distribution ships or needs. */
    val extraPackages: List<String> = emptyList(),
    /** Extra apt-get(8) flags, e.g. rolling releases that change release metadata. */
    val aptFlags: String = "",
)

/**
 * Installs the base development environment (git, curl, Python, a compiler toolchain)
 * and Node.js 24+ inside the guest from the official linux-<arch> archive
 * (arm64 for aarch64 guests, x64 for x86_64 guests).
 *
 * The script is placed in the root file system during installation and executed on the
 * first interactive launch, so an interrupted run continues where it stopped: the marker
 * is written only after every step succeeded.
 */
object Provisioning {
    const val SCRIPT = "usr/local/bin/remux-base-provision"
    const val MARKER = "/var/lib/remux/base-provisioned"

    private const val D = "$"

    val basePackages = listOf(
        "git", "curl", "wget", "ca-certificates", "gnupg", "jq", "less", "nano",
        "unzip", "xz-utils", "tar", "procps", "psmisc", "python3", "python3-pip",
        "python3-venv", "build-essential", "openssh-client", "tzdata", "ripgrep",
    )

    fun packages(def: DistroDef): List<String> = basePackages + def.provision.extraPackages

    /** Guest-side script text. Pure so tests can inspect exactly what runs. */
    fun script(def: DistroDef): String {
        val packages = packages(def).joinToString(" ")
        val aptFlags = def.provision.aptFlags.trim()
        return """
#!/bin/bash
# REMUX_BASE_PROVISION_V1
# Installed by Remux for ${def.title} ${def.release}. Safe to re-run; no user files are changed.
set -eu
MARKER=$MARKER
LOG=/var/log/remux-base-provision.log
PACKAGES="$packages"
APT_FLAGS="$aptFlags"
mkdir -p /var/lib/remux /var/log /usr/local/bin
log() { printf '[Remux] %s\n' "${D}*" | tee -a "${D}LOG"; }
if [ -f "${D}MARKER" ]; then
  log "Base environment already installed; nothing to do."
  exit 0
fi
export DEBIAN_FRONTEND=noninteractive
export NEEDRESTART_MODE=a
APT_OPTS="-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
update_lists() {
  log "Updating package lists for ${def.title}"
  # shellcheck disable=SC2086
  if ! apt-get update -y ${D}APT_FLAGS >>"${D}LOG" 2>&1; then
    log "ERROR: apt-get update failed; last lines of ${D}LOG:"
    tail -n 20 "${D}LOG" | sed 's/^/[Remux]   /'
    exit 1
  fi
}
install_packages() {
  # shellcheck disable=SC2086
  apt-get install -y --no-install-recommends ${D}APT_OPTS ${D}PACKAGES 2>&1 | tee -a "${D}LOG"
  return "${D}{PIPESTATUS[0]}"
}
os_name=${D}(grep -s '^PRETTY_NAME=' /etc/os-release | cut -d= -f2- | tr -d '"')
free_mb=${D}(df -Pk / | awk 'NR==2 {print int(${D}4/1024)}')
log "Guest: ${D}{os_name:-unknown}; free space: ${D}{free_mb} MB"
if [ -n "${D}{free_mb}" ] && [ "${D}free_mb" -lt 1500 ] 2>/dev/null; then
  log "ERROR: not enough free space on / (need about 1.5 GB, have ${D}free_mb MB)"
  exit 1
fi
update_lists
log "Installing base packages: ${D}PACKAGES"
log "apt output is shown below and saved to ${D}LOG"
attempts=0
while :; do
  attempts=${D}((attempts + 1))
  if install_packages; then
    break
  fi
  if [ "${D}attempts" -ge 2 ]; then
    log "ERROR: package installation failed; last lines of ${D}LOG:"
    tail -n 20 "${D}LOG" | sed 's/^/[Remux]   /'
    exit 1
  fi
  log "Installation failed; refreshing package lists and retrying once"
  update_lists
done
log "Base packages installed."
node_major() {
  command -v node >/dev/null 2>&1 || return 1
  v=${D}(node -v 2>/dev/null) || return 1
  v=${D}{v#v}
  printf '%s' "${D}{v%%.*}"
}
major=${D}(node_major || true)
if [ -n "${D}{major:-}" ] && [ "${D}major" -ge 24 ] 2>/dev/null; then
  log "Node.js ${D}(node -v) is already installed."
else
  arch=${D}(uname -m | sed -e 's/^aarch64$/arm64/' -e 's/^x86_64$/x64/')
  case "${D}arch" in
    arm64|x64) ;;
    *) log "ERROR: unsupported architecture ${D}(uname -m) for Node.js"; exit 1 ;;
  esac
  log "Installing Node.js 24 (~30 MB, official linux-${D}arch build)"
  tmp=${D}(mktemp -d)
  trap 'rm -rf "${D}tmp"' EXIT
  base=https://nodejs.org/dist/latest-v24.x
  curl -fsSL "${D}base/SHASUMS256.txt" -o "${D}tmp/SHASUMS256.txt" || { log "ERROR: cannot download Node.js checksums"; exit 1; }
  name=${D}(awk '{print ${D}2}' "${D}tmp/SHASUMS256.txt" | grep -E "^node-v24\.[0-9.]+-linux-${D}{arch}\.tar\.xz${D}" | head -n 1)
  if [ -z "${D}name" ]; then
    log "ERROR: no linux-${D}{arch} Node.js 24 build listed in SHASUMS256.txt"
    exit 1
  fi
  ( cd "${D}tmp" && awk -v n="${D}name" '${D}2 == n' SHASUMS256.txt > SHA256.local && curl -fsSLO "${D}base/${D}name" && sha256sum -c SHA256.local ) >>"${D}LOG" 2>&1 || { log "ERROR: Node.js download failed checksum verification; see ${D}LOG"; exit 1; }
  tar -xJf "${D}tmp/${D}name" -C /usr/local --strip-components=1 --no-same-owner >>"${D}LOG" 2>&1 || { log "ERROR: cannot unpack Node.js archive; see ${D}LOG"; exit 1; }
  major=${D}(node_major || true)
  if [ -z "${D}{major:-}" ] || [ "${D}major" -lt 24 ] 2>/dev/null; then
    log "ERROR: Node.js 24 is not available after unpacking"
    exit 1
  fi
  log "Installed Node.js ${D}(node -v) and npm ${D}(npm -v)."
fi
printf '%s\n' "${D}(date -u +%Y-%m-%dT%H:%M:%SZ)" > "${D}MARKER"
log "Base environment ready."
""".trimIndent() + "\n"
    }

    fun ensure(def: DistroDef, root: File, fs: FsOps) {
        val w = RootWriter(root, fs)
        w.dir("usr/local/bin", 0x1ED)
        w.dir("var/lib/remux", 0x1ED)
        w.dir("var/log", 0x1ED)
        w.write(SCRIPT, script(def), 0x1ED)
        w.write(PROFILE, PROFILE_TEXT, 0x1A4)
    }

    /** Guests provisioned before the rename to Remux keep their marker under the old name. */
    const val LEGACY_MARKER = "/var/lib/rustterm/base-provisioned"

    /** Runs the installer from the first interactive login shell until its marker exists. */
    const val PROFILE = "etc/profile.d/remux-provision.sh"
    internal const val PROFILE_TEXT = """
# REMUX_BASE_PROVISION_V2: guests installed before this feature never ran the installer,
# and guests provisioned before the rename still carry the old marker path.
[ -f /var/lib/remux/base-provisioned ] && return 0
if [ -f /var/lib/rustterm/base-provisioned ]; then
  mkdir -p /var/lib/remux 2>/dev/null && cp /var/lib/rustterm/base-provisioned /var/lib/remux/base-provisioned 2>/dev/null && return 0
fi
[ -x /usr/local/bin/remux-base-provision ] || return 0
/usr/local/bin/remux-base-provision
"""

    /** Kept current on every launch so guests installed by older builds get prompt marks too. */
    const val MARKS_FILE = "etc/profile.d/00-remux-marks.sh"

    /** Bash prompt marks: `C` before a command runs, `D;<status>` plus `A` when it ends. */
    const val MARKS = "# OSC 133: Remux times commands and notifies about long ones.\n" +
        "if [ -n \"${D}{BASH_VERSION-}\" ]; then\n" +
        "  PS0='${D}(printf \"\\033]133;C\\007\")'\n" +
        "  PROMPT_COMMAND='__rt_status=${D}?; printf \"\\033]133;D;%s\\007\" \"${D}__rt_status\"; printf \"\\033]133;A\\007\";'\"${D}{PROMPT_COMMAND-}\"\n" +
        "fi\n"

    fun ensureMarks(root: File, fs: FsOps) {
        val file = File(root, MARKS_FILE)
        if (file.isFile && runCatching { file.readText() }.getOrNull() == MARKS) return
        RootWriter(root, fs).write(MARKS_FILE, MARKS, 0x1A4)
    }
}
