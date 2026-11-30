# TERMAI_RETOOLS_MANAGED_V1
"""RTools v2 lifecycle. Imported by the original installer, never by OpenCode.

Only a new RTools-managed Ubuntu may be changed without explicit migration.
Unmanaged installations remain untouched. The state journal is separate from
logs and is written atomically after every verified component transition.
"""
from __future__ import annotations
import contextlib
from concurrent.futures import ThreadPoolExecutor, as_completed
import datetime as dt
import fcntl
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time

STATE_DIR = Path(os.environ.get('RTOOLS_STATE_DIR', os.environ.get('TERMAI_STATE_DIR', '/var/lib/rtools')))
LOG_DIR = Path(os.environ.get('RTOOLS_LOG_DIR', os.environ.get('TERMAI_LOG_DIR', '/var/log/rtools')))
GLOBAL_CONFIG = Path(os.environ.get('RTOOLS_GLOBAL_CONFIG', os.environ.get('TERMAI_GLOBAL_CONFIG', '/root/.config/opencode/opencode.json')))
SIGNATURE = 'TERMAI_RETOOLS_MANAGED_V1'
CANDIDATES = {
    'radare2': ('radare2', 'r2'),
    'binutils': ('binutils', 'readelf'),
    'file': ('file', 'file'),
    'hexedit': ('hexedit', 'hexedit'),
    'yara': ('yara', 'yara'),
    'exiftool': ('libimage-exiftool-perl', 'exiftool'),
    'sqlite': ('sqlite3', 'sqlite3'),
    'aapt': ('aapt', 'aapt'),
    'zipalign': ('zipalign', 'zipalign'),
    'ffuf': ('ffuf', 'ffuf'),
    'gobuster': ('gobuster', 'gobuster'),
    'sqlmap': ('sqlmap', 'sqlmap'),
    'whatweb': ('whatweb', 'whatweb'),
    'binwalk': ('binwalk', 'binwalk'),
    'squashfs-tools': ('squashfs-tools', 'unsquashfs'),
    'device-tree-compiler': ('device-tree-compiler', 'dtc'),
    'u-boot-tools': ('u-boot-tools', 'mkimage'),
    'sleuthkit': ('sleuthkit', 'fls'),
    'foremost': ('foremost', 'foremost'),
    'hashdeep': ('hashdeep', 'hashdeep'),
    'testdisk': ('testdisk', 'testdisk'),
    'nmap': ('nmap', 'nmap'),
    'tshark': ('tshark', 'tshark'),
    'dnsutils': ('dnsutils', 'dig'),
    'netcat': ('netcat-openbsd', 'nc'),
    'git': ('git', 'git'),
    'curl': ('curl', 'curl'),
    'jq': ('jq', 'jq'),
    'ripgrep': ('ripgrep', 'rg'),
    'python-venv': ('python3-venv', 'python3'),
    'build-tools': ('build-essential', 'gcc'),
    'backup-crypto': ('gnupg', 'gpg'),
}
GO_TOOLS = {
    'httpx': 'github.com/projectdiscovery/httpx/cmd/httpx@latest',
    'subfinder': 'github.com/projectdiscovery/subfinder/v2/cmd/subfinder@latest',
    'katana': 'github.com/projectdiscovery/katana/cmd/katana@latest',
}
OTHER_TOOLS = ('ubi_reader',)


class RollbackConflict(RuntimeError):
    """Restoring a managed binary tree would also replace unknown files."""


# Updating an APT package can change system libraries used by active Ubuntu
# sessions. The interactive application must not make that decision for them.
SYSTEM_PACKAGES = set(CANDIDATES) | {'apktool', 'adb', 'terminal-shell'}
PINNED_COMPONENTS = {
    'ghidra': 'Pinned ARM64 decompiler build; a compatible new release has not been validated',
    'jadx': 'Pinned REA/JADX headless bridge; an updated compatible pair has not been validated',
}


def system_update_permission(*, proc_root=Path('/proc'), own_pid=None):
    """Permit package upgrades only under an explicit idle-boot handoff.

    This environment token is deliberately NEVER set by the ordinary Updates
    tab or by the CLI. A later Android maintenance entrypoint may supply it
    only after preventing new guest sessions during the APT transaction.
    Also reject visible PRoot/shell jobs that are not our own ancestors. If
    /proc cannot be inspected, do not guess that the machine is idle.
    """
    if os.environ.get('RTOOLS_MAINTENANCE_BOOT') != '1':
        return False
    try:
        ancestors = set()
        parent = own_pid if own_pid is not None else os.getpid()
        # PRoot emulates UID 0 inside Ubuntu; procfs is still owned by the
        # Android app UID. Comparing against os.getuid() would be incorrect.
        owner = (proc_root/str(parent)).stat().st_uid
        while parent > 1 and parent not in ancestors:
            ancestors.add(parent)
            status = (proc_root/str(parent)/'status').read_text(encoding='ascii')
            line = next(x for x in status.splitlines() if x.startswith('PPid:'))
            parent = int(line.split(':', 1)[1].strip())
        names = {'proot', 'bash', 'zsh', 'opencode', 'apt-get', 'dpkg'}
        for entry in proc_root.iterdir():
            if not entry.name.isdigit() or int(entry.name) in ancestors:
                continue
            try:
                # Android may restrict /proc for *other* app UIDs. Their
                # unreadable cmdlines do not describe RTools guest processes.
                if entry.stat().st_uid != owner:
                    continue
                args = (entry/'cmdline').read_bytes().split(b'\x00')[:3]
                first = [Path(os.fsdecode(item)).name for item in args if item]
                if any(name in names or name.startswith('proot') for name in first):
                    return False
            except (OSError, ValueError):
                # A kernel-owned process may be inaccessible, but if procfs
                # denies inspection we cannot prove guest quiescence.
                return False
        return True
    except (OSError, ValueError, StopIteration):
        return False

# Some programs can be installed inside unprivileged Android PRoot, but not all
# their hardware/kernel features are available. This is a capability notice,
# NOT proof that the program has passed a live Android smoke test.
PROOT_LIMITATIONS = {
    'adb': 'USB device access depends on Android permissions and external transport; adb over TCP may work.',
    'nmap': 'Raw-socket SYN/OS-detection scans require kernel capabilities; use unprivileged connect scans where authorized.',
    'tshark': 'Live packet capture requires capture privileges; reading existing PCAP files does not.',
    'netcat': 'Binding privileged ports and low-level socket options may require unavailable capabilities.',
    'squashfs-tools': 'Extract SquashFS images in userspace; mounting a filesystem requires CAP_SYS_ADMIN.',
    'testdisk': 'Raw block-device access is restricted; inspect accessible disk images instead.',
    'sleuthkit': 'Analyze accessible filesystem images; raw physical block devices are generally inaccessible.',
    'ghidra': 'GUI mode requires an Android-compatible X server; the headless decompiler needs native ARM64 binaries.',
    'electron': 'GUI apps require an X11/Wayland server and suitable graphics support.',
    'binwalk': 'Extraction helpers can require extra programs/privileges; plain signature analysis is less restricted.',
}


def tool_capability(name):
    """Expose known rootless PRoot limitations without claiming device testing."""
    if name in PROOT_LIMITATIONS:
        return 'partial', PROOT_LIMITATIONS[name]
    return 'unverified', 'Android ARM64 PRoot functionality must be tested on device'


def installed_apt_package(name):
    """Check the actual package, not only a coincidentally named executable."""
    try:
        result = subprocess.run(
            ['dpkg-query', '--show', '--showformat=${Status}', '--', name],
            check=False, capture_output=True, text=True, timeout=15)
    except (OSError, subprocess.TimeoutExpired):
        return False
    return result.returncode == 0 and result.stdout.strip() == 'install ok installed'


def apt_package_candidate(name):
    """Distinguish an unavailable Ubuntu repository package from broken dpkg."""
    try:
        result = subprocess.run(
            ['apt-cache', 'policy', name], check=False,
            capture_output=True, text=True, timeout=15)
    except (OSError, subprocess.TimeoutExpired):
        return False
    return (result.returncode == 0 and
            any(line.strip().startswith('Candidate:') and
                line.strip().split(':', 1)[1].strip() != '(none)'
                for line in result.stdout.splitlines()))
# Only an RTools-managed fresh Ubuntu receives a new interactive login shell.
# Bash remains the bootstrap and noninteractive installation shell.
ZSH_RC = Path('/root/.zshrc')
ZSH_SELECTOR = Path('/etc/profile.d/rtools-shell-select.sh')
ZSH_SELECTOR_CONTENT = """# TERMAI_RETOOLS_MANAGED_V1
# Keep bash available for scripts and explicitly requested bash sessions.
case $- in *i*) ;; *) return 0 ;; esac
[ -n "${BASH_VERSION:-}" ] || return 0
[ "${RTOOLS_SHELL:-zsh}" = zsh ] || return 0
[ "${RTOOLS_ZSH_ACTIVATED:-0}" = 0 ] || return 0
[ -x /usr/bin/zsh ] || return 0
export RTOOLS_ZSH_ACTIVATED=1
export SHELL=/usr/bin/zsh
exec /usr/bin/zsh -l
"""
ZSH_RC_CONTENT = """# TERMAI_RETOOLS_MANAGED_V1
# Managed default profile for freshly installed Ubuntu. Existing user files are kept.
export SHELL=/usr/bin/zsh
HISTFILE=${ZDOTDIR:-$HOME}/.zsh_history
HISTSIZE=20000
SAVEHIST=10000
setopt HIST_IGNORE_DUPS HIST_IGNORE_SPACE APPEND_HISTORY AUTO_CD
autoload -Uz compinit vcs_info
compinit -i
zstyle ':vcs_info:git:*' formats '%F{yellow}[%b]%f'
precmd() { vcs_info }
bindkey -e
# Apt-installed optional enhancements, if present. Load highlighting last.
[[ -r /usr/share/zsh-autosuggestions/zsh-autosuggestions.zsh ]] && source /usr/share/zsh-autosuggestions/zsh-autosuggestions.zsh
if [[ ${RTOOLS_COLOR:-1} == 0 ]]; then
  PROMPT='%n@rtools:%~ %# '
else
  setopt PROMPT_SUBST
  PROMPT=$'%F{red}╭─%f%F{cyan}%n@rtools%f %F{blue}%~%f ${vcs_info_msg_0_}\n%F{red}╰─%f%F{red}❯%f '
fi
[[ -r /usr/share/zsh-syntax-highlighting/zsh-syntax-highlighting.zsh ]] && source /usr/share/zsh-syntax-highlighting/zsh-syntax-highlighting.zsh
[[ -r /etc/profile.d/rtools-welcome.sh ]] && source /etc/profile.d/rtools-welcome.sh
"""

AGENT_ROLES = {
    'reverse-engineer': 'Analyze authorized APK, DEX, ELF and binaries with Ghidra, REA, JADX and radare2.',
    'security-auditor': 'Review code and configurations for exploitable weaknesses with evidence.',
    'android-analyst': 'Analyze Android APKs, manifests, DEX, smali and ADB-connected authorized devices.',
    'web-security': 'Review web application security; use ffuf, Nuclei and sqlmap only within explicitly authorized scopes.',
    'firmware-analyst': 'Analyze firmware, Binwalk, SquashFS, U-Boot, UBI and device trees.',
    'digital-forensics': 'Preserve and inspect copies of digital evidence and filesystem images.',
    'network-analyst': 'Analyze PCAP, DNS and permitted network traffic; know PRoot limitations.',
    'research-analyst': 'Research documentation with Context7 and Fetch and report source provenance.',
    'software-engineer': 'Implement, test, review and build software with reproducible commands.',
}
# Model IDs below come from provider-published documentation. Other models
# must be discovered after the user connects credentials; never invent IDs.
VERIFIED_MODELS = {
    'apinex': ('claude-sonnet-5.5', 'deepseek-v4-flash', 'glm-5.3-flash'),
    'coarena': ('claude-sonnet-5-5', 'deepseek-v4-1-flash-1017', 'gpt-6-1-sol'),
    'wusrouter': ('claude-opus-5-5', 'claude-haiku-5-5'),
    'dahl': ('MiniMaxAI/MiniMax-M2.7', 'deepseek-ai/DeepSeek-V4-Flash-0731', 'zai-org/GLM-5.3-Flash'),
}

CUSTOM_PROVIDERS = {
    'apinex': ('APInex', 'https://api.apinex.bond/v1', 'APINEX_API_KEY'),
    'coarena': ('Coarena', 'https://coarena.ai/api/v1', 'COARENA_API_KEY'),
    'wusrouter': ('WusRouter', 'https://wusrouter.com/v1', 'WUSROUTER_API_KEY'),
    'dahl': ('Dahl Inference', 'https://inference.dahl.global/v1', 'DAHL_API_KEY'),
}

# OpenCode V2 connects the seven configured MCP servers on startup.
# Context-mode is an in-process plugin, not an eighth child process.
# Tools and MCP are routed by job, not blindly called in every interaction.
# Referenced names are actual identifiers from the managed tool catalog.
AGENT_TOOLS = {
    'orchestrator': ('rtools', 'opencode', 'jq', 'git'),
    'reverse-engineer': ('ghidra', 'jadx', 'apktool', 'radare2', 'binutils', 'file', 'hexedit', 'rea'),
    'security-auditor': ('yara', 'exiftool', 'sqlite', 'ripgrep', 'git', 'nuclei'),
    'android-analyst': ('adb', 'aapt', 'apksigner', 'zipalign', 'apktool', 'jadx'),
    'web-security': ('ffuf', 'gobuster', 'sqlmap', 'whatweb', 'httpx', 'subfinder', 'katana', 'nuclei'),
    'firmware-analyst': ('binwalk', 'squashfs-tools', 'device-tree-compiler', 'u-boot-tools', 'ubi_reader'),
    'digital-forensics': ('sleuthkit', 'foremost', 'hashdeep', 'testdisk', 'yara'),
    'network-analyst': ('nmap', 'tshark', 'dnsutils', 'netcat'),
    'research-analyst': ('curl', 'jq', 'ripgrep', 'git'),
    'software-engineer': ('python-venv', 'build-tools', 'git', 'curl', 'jq', 'backup-crypto', 'electron', 'kuna'),
}
AGENT_MCPS = {
    'orchestrator': ('context7', 'rea', 'filesystem', 'memory', 'sequential-thinking', 'fetch', 'git'),
    'reverse-engineer': ('rea', 'filesystem'),
    'security-auditor': ('filesystem', 'git', 'sequential-thinking'),
    'android-analyst': ('rea', 'filesystem'),
    'web-security': ('fetch', 'context7', 'sequential-thinking'),
    'firmware-analyst': ('filesystem', 'rea'),
    'digital-forensics': ('filesystem', 'memory'),
    'network-analyst': ('filesystem', 'fetch'),
    'research-analyst': ('context7', 'fetch', 'memory'),
    'software-engineer': ('git', 'filesystem', 'context7', 'sequential-thinking'),
}


def global_agents_document(base):
    """Whole-machine OpenCode instructions, including every managed tool."""
    if set(AGENT_TOOLS) != {'orchestrator', *AGENT_ROLES}:
        raise ValueError('Global routing lacks one of the ten agents')
    if set(AGENT_MCPS) != set(AGENT_TOOLS):
        raise ValueError('MCP routing lacks a specialist')
    # Do not silently omit additions to the published 49-component registry.
    # Lightweight unit-test adapters do not expose the wrapper's TOOLS tuple.
    # On Android/CI the full registry is always supplied by retools.py.
    catalog = list(getattr(base, 'TOOLS', ()) or (
        'terminal-shell', 'apktool', 'adb', 'apksigner', 'opencode', 'rea',
        'jadx', 'nuclei', 'kuna', 'electron', 'ghidra',
        *CANDIDATES, *GO_TOOLS, *OTHER_TOOLS, 'mcp', 'global-config',
    ))
    lines = [
        '<!-- ' + SIGNATURE + ' -->',
        '# Global RTools AGENTS.md — all OpenCode workspaces',
        'These rules apply in every Ubuntu directory through ~/.config/opencode/AGENTS.md.',
        'Check local project AGENTS.md for extra requirements; preserve user data and originals.',
        '', '## Evidence, authorization and limits',
        'Verify tool availability, versions, output and dependencies before claiming success.',
        'Authorization: only assess devices, apps, networks and endpoints within user-approved scope.',
        'Limits: Android PRoot has no guaranteed kernel privileges, raw sockets, working GUI or OAuth.',
        'Never forge an MCP response, test result, successful install, evidence or model connection.',
        'Ask before destructive operations, replacing user data, external active scanning or exfiltration.',
        'Do not place tokens, API keys, cookies or private user data into logs or reports.',
        'Do not conflate local MCP registration with a live authenticated connection.',
        'Use rtools doctor and rtools status to distinguish ready, partial and unverified components.',
        '', '## Agent routing — 10 global agents',
    ]
    for role in AGENT_TOOLS:
        responsibility = ('Delegate, coordinate and review independent verification.' if role == 'orchestrator'
                          else AGENT_ROLES[role])
        lines.extend([f'### {role}', responsibility,
            'Use tools: ' + ', '.join(AGENT_TOOLS[role]) + '.',
            'Prefer MCP: ' + ', '.join(AGENT_MCPS[role]) + ' (only when connected).', ''])
    lines.extend(['## MCP and plugin routing — seven servers plus Context-mode',
        '### context7', 'Current library and framework documentation, with source and version checking.',
        '### rea', 'Reverse engineering tool orchestration; confirm the installed REA backend.',
        '### filesystem', 'Read and write permitted local files; safeguard original evidence.',
        '### memory', 'Persist non-secret task context locally, never private credentials.',
        '### sequential-thinking', 'Multi-step investigation; validate independent conclusions.',
        '### fetch', 'Retrieve explicitly allowed URLs; mark network failures clearly.',
        '### git', 'Inspect local Git history and working tree; do not push without permission.',
        '### context-mode', 'In-process plugin for scoped context management, not an MCP server.',
        '', '## RTools managed tool catalog — ' + str(len(catalog)) + ' components',
        'These are available only when rtools doctor verifies them. Do not assume PRoot compatibility.',
    ])
    lines.extend('- `' + item + '`' for item in catalog)
    lines.extend(['', '## Workflow',
        '1. Orchestrator defines the allowed scope, requested output and acceptance checks.',
        '2. Delegate by specialist and give each subagent only necessary tools/MCP.',
        '3. Distinguish static configuration, executable presence, local runtime and remote authentication.',
        '4. Validate the final output and report gaps; never report partial as complete.', ''])
    return '\n'.join(lines)


MCP_SERVER_NAMES = ('context7', 'rea', 'filesystem', 'memory',
                    'sequential-thinking', 'fetch', 'git')
CONTEXT_MODE_PLUGIN = 'context-mode@latest'
CATALOG_PROVIDERS = ('openai', 'anthropic', 'google', 'deepseek', 'xai',
                     'mistral', 'groq', 'openrouter', 'github-copilot')
# Existing locally hosted services require a reachable endpoint and the real
# model ID from that running service; do not invent either during installation.
LOCAL_SERVICES = ('ollama', 'lmstudio', 'vllm')
MODEL_REFERENCE = re.compile(r'^[a-zA-Z0-9][a-zA-Z0-9_.-]*/[a-zA-Z0-9][a-zA-Z0-9_./:-]*$')


def mcp_runtime_files(base):
    """Return the actual local files used by the global MCP configuration."""
    npm = base.NPM / 'lib/node_modules/@modelcontextprotocol'
    return {
        'node': base.PREFIX / 'node/bin/node',
        'rea': base.NPM / 'bin/rea',
        'filesystem': npm / 'server-filesystem/dist/index.js',
        'memory': npm / 'server-memory/dist/index.js',
        'sequential-thinking': npm / 'server-sequential-thinking/dist/index.js',
        'fetch': base.PREFIX / 'mcp-venv/bin/mcp-server-fetch',
        'git': base.PREFIX / 'mcp-venv/bin/mcp-server-git',
        'context-mode': base.NPM / 'bin/context-mode',
    }


def missing_mcp_entrypoints(base):
    return [name for name, path in mcp_runtime_files(base).items()
            if not path.is_file() or
            (name not in ('filesystem', 'memory', 'sequential-thinking')
             and not os.access(path, os.X_OK))]


def managed_document_is_untouched(path):
    """Permit RTools-managed changes while preserving manual user edits."""
    if not path.is_file() or path.is_symlink():
        return False
    sig = path.with_name('.' + path.name + '.rtools-sha256')
    return (sig.is_file() and not sig.is_symlink() and
            hashlib.sha256(path.read_bytes()).hexdigest() == sig.read_text().strip())


def model_reference_is_valid(value):
    return (isinstance(value, str) and len(value) <= 256 and
            bool(MODEL_REFERENCE.fullmatch(value)))


def global_config_is_ready(base):
    """Validate names, server commands and agent modes, not just file count."""
    try:
        if GLOBAL_CONFIG.is_symlink():
            return False
        doc = json.loads(GLOBAL_CONFIG.read_text(encoding='utf-8'))
        if not isinstance(doc, dict) or doc.get('default_agent') != 'orchestrator':
            return False
        if (not isinstance(doc.get('plugins'), list) or
                CONTEXT_MODE_PLUGIN not in doc['plugins']):
            return False
        servers = doc.get('mcp', {}).get('servers', {})
        # User-added servers are allowed; every RTools integration is required.
        if not set(MCP_SERVER_NAMES).issubset(servers):
            return False
        providers = doc.get('providers', {})
        if not isinstance(providers, dict) or set(CUSTOM_PROVIDERS) - set(providers):
            return False
        for ident, (_, url, key) in CUSTOM_PROVIDERS.items():
            provider = providers[ident]
            if (provider.get('settings', {}).get('baseURL') != url or
                provider.get('package') != '@opencode/ai/providers/openai-compatible' or
                key not in provider.get('env', []) or
                'apiKey' in provider.get('settings', {})):
                return False
        required_permissions = {'read', 'shell', 'edit', 'external_directory', 'subagent'}
        if not isinstance(doc.get('permissions'), list):
            return False
        # Rules are ordered: a later user-added deny supersedes an earlier allow.
        for action in required_permissions:
            applicable = [rule.get('effect') for rule in doc['permissions']
                          if isinstance(rule, dict) and
                          rule.get('action') in (action, '*') and
                          rule.get('resource') == '*']
            if not applicable or applicable[-1] != 'allow':
                return False
        files = mcp_runtime_files(base)
        for name in MCP_SERVER_NAMES:
            server = servers[name]
            if server.get('disabled', False):
                return False
            if name == 'context7':
                if (server.get('type') != 'remote' or
                    server.get('url') != 'https://mcp.context7.com/mcp'):
                    return False
            elif server.get('type') != 'local':
                return False
        # For local servers verify the command points to our actual installed
        # runtime. Prevent a different executable from falsely passing doctor.
        for name in ('rea', 'fetch', 'git'):
            expected_command = [str(files[name]), 'mcp'] if name == 'rea' else [str(files[name])]
            if servers[name].get('command') != expected_command:
                return False
        for name in ('filesystem', 'memory', 'sequential-thinking'):
            if servers[name].get('command', [])[:2] != [str(files['node']), str(files[name])]:
                return False
        if servers['filesystem'].get('command', [])[2:] != ['/']:
            return False
        if missing_mcp_entrypoints(base):
            return False
        instructions = GLOBAL_CONFIG.parent / 'AGENTS.md'
        if not instructions.is_file() or instructions.is_symlink():
            return False
        overview = instructions.read_text(encoding='utf-8')
        # A marker alone is not proof of routing or complete MCP coverage.
        if (SIGNATURE not in overview or
            not all(f'### {role}' in overview for role in ('orchestrator', *AGENT_ROLES)) or
            not all(f'### {name}' in overview for name in (*MCP_SERVER_NAMES, 'context-mode')) or
            not all(f'`{name}`' in overview for name in getattr(base, 'TOOLS', (
                'terminal-shell', 'apktool', 'adb', 'apksigner', 'opencode', 'rea',
                'jadx', 'nuclei', 'kuna', 'electron', 'ghidra',
                *CANDIDATES, *GO_TOOLS, *OTHER_TOOLS, 'mcp', 'global-config',
            ))) or
            'Authorization:' not in overview or 'Verify tool' not in overview):
            return False
        agent_dir = GLOBAL_CONFIG.parent / 'agents'
        agents = {'orchestrator', *AGENT_ROLES}
        if not all((agent_dir / (role + '.md')).is_file() and
                   not (agent_dir / (role + '.md')).is_symlink() for role in agents):
            return False
        if 'mode: primary' not in (agent_dir / 'orchestrator.md').read_text(encoding='utf-8'):
            return False
        return all('mode: subagent' in (agent_dir / (role + '.md')).read_text(encoding='utf-8')
                   for role in AGENT_ROLES)
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        return False


def timestamp():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')


def redact(message):
    s = str(message)
    s = re.sub(r'(?i)(authorization\s*:\s*bearer\s+)[^\s]+', r'\1[REDACTED]', s)
    s = re.sub(r'(?i)((?:api[_-]?key|token|password|secret)\s*[=:]\s*)[^\s,;]+', r'\1[REDACTED]', s)
    s = re.sub(r'(?i)([?&](?:api_key|access_token|token|key)=)[^&\s]+', r'\1[REDACTED]', s)
    s = re.sub(r'\b(?:sk-proj-|sk-ant-|sk-)[A-Za-z0-9_-]{8,}\b', '[REDACTED]', s)
    return s


def resource_details():
    """Small diagnostic snapshot. Never store process command lines or env secrets."""
    details = [f'pid={os.getpid()}']
    try:
        rss = next((line.split(':', 1)[1].strip() for line in
                    Path('/proc/self/status').read_text(encoding='utf-8').splitlines()
                    if line.startswith('VmRSS:')), '')
        if rss: details.append('rss=' + rss)
    except OSError:
        pass
    try:
        available = next((line.split(':', 1)[1].strip() for line in
                          Path('/proc/meminfo').read_text(encoding='utf-8').splitlines()
                          if line.startswith('MemAvailable:')), '')
        if available: details.append('mem_available=' + available)
    except OSError:
        pass
    try:
        details.append('disk_free=' + str(shutil.disk_usage(STATE_DIR.parent if STATE_DIR.parent.exists()
                                                             else Path('/')).free))
    except OSError:
        pass
    return ','.join(details)


def log_event(kind, tool, detail=''):
    if LOG_DIR.is_symlink():
        raise RuntimeError('Unsafe symlinked log directory')
    LOG_DIR.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(LOG_DIR, 0o700)
    line = f'{timestamp()} [{kind}] {tool} {redact(detail)} ({resource_details()})\n'
    logfile = LOG_DIR / 'events.log'
    if logfile.is_symlink(): raise RuntimeError('Unsafe symlinked log file')
    with logfile.open('a', encoding='utf-8') as out:
        os.chmod(logfile, 0o600)
        out.write(line)
    rotate_logs()


def rotate_logs(days=30, total_limit=500 * 1024 * 1024):
    if not LOG_DIR.exists(): return
    files = [p for p in LOG_DIR.iterdir() if p.is_file() and not p.is_symlink()]
    cutoff = time.time() - days * 86400
    for p in files:
        if p.stat().st_mtime < cutoff: p.unlink()
    files = sorted((p for p in files if p.exists()), key=lambda p:p.stat().st_mtime)
    total = sum(p.stat().st_size for p in files)
    for p in files:
        if total <= total_limit: break
        if p.name == 'events.log':
            # Keep recent state events but truncate the oldest region.
            with p.open('rb') as src:
                src.seek(max(0, p.stat().st_size - min(total_limit // 2, 32 * 1024 * 1024)))
                tail = src.read()
            p.write_bytes(tail)
            total = sum(q.stat().st_size for q in files if q.exists())
            continue
        total -= p.stat().st_size
        p.unlink()


def state_path(): return STATE_DIR / 'state.json'


def load_state():
    p = state_path()
    if not p.is_file(): return {'schema': 2, 'tools': {}, 'first_run_complete': False}
    data = json.loads(p.read_text(encoding='utf-8'))
    if data.get('schema') != 2 or not isinstance(data.get('tools'), dict):
        raise RuntimeError('Unrecognized managed state; refuse to overwrite')
    return data


def save_state(data):
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    if state_path().is_symlink(): raise RuntimeError('Unsafe state symlink')
    fd, path = tempfile.mkstemp(dir=STATE_DIR, prefix='.state-', suffix='.tmp')
    try:
        with os.fdopen(fd, 'w') as out:
            json.dump(data, out, indent=2, sort_keys=True)
            out.flush(); os.fsync(out.fileno())
        os.chmod(path, 0o600)
        os.replace(path, state_path())
    finally:
        if os.path.exists(path): os.unlink(path)


def _select_api():
    """State access for rtools_select. Late-bound so tests can patch this module."""
    import types
    return types.SimpleNamespace(load_state=load_state, save_state=save_state,
                                 exclusive=exclusive, timestamp=timestamp)


def selected_tools(base):
    """Saved tool selection in installer order, or None when everything is wanted."""
    try:
        import rtools_select
    except ImportError:
        return None
    selection = rtools_select.load(_select_api())
    if selection is None:
        return None
    return rtools_select.order(selection['tools'], list(base.TOOLS)) or None


def active_tools(base):
    """Components RTools must keep installed and healthy (selection, else every tool)."""
    chosen = selected_tools(base)
    return chosen if chosen is not None else list(base.TOOLS)


def prepare_install(base, chosen):
    """Resolve @groups, run the first-run chooser, extend an existing selection."""
    try:
        import rtools_select
    except ImportError:
        return chosen
    try:
        return rtools_select.prepare(base, _select_api(), chosen)
    except ValueError as error:
        raise base.InstallError(str(error)) from error


def select_command(base, args):
    try:
        import rtools_select
    except ImportError:
        raise base.InstallError('Tool selection module is missing; reinstall the app update')
    try:
        return rtools_select.command(base, _select_api(), args,
                                     install=lambda: run_install(base, ['all']))
    except ValueError as error:
        raise base.InstallError(str(error)) from error


def managed_guest():
    return Path('/var/lib/rtools/rtools-first-run').is_file() or (
        os.environ.get('TERMAI_TEST_MANAGED') == '1' and os.environ.get('TERMAI_STATE_DIR'))


@contextlib.contextmanager
def exclusive():
    if STATE_DIR.is_symlink():
        raise RuntimeError('Refusing symlinked RTools state directory')
    STATE_DIR.mkdir(parents=True, exist_ok=True, mode=0o700)
    flags = os.O_RDWR | os.O_CREAT | getattr(os, 'O_NOFOLLOW', 0)
    fd = os.open(STATE_DIR / '.lock', flags, 0o600)
    with os.fdopen(fd, 'a+') as lock:
        os.fchmod(lock.fileno(), 0o600)
        try:
            fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise RuntimeError('Another RTools installation/update is running; do not start a second writer') from error
        try:
            log_event('LOCK', 'manager', 'acquired nonblocking installer lock')
            yield
        finally:
            fcntl.flock(lock.fileno(), fcntl.LOCK_UN)
            log_event('LOCK', 'manager', 'released installer lock')


def install_terminal_shell(base, *, install_optional_addons=False):
    """Install Zsh without optional APT work on the initial Ubuntu boot.

    Optional prompt enhancements may be installed during an explicit, idle
    system update. Bash remains the entrypoint for scripts and recovery.
    Never change /etc/passwd, /bin/sh, existing profile content, or user history.
    """
    base.pkg_install('zsh')
    if not shutil.which('zsh'):
        raise base.InstallError('Zsh executable not found after APT install')
    # Avoid adding more APT operations to the fragile initial Ubuntu bootstrap.
    # The theme sources optional distro plugins only if a user already has them.
    # Full syntax highlighting/autosuggestions are a separately verified Stage 3 enhancement.
    _owned_write(ZSH_RC, ZSH_RC_CONTENT)
    # Login profiles must be readable by every Ubuntu shell, not root-only.
    _owned_write(ZSH_SELECTOR, ZSH_SELECTOR_CONTENT, mode=0o644)
    # These packages exist on Ubuntu 24.04 (universe), but not every PRoot
    # image has universe enabled. Never add optional APT work to first boot;
    # updates may add them after the system-package idle guard passes.
    if not install_optional_addons:
        return
    for addon in ('zsh-autosuggestions', 'zsh-syntax-highlighting'):
        if installed_apt_package(addon):
            continue
        if not apt_package_candidate(addon):
            base.log('[OPTIONAL] ' + addon + ': enable Ubuntu universe to install enhancements')
            continue
        try:
            base.pkg_install(addon)
        except base.InstallError as error:
            # Broken dpkg is a shared failure: do not start another APT step.
            if isinstance(error, getattr(base, 'AptUnavailable', ())):
                raise
            base.log('[OPTIONAL] ' + addon + ': ' + redact(error))


def check_component(name, base):
    if name == 'apksigner':
        jar = base.PREFIX / 'apksigner/apksigner.jar'
        binary = base.PREFIX / 'bin/apksigner'
        if (not jar.is_file() or jar.is_symlink() or not binary.is_file()
                or binary.is_symlink() or not os.access(binary, os.X_OK)):
            return False
        try:
            if 'com.android.apksigner.ApkSignerTool' not in binary.read_text(encoding='utf-8'):
                return False
            # A JAR existing on disk is not proof that Java or its classes run.
            probe = subprocess.run([str(binary), '--version'], check=False,
                                   capture_output=True, timeout=20)
            return probe.returncode == 0
        except (OSError, ValueError, UnicodeError, subprocess.TimeoutExpired):
            return False
    if name == 'terminal-shell':
        return (shutil.which('zsh') is not None and
                ZSH_RC.is_file() and not ZSH_RC.is_symlink() and
                ZSH_SELECTOR.is_file() and not ZSH_SELECTOR.is_symlink() and
                ZSH_RC.read_text(encoding='utf-8') == ZSH_RC_CONTENT and
                ZSH_SELECTOR.read_text(encoding='utf-8') == ZSH_SELECTOR_CONTENT)
    if name == 'opencode':
        return base.opencode_v2_version() is not None
    if name == 'mcp':
        return not missing_mcp_entrypoints(base)
    if name == 'global-config':
        return global_config_is_ready(base)
    if name in CANDIDATES:
        package, binary = CANDIDATES[name]
        return installed_apt_package(package) and shutil.which(binary) is not None
    if name == 'apktool':
        return installed_apt_package('apktool') and shutil.which('apktool') is not None
    if name == 'adb':
        return installed_apt_package('adb') and shutil.which('adb') is not None
    if name == 'ghidra':
        target = base.PREFIX / 'ghidra'
        return ((target / 'ghidraRun').is_file() and
                base.native_ghidra(target))  # No false-ready without ARM64 decompiler.
    if name == 'jadx':
        return ((base.PREFIX / 'jadx/bin/jadx').is_file() and
                base._valid_jadx_bridge(base.PREFIX / 'jadx-mcp' / base.JADX_MCP_FILE))
    if name in GO_TOOLS:
        exe = base.PREFIX / 'go-tools/bin' / name
        return exe.is_file() and os.access(exe, os.X_OK)
    if name == 'ubi_reader':
        return (base.PREFIX / 'firmware-venv/bin/ubireader_display_info').is_file()
    markers = {
        'rea': base.NPM / 'bin/rea',
        'ghidra': base.PREFIX / 'ghidra/ghidraRun',
        'jadx': base.PREFIX / 'jadx/bin/jadx',
        'kuna': base.PREFIX / 'kuna/bin/kuna',
        'electron': base.NPM / 'bin/electron',
        'nuclei': base.PREFIX / 'nuclei/bin/nuclei',
    }
    return markers.get(name, Path('/nonexistent-rtools-tool')).exists()


def install_go(base):
    target = base.PREFIX / 'go/bin/go'
    if target.exists(): return target
    releases = base.get_json('https://go.dev/dl/?mode=json')
    for release in releases:
        for file in release.get('files', []):
            if file.get('os') == 'linux' and file.get('arch') == 'arm64' and file.get('kind') == 'archive':
                name = file['filename']; digest = file['sha256']
                archive = base.download_cached('https://go.dev/dl/' + name, name, digest)
                with tempfile.TemporaryDirectory(dir=base.PREFIX) as temp:
                    directory = Path(temp)
                    base.tar_safe(archive, directory)
                    base.atomic_dir(directory / 'go', base.PREFIX / 'go')
                return target
    raise base.InstallError('No verifiable official Go Linux ARM64 archive')


def _file_digest(path):
    digest = hashlib.sha256()
    with path.open('rb') as src:
        for chunk in iter(lambda: src.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def _go_journal_path(name):
    """Private, per-component write-ahead journal for an atomic Go binary swap.

    Parallel workers may write different journals but never modify state.json.
    It is committed *before* os.replace so a process kill after replacement
    cannot make the old and new executable indistinguishable.
    """
    if name not in GO_TOOLS:
        raise ValueError('Not a managed Go tool: ' + name)
    return STATE_DIR / 'go-updates' / (name + '.json')


def _save_go_journal(name, content):
    path = _go_journal_path(name)
    if STATE_DIR.is_symlink() or path.parent.is_symlink() or path.is_symlink():
        raise RollbackConflict('Unsafe Go update journal path')
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if path.exists():
        raise RollbackConflict('Unresolved previous Go update: ' + name)
    fd, temporary = tempfile.mkstemp(prefix='.' + name + '-', dir=path.parent)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as out:
            os.fchmod(out.fileno(), 0o600)
            json.dump(content, out, sort_keys=True)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _read_go_journal(name):
    path = _go_journal_path(name)
    if path.parent.is_symlink() or path.is_symlink():
        raise RollbackConflict('Go update journal was replaced by a symlink')
    if not path.exists():
        return None
    record = json.loads(path.read_text(encoding='utf-8'))
    if not isinstance(record, dict) or record.get('schema') != 1 or record.get('name') != name:
        raise RollbackConflict('Malformed Go update journal: ' + name)
    return record


def _clear_go_journal(name):
    path = _go_journal_path(name)
    if path.is_symlink():
        raise RollbackConflict('Refusing symlinked Go update journal')
    path.unlink(missing_ok=True)


def _recover_go_update(name, base):
    """Classify an interrupted swap by hashes; never guess from PATH alone.

    Return (state record, safe_to_remove_journal). On any unexpected content,
    retain the live binary and request an explicit user choice instead.
    """
    journal = _read_go_journal(name)
    if journal is None:
        return ({'status': 'deferred', 'operation': 'update',
                 'previously_managed': True, 'at': timestamp(),
                 'reason': 'Interrupted before a verifiable Go swap; check version before retry'}, False)

    target = base.PREFIX / 'go-tools/bin' / name
    backup = Path(journal.get('backup', ''))
    expected_backup_dir = (STATE_DIR / 'rollback-go').resolve()
    old_digest = journal.get('old_sha256')
    new_digest = journal.get('new_sha256')

    def conflict(reason):
        return ({'status': 'conflict', 'operation': 'update',
                 'previously_managed': True, 'at': timestamp(),
                 'snapshot': str(backup), 'reason': reason}, False)

    if (journal.get('target') != str(target) or
            not isinstance(old_digest, str) or not isinstance(new_digest, str) or
            not re.fullmatch(r'[0-9a-f]{64}', old_digest) or
            not re.fullmatch(r'[0-9a-f]{64}', new_digest) or
            backup.is_symlink() or backup.parent.resolve() != expected_backup_dir or
            not backup.is_file() or _file_digest(backup) != old_digest):
        return conflict('Go rollback snapshot missing or journal identity mismatch')
    if target.is_symlink() or not target.is_file():
        return conflict('Managed Go executable missing or replaced by a special file')
    current = _file_digest(target)
    if current == old_digest:
        return ({'status': 'deferred', 'operation': 'update',
                 'previously_managed': True, 'at': timestamp(),
                 'reason': 'Interrupted Go update; previous executable preserved',
                 'snapshot': str(backup), 'sha256': old_digest}, True)
    if current != new_digest:
        return conflict('Go executable modified after update began; manual resolution required')
    if verify_interrupted_component(name, base):
        if target.is_symlink() or _file_digest(target) != new_digest:
            return conflict('Go executable changed during recovery smoke test')
        return ({'status': 'ready', 'verified_at': timestamp(),
                 'recovered_from': 'interrupted-go-update',
                 'snapshot': str(backup)}, True)
    if _busy(name):
        return ({'status': 'deferred', 'operation': 'update',
                 'previously_managed': True, 'at': timestamp(),
                 'reason': 'Unverified updated Go executable still in use',
                 'snapshot': str(backup)}, False)
    if _file_digest(target) != new_digest:
        return conflict('Go executable changed during rollback validation')
    failed = backup.with_name(backup.name + '.failed')
    if failed.exists() or failed.is_symlink():
        return conflict('Failed Go executable already preserved; manual recovery required')
    shutil.copy2(target, failed, follow_symlinks=False)
    staged = target.with_name('.rtools-restore-' + name + '-' + str(time.time_ns()))
    try:
        shutil.copy2(backup, staged, follow_symlinks=False)
        if target.is_symlink() or _file_digest(target) != new_digest:
            return conflict('Go executable changed before automatic rollback')
        os.replace(staged, target)
    finally:
        staged.unlink(missing_ok=True)
    log_event('ROLLBACK', name, 'Interrupted Go swap restored verified previous binary')
    return ({'status': 'deferred', 'operation': 'update',
             'previously_managed': True, 'at': timestamp(),
             'reason': 'Broken new Go binary rolled back after process interruption',
             'snapshot': str(backup), 'sha256': old_digest}, True)


def _verify_full_prebuilt_go(name, base):
    """Validate host-crossbuilt binary in the *actual* ARM64 guest.

    This path is gated by a CI-only environment switch. It neither trusts
    existing user files nor changes the normal LITE/updates Go installer.
    """
    target = base.PREFIX / 'go-tools/bin' / name
    manifest = base.PREFIX / 'go-tools/ci-manifest.json'
    if (manifest.is_symlink() or not manifest.is_file() or
            target.is_symlink() or not target.is_file() or not os.access(target, os.X_OK)):
        raise base.InstallError('FULL cross-built Go binary/manifest missing: ' + name)
    try:
        details = json.loads(manifest.read_text(encoding='utf-8'))
        record = details['files'][name]
    except (OSError, ValueError, TypeError, KeyError) as exc:
        raise base.InstallError('FULL Go manifest is missing/invalid for ' + name) from exc
    expected = record.get('sha256')
    if (details.get('format') != 'rtools-go-cross-v1' or
            details.get('architecture') != 'arm64' or
            record.get('source') != GO_TOOLS[name] or
            not isinstance(expected, str) or not re.fullmatch(r'[a-f0-9]{64}', expected) or
            _file_digest(target) != expected):
        raise base.InstallError('FULL Go source or checksum mismatch: ' + name)
    with target.open('rb') as binary:
        header = binary.read(20)
    if (header[:4] != b'\x7fELF' or len(header) != 20 or
            int.from_bytes(header[18:20], 'little') != 183):
        raise base.InstallError('FULL Go binary is not AArch64 ELF: ' + name)
    probe = RECOVERY_PROBES.get(name)
    if not probe:
        raise base.InstallError('FULL Go binary lacks a safe runtime probe: ' + name)
    try:
        result = subprocess.run([str(target), *probe[1:]], check=False,
                                capture_output=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise base.InstallError('FULL Go runtime probe timed out/failed: ' + name) from exc
    if result.returncode:
        raise base.InstallError('FULL Go runtime probe returned nonzero: ' + name)
    base.log('[FULL] Cross-compiled ARM64 Go binary checked in guest: ' + name)


def _install_go_binary(name, base):
    """Build in a private directory; atomically replace only the owned binary.

    Never let go install overwrite a running binary or an executable which a
    user/process changed after the update began. Old binaries are retained for
    recovery rather than deleted automatically.
    """
    if os.environ.get('RTOOLS_FULL_CI_GO') == '1':
        _verify_full_prebuilt_go(name, base)
        return
    go = install_go(base)
    bin_dir = base.PREFIX / 'go-tools/bin'
    bin_dir.mkdir(parents=True, exist_ok=True)
    target = bin_dir / name
    if target.is_symlink() or (target.exists() and not target.is_file()):
        raise base.InstallError('Unmanaged executable path; refusing replacement: ' + name)
    previous_digest = _file_digest(target) if target.is_file() else None
    backup = None
    with tempfile.TemporaryDirectory(dir=bin_dir, prefix='.rtools-stage-') as temp:
        staging = Path(temp)
        env = os.environ.copy()
        env['GOBIN'] = str(staging)
        env['GOPATH'] = str(base.PREFIX / 'go-work')
        env['PATH'] = str(go.parent) + os.pathsep + env.get('PATH', '')
        base.run([go, 'install', GO_TOOLS[name]], env=env)
        candidate = staging / name
        if candidate.is_symlink() or not candidate.is_file() or not os.access(candidate, os.X_OK):
            raise base.InstallError(name + ': Go compiler did not produce an executable')
        if _busy(name):
            raise base.InstallError(name + ': process started during compilation; update postponed')
        if (target.is_symlink() or
                (previous_digest is None and target.exists()) or
                (previous_digest is not None and
                 (not target.is_file() or _file_digest(target) != previous_digest))):
            raise RollbackConflict(name + ': binary modified during update; preserving both versions')
        if previous_digest is not None:
            backup_root = STATE_DIR / 'rollback-go'
            if backup_root.is_symlink():
                raise base.InstallError('Refusing symlinked Go rollback directory')
            backup_root.mkdir(parents=True, exist_ok=True, mode=0o700)
            backup = backup_root / (name + '-' + str(time.time_ns()))
            shutil.copy2(target, backup, follow_symlinks=False)
            os.chmod(backup, 0o600)
            if _file_digest(backup) != previous_digest:
                raise RollbackConflict(name + ': previous binary changed during snapshot')
            log_event('SNAPSHOT', name, 'Old managed binary preserved at ' + str(backup))
        installed_digest = _file_digest(candidate)
        record = load_state()['tools'].get(name, {})
        if (backup is not None and record.get('status') == 'installing' and
                record.get('operation') == 'update'):
            _save_go_journal(name, {'schema': 1, 'name': name,
                                    'target': str(target), 'backup': str(backup),
                                    'old_sha256': previous_digest,
                                    'new_sha256': installed_digest})
        os.replace(candidate, target)
    if not check_component(name, base):
        raise base.InstallError(name + ': executable missing after atomic installation')
    # The probe is a harmless version query. It catches binaries which exist
    # but cannot execute under Android PRoot/ARM64.
    command = RECOVERY_PROBES.get(name)
    if command:
        try:
            probe = subprocess.run([str(target), *command[1:]], check=False,
                                   capture_output=True, timeout=12)
            passed = probe.returncode == 0
        except (OSError, subprocess.TimeoutExpired):
            passed = False
        if not passed:
            if backup is not None:
                if target.is_symlink() or not target.is_file() or _file_digest(target) != installed_digest:
                    raise RollbackConflict(name + ': binary changed after install; manual rollback required')
                failed = backup.with_name(backup.name + '.failed')
                if not failed.exists() and target.is_file() and not target.is_symlink():
                    shutil.copy2(target, failed, follow_symlinks=False)
                staged_backup = bin_dir / ('.rtools-restore-' + name + '-' + str(time.time_ns()))
                shutil.copy2(backup, staged_backup, follow_symlinks=False)
                os.replace(staged_backup, target)
                log_event('ROLLBACK', name, 'Invalid new Go binary; previous executable restored')
            raise base.InstallError(name + ': update did not pass executable smoke test')


def install_extra(name, base):
    if name == 'apksigner':
        base.install_apksigner()
    elif name in CANDIDATES:
        base.pkg_install(CANDIDATES[name][0])
        if not check_component(name, base):
            raise base.InstallError(f'{name}: executable unavailable after APT install')
    elif name in GO_TOOLS:
        _install_go_binary(name, base)
    elif name == 'ubi_reader':
        base.pkg_install('python3-venv', 'python3-pip')
        venv = base.PREFIX / 'firmware-venv'
        if not (venv / 'bin/python').exists(): base.run(['python3', '-m', 'venv', str(venv)])
        base.run([venv / 'bin/python', '-m', 'pip', 'install', '--upgrade', 'ubi_reader'])
        if not check_component(name, base): raise base.InstallError('ubi_reader entrypoint missing')
    else: raise base.InstallError(f'Unsupported extra tool: {name}')


def _owned_write(path, contents, *, mode=0o600):
    """Update an app-managed file only if its old contents are unchanged."""
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.is_symlink() or (path.exists() and not path.is_file()) or path.parent.is_symlink():
        raise RuntimeError(f'Existing unusual path preserved: {path}')
    sig = path.with_name('.' + path.name + '.rtools-sha256')
    body = contents.encode('utf-8')
    digest = hashlib.sha256(body).hexdigest()
    if path.exists():
        if path.read_bytes() == body:
            if sig.is_file() and not sig.is_symlink() and sig.read_text().strip() == digest:
                os.chmod(path, mode)
            return
        if not sig.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != sig.read_text().strip():
            raise RuntimeError(f'User-modified file preserved: {path}')
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix='.rtools-')
    try:
        with os.fdopen(fd, 'wb') as out:
            out.write(body); out.flush(); os.fsync(out.fileno())
        os.chmod(tmp, mode)
        os.replace(tmp, path)
        sig.write_text(digest + '\n')
    finally:
        if os.path.exists(tmp): os.unlink(tmp)


def global_config(base):
    """Manage ~/.config/opencode only in newly provisioned guests; preserve user edits."""
    if not managed_guest():
        raise base.InstallError('Existing Ubuntu not managed; use manual migration in menu')
    verify_v2 = getattr(base, 'opencode_v2_version', None)
    if verify_v2 is not None and verify_v2() is None:
        raise base.InstallError('OpenCode V2 must be installed and executable before writing global config')
    # Keep MCP memory outside npm's replaceable node_modules tree.
    home = GLOBAL_CONFIG.parents[2]
    memory_dir = home / '.local/share/rtools/mcp'
    for path in (home / '.config', GLOBAL_CONFIG.parent,
                 home / '.local', home / '.local/share',
                 home / '.local/share/rtools', memory_dir):
        if path.is_symlink():
            raise base.InstallError('Unsafe global OpenCode/MCP directory symlink: ' + str(path))
    memory_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    settings = {
        '$schema': 'https://opencode.ai/config.json',
        'default_agent': 'orchestrator',
        'update': 'notify',  # RTools owns updates, not competing auto-updaters
        'plugins': [CONTEXT_MODE_PLUGIN],
        'permissions': [
            {'action': 'read', 'resource': '*', 'effect': 'allow'},
            {'action': 'shell', 'resource': '*', 'effect': 'allow'},
            {'action': 'edit', 'resource': '*', 'effect': 'allow'},
            {'action': 'external_directory', 'resource': '*', 'effect': 'allow'},
            {'action': 'subagent', 'resource': '*', 'effect': 'allow'},
        ],
        'providers': {
            ident: {
                'name': name, 'env': [key],
                'package': '@opencode/ai/providers/openai-compatible',
                'settings': {'baseURL': url},
                # Do not invent model IDs. The user connects credentials later.
                'models': {model: {'name': model} for model in VERIFIED_MODELS[ident]},
            }
            for ident, (name, url, key) in CUSTOM_PROVIDERS.items()
        },
        'mcp': {'servers': {
            'context7': {'type': 'remote', 'url': 'https://mcp.context7.com/mcp'},
            'rea': {'type': 'local', 'command': [str(base.NPM / 'bin/rea'), 'mcp'], 'timeout': 60000},
            'filesystem': {'type': 'local', 'command': [str(base.PREFIX / 'node/bin/node'), str(base.NPM / 'lib/node_modules/@modelcontextprotocol/server-filesystem/dist/index.js'), '/']},
            'memory': {'type': 'local', 'command': [str(base.PREFIX / 'node/bin/node'), str(base.NPM / 'lib/node_modules/@modelcontextprotocol/server-memory/dist/index.js')],
                       'environment': {'MEMORY_FILE_PATH': str(memory_dir / 'memory.jsonl')}},
            'sequential-thinking': {'type': 'local', 'command': [str(base.PREFIX / 'node/bin/node'), str(base.NPM / 'lib/node_modules/@modelcontextprotocol/server-sequential-thinking/dist/index.js')]},
            'fetch': {'type': 'local', 'command': [str(base.PREFIX / 'mcp-venv/bin/mcp-server-fetch')]},
            'git': {'type': 'local', 'command': [str(base.PREFIX / 'mcp-venv/bin/mcp-server-git')]},
        }},
    }
    # All local entrypoints must be present before advertising a ready config.
    # Network transport (Context7) and auth will be verified in OpenCode later.
    absent = missing_mcp_entrypoints(base)
    if absent:
        raise base.InstallError('Required MCP entrypoints missing: ' + ', '.join(absent))
    # Preserve an explicitly chosen default across installer-driven updates.
    # OpenCode /models changes a session only; see rtools model set.
    if managed_document_is_untouched(GLOBAL_CONFIG):
        previous = json.loads(GLOBAL_CONFIG.read_text(encoding='utf-8'))
        if model_reference_is_valid(previous.get('model')):
            settings['model'] = previous['model']
    _owned_write(GLOBAL_CONFIG, json.dumps(settings, indent=2, ensure_ascii=False) + '\n')
    agent_dir = GLOBAL_CONFIG.parent / 'agents'
    overview = global_agents_document(base)
    _owned_write(GLOBAL_CONFIG.parent / 'AGENTS.md', overview)
    content = ('---\ndescription: Distribute tasks to the best RTools specialist and verify the result\nmode: primary\n---\n'
               'You are RTools Orchestrator. Inspect task requirements, assign work to specialized subagents with the subagent tool, '
               'collect evidence, check correctness and provide a coherent answer. No unsolicited network scanning of third-party systems.\n')
    _owned_write(agent_dir / 'orchestrator.md', content + '\n<!-- '+SIGNATURE+' -->\n')
    for name, duty in AGENT_ROLES.items():
        prompt = ('---\n' +
                  'description: ' + duty + '\nmode: subagent\n---\n' +
                  duty + '\nUse installed tools and MCP only when present. Verify results with real evidence; '
                  'preserve originals. Security testing requires an authorized scope.\n<!-- '+SIGNATURE+' -->\n')
        _owned_write(agent_dir / (name+'.md'), prompt)
    return settings


def model_default(base, args):
    """Read or explicitly set the default for *new* OpenCode sessions."""
    if not GLOBAL_CONFIG.is_file() or GLOBAL_CONFIG.is_symlink():
        raise base.InstallError('Run rtools setup-opencode first; no safe global config found')
    try:
        current = json.loads(GLOBAL_CONFIG.read_text(encoding='utf-8'))
    except (OSError, ValueError) as exc:
        raise base.InstallError('Global OpenCode config is not valid JSON') from exc
    if not isinstance(current, dict):
        raise base.InstallError('Global OpenCode config must be an object')
    if not args or args == ['show']:
        base.log('Default OpenCode model: ' + str(current.get('model') or '(catalog default)'))
        base.log('Note: /models changes the current OpenCode session, not its global default.')
        return 0
    if not managed_guest():
        raise base.InstallError('Existing Ubuntu not managed; use manual migration')
    if not managed_document_is_untouched(GLOBAL_CONFIG):
        raise base.InstallError('User-modified global config preserved; edit model manually')
    if args == ['clear']:
        current.pop('model', None)
    elif len(args) == 2 and args[0] == 'set' and model_reference_is_valid(args[1]):
        provider, model = args[1].split('/', 1)
        if (provider in CUSTOM_PROVIDERS and
                model not in current.get('providers', {}).get(provider, {}).get('models', {})):
            raise base.InstallError('Unknown custom-provider model: check the current provider catalog')
        current['model'] = args[1]
    else:
        raise base.InstallError('Usage: rtools model show | set PROVIDER/MODEL | clear')
    _owned_write(GLOBAL_CONFIG, json.dumps(current, indent=2, ensure_ascii=False) + '\n')
    base.log('Default OpenCode model: ' + str(current.get('model') or '(catalog default)'))
    return 0


def provider_status(base):
    """Print provider configuration without logging credentials or guessing auth."""
    base.log('OpenCode catalog providers (connect manually with /connect): ' +
             ', '.join(CATALOG_PROVIDERS))
    if not GLOBAL_CONFIG.is_file() or GLOBAL_CONFIG.is_symlink():
        base.log('Custom provider config: missing (first complete installation)')
        return 1
    try:
        doc = json.loads(GLOBAL_CONFIG.read_text(encoding='utf-8'))
        providers = doc['providers']
    except (OSError, ValueError, TypeError, KeyError):
        base.log('Custom provider config: invalid or unavailable')
        return 1
    for ident, (name, endpoint, variable) in CUSTOM_PROVIDERS.items():
        present = (isinstance(providers, dict) and isinstance(providers.get(ident), dict)
                   and providers[ident].get('settings', {}).get('baseURL') == endpoint)
        base.log(f'{name}: {"configured" if present else "missing"}; '+
                 'user authentication required; credential never logged')
    base.log('Local services (Ollama, LM Studio, vLLM): configure reachable '+
             'endpoint and its real model IDs manually; no processes are started')
    return 0


def install_mcp(base):
    base.install_node()
    npm = base.PREFIX / 'node/bin/npm'
    base.NPM.mkdir(parents=True, exist_ok=True)
    for package in ('@modelcontextprotocol/server-filesystem@^2.3.0',
                    '@modelcontextprotocol/server-memory@^2.1.1',
                    '@modelcontextprotocol/server-sequential-thinking@^2.1.1',
                    'context-mode@latest'):
        base.run([npm, 'install', '--global', '--prefix', base.NPM, package])
    base.pkg_install('python3-venv')
    venv = base.PREFIX / 'mcp-venv'
    if not (venv/'bin/python').exists(): base.run(['python3', '-m', 'venv', str(venv)])
    base.run([venv/'bin/python', '-m', 'pip', 'install', '--upgrade',
              'mcp-server-git>=2026.11.11', 'mcp-server-fetch>=2026.11.11'])


def _dpkg_snapshot():
    """Preserve dpkg administration metadata before explicit maintainer scripts.

    A snapshot is for manual inspection/recovery; we never restore a dpkg DB
    automatically because maintainer scripts also modify files outside it.
    """
    admin = Path('/var/lib/dpkg')
    if not admin.is_dir() or admin.is_symlink():
        raise RuntimeError('Unsafe dpkg administration directory; repair cancelled')
    destination = Path('/mnt/rtools-backups')
    if not destination.is_dir() or destination.is_symlink():
        destination = STATE_DIR / 'dpkg-backups'
    if destination.is_symlink():
        raise RuntimeError('Unsafe dpkg backup destination; repair cancelled')
    destination.mkdir(parents=True, exist_ok=True, mode=0o700)
    now = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%d-%H%M%S')
    target = destination / ('dpkg-before-repair-' + now + '-' + str(os.getpid()) + '.tar.gz')
    fd, tmp_name = tempfile.mkstemp(dir=destination, prefix='.dpkg-snapshot-', suffix='.tmp')
    os.close(fd)
    tmp = Path(tmp_name)
    try:
        with tarfile.open(tmp, 'w:gz', dereference=False) as archive:
            for path in sorted(admin.rglob('*')):
                if path.is_symlink() or not (path.is_file() or path.is_dir()):
                    raise RuntimeError('Unexpected dpkg file type; repair cancelled: ' + str(path))
                archive.add(path, arcname='dpkg/' + str(path.relative_to(admin)), recursive=False)
        with tarfile.open(tmp, 'r:gz') as check:
            for item in check:
                if item.isfile():
                    data = check.extractfile(item)
                    if data is None:
                        raise RuntimeError('Unreadable dpkg snapshot entry')
                    for _ in iter(lambda: data.read(1024 * 1024), b''):
                        pass
        os.replace(tmp, target)
        digest = hashlib.sha256()
        with target.open('rb') as file:
            for chunk in iter(lambda: file.read(1024 * 1024), b''):
                digest.update(chunk)
        check_file = target.with_name(target.name + '.sha256')
        check_file.write_text(digest.hexdigest() + '  ' + target.name + '\n')
        os.chmod(check_file, 0o600)
        return target
    finally:
        tmp.unlink(missing_ok=True)


def dpkg_command(base, arguments):
    """Diagnose and optionally reconfigure dpkg; never silently overwrite DB.

    Existing broken states require a user's explicit choice. The repair command
    does NOT attempt unsafe forced flags, delete statoverride files, bypass
    package maintainer scripts, or automatically roll back a partially changed
    database after failed scripts.
    """
    if len(arguments) != 1 or arguments[0] not in ('doctor', 'repair'):
        base.log('Usage: rtools dpkg doctor | rtools dpkg repair')
        return 2
    base.ubuntu_os_release()
    health = base.dpkg_health()
    summary = (health.stdout or health.stderr or '').strip()
    base.log('[DPKG] ' + ('incomplete: ' + redact(summary[:900])
                           if health.returncode or summary else 'no incomplete packages reported'))
    try:
        base.dpkg_filesystem_probe()
    except base.AptUnavailable as error:
        base.log('[DPKG FILESYSTEM] ' + redact(error))
        return 1
    base.log('[DPKG FILESYSTEM] hardlink + rename probe passed (real dpkg operation still unverified)')
    if arguments[0] == 'doctor':
        return 1 if health.returncode or summary else 0
    if not health.returncode and not summary:
        base.log('No incomplete dpkg packages; repair is not needed')
        return 0
    if not sys.stdin.isatty():
        base.log('Refusing noninteractive dpkg repair; open a local terminal')
        return 1
    base.log('WARNING: dpkg --configure -a executes package maintainer scripts and may modify Ubuntu files.')
    base.log('A verified metadata snapshot is saved first. It will NOT be auto-restored.')
    if input('Type exactly REPAIR to proceed (anything else cancels): ').strip() != 'REPAIR':
        base.log('No dpkg changes made')
        return 1
    with exclusive():
        backup = _dpkg_snapshot()
        base.log('DPKG metadata snapshot saved: ' + str(backup))
        try:
            base.run(['dpkg', '--configure', '-a'],
                     env=dict(os.environ, DEBIAN_FRONTEND='noninteractive'))
        except (subprocess.CalledProcessError, OSError) as error:
            base.log('[DPKG] Reconfiguration failed; original metadata snapshot retained: '
                     + redact(error))
            return 1
        updated = base.dpkg_health()
        if updated.returncode or updated.stdout.strip():
            base.log('[DPKG] Still incomplete; original metadata snapshot retained: '
                     + redact((updated.stdout or updated.stderr)[:600]))
            return 1
        base.log('[DPKG] No incomplete packages reported after explicit repair')
        return 0


def managed_status(base):
    data = load_state()
    active = set(active_tools(base))
    for name in base.TOOLS:
        record = data['tools'].get(name, {})
        good = check_component(name, base)
        state = record.get('status', 'not-installed')
        if not good and name not in active:
            base.log(f'[ ] {name}: not selected')
            continue
        base.log(f"{'[+]' if good else '[-]'} {name}: {state}, installed={'yes' if good else 'no'}")
        if good:
            capability, note = tool_capability(name)
            if capability == 'partial':
                base.log(f'  [PRoot LIMITATION] {name}: {note}')
    try:
        present = GLOBAL_CONFIG.is_file() and not GLOBAL_CONFIG.is_symlink()
    except OSError:
        # This status summary must not fail the entire install/update if the
        # current user cannot stat another user's OpenCode configuration.
        base.log('OpenCode global config: unavailable (permissions)')
    else:
        base.log('OpenCode global config: ' + ('present' if present else 'absent'))
    return data


# Conservative: these components may invoke apt/dpkg directly or as a dependency.
# When dpkg is unhealthy, postpone them instead of producing one error per tool.
# Keep network-only and npm-only installers running after a dpkg failure.
# Electron/OpenCode/REA use the managed Node ARM64 archive, not Ubuntu APT.
# Only operations that may call pkg_install are blocked by an APT failure.
APT_DEPENDENT = set(CANDIDATES) | {
    'terminal-shell', 'apktool', 'adb', 'apksigner', 'ghidra', 'mcp', 'ubi_reader',
    'jadx',
}


def resource_pressure(prefix):
    """Return a reason for deferral; never terminate running user processes.

    /proc/meminfo is a best-effort Linux/Android signal, not a memory quota.
    Unknown readings do not block work. The filesystem floor is a reserve,
    not a maximum package size or a request to delete anything.
    """
    try:
        mem = {}
        for line in Path('/proc/meminfo').read_text(encoding='ascii').splitlines():
            if ':' not in line: continue
            key, raw = line.split(':', 1)
            if raw.strip().endswith(' kB'):
                mem[key] = int(raw.strip().split()[0])
        available, total = mem.get('MemAvailable'), mem.get('MemTotal')
        if available is not None and total:
            threshold = max(128 * 1024, min(512 * 1024, total // 20))
            if available < threshold:
                return f'Memory pressure: {available // 1024} MiB available; preserve active terminal and OpenCode sessions'
    except (OSError, ValueError):
        pass
    target = Path(prefix)
    while not target.exists() and target != target.parent:
        target = target.parent
    try:
        available_bytes = shutil.disk_usage(target).free
        if available_bytes < 64 * 1024 * 1024:
            return f'Low storage: {available_bytes // (1024 * 1024)} MiB free; free space before retry'
    except (OSError, ValueError):
        pass
    return None


def _busy(name):
    """Conservatively detect a running command, including Node/JS launchers.

    PRoot may expose Node as /proc/PID/exe even when the process is OpenCode;
    therefore also check the command's executable/script name, not the whole
    command line (which could contain a coincidental filename in user input).
    Unknown/inaccessible processes are not treated as proof of quiescence.
    """
    aliases = {name}
    for pid in Path('/proc').iterdir():
        if not pid.name.isdigit() or pid.name == str(os.getpid()): continue
        try:
            target = (pid/'exe').resolve().name
            if target in aliases: return True
            argv = (pid/'cmdline').read_bytes().split(b'\x00')[:3]
            if any(Path(os.fsdecode(arg)).name in aliases for arg in argv if arg):
                return True
        except (OSError, PermissionError, ValueError): continue
    return False


def _managed_tree_entries(path):
    """Relative file names for detecting added files during a failed update.

    These directories are exclusively installer-managed; all other paths,
    including home directories and authentication, remain outside rollback.
    """
    if not path.is_dir() or path.is_symlink():
        raise RollbackConflict('Managed binary tree is missing or a symlink')
    return {str(item.relative_to(path)) for item in path.rglob('*')}


def _tree_fingerprint(path):
    """Stable snapshot of a distribution tree, including symlink destinations.

    Used immediately before an atomic directory replacement. We do not follow
    symlinks or allow a concurrent edit to be silently overwritten.
    """
    if not path.is_dir() or path.is_symlink():
        raise RollbackConflict('Managed binary tree must be a real directory')
    digest = hashlib.sha256()
    for item in sorted(path.rglob('*')):
        relative = str(item.relative_to(path))
        stat = item.lstat()
        digest.update(relative.encode('utf-8', 'surrogateescape') + b'\0')
        digest.update(str(stat.st_mode).encode('ascii') + b'\0')
        if item.is_symlink():
            digest.update(os.readlink(item).encode('utf-8', 'surrogateescape'))
        elif item.is_file():
            digest.update(_file_digest(item).encode('ascii'))
    return digest.hexdigest()


def record_atomic_swap(component, installed_fingerprint):
    """Durably identify files authored by our own staged update.

    Only a serial updater holding exclusive() may call this function. A crash
    between the swap and this commit fails closed to manual recovery.
    """
    state = load_state()
    record = state['tools'].get(component, {})
    if record.get('status') != 'installing' or record.get('operation') != 'update' or not record.get('snapshot'):
        raise RollbackConflict('No journaled snapshot for atomic swap of ' + component)
    record['swap_fingerprint'] = installed_fingerprint
    save_state(state)


def _snapshot(base, name):
    """Best-effort managed binaries only; never include projects, auth or global configs."""
    paths = {
        'ghidra': base.PREFIX / 'ghidra', 'jadx': base.PREFIX / 'jadx',
        'kuna': base.PREFIX / 'kuna', 'nuclei': base.PREFIX / 'nuclei',
    }
    source = paths.get(name)
    if not source or not source.is_dir(): return None
    if source.is_symlink(): raise base.InstallError('Managed component path is a symlink; refusing snapshot')
    if source.resolve() == STATE_DIR.resolve() or source.resolve() in STATE_DIR.resolve().parents:
        raise base.InstallError('Rollback state must not live inside its managed component')
    # Never re-use a stale rollback from an earlier version. Preserve every
    # snapshot until the user explicitly removes backups.
    backup = STATE_DIR / 'rollback' / (name + '-' + time.strftime('%Y%m%dT%H%M%S') + '-' + str(os.getpid()))
    if backup.exists(): raise base.InstallError('Rollback snapshot collision')
    if (STATE_DIR/'rollback').is_symlink():
        raise base.InstallError('Refusing symlinked rollback directory')
    backup.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    usage = shutil.disk_usage(backup.parent)
    size = sum(x.stat().st_size for x in source.rglob('*') if x.is_file())
    if usage.free < size * 2:
        raise base.InstallError(f'Insufficient space for safe {name} backup')
    shutil.copytree(source, backup, symlinks=True)
    return backup


def _restore(base, name, backup, *, confirmed=False, expected_fingerprint=None):
    if not backup: return False
    source = base.PREFIX / name
    expected_root = (STATE_DIR/'rollback').resolve()
    if backup.is_symlink() or backup.parent.resolve() != expected_root or not backup.is_dir():
        raise base.InstallError('Rollback snapshot is unavailable or outside managed backups')
    if source.is_symlink():
        raise RollbackConflict('Managed component is now a symlink; refusing to replace it')
    if source.exists() and not source.is_dir():
        raise RollbackConflict('Managed component became a non-directory')
    if source.exists() and not confirmed:
        unexpected = _managed_tree_entries(source) - _managed_tree_entries(backup)
        if unexpected:
            raise RollbackConflict('New files in managed component: ' +
                                   ', '.join(sorted(unexpected)[:5]))
        current_fingerprint = _tree_fingerprint(source)
        old_fingerprint = _tree_fingerprint(backup)
        if current_fingerprint != old_fingerprint and current_fingerprint != expected_fingerprint:
            raise RollbackConflict('Managed files changed after snapshot without a verified atomic swap')
    failed = source.with_name(source.name + '.failed-rtools-' + str(os.getpid()))
    if failed.exists():
        raise base.InstallError('Previous failed version preserved; manual recovery required')
    # Keep the backup: rollback archives are not deleted automatically.
    staged = source.with_name(source.name + '.restoring-rtools-' + str(os.getpid()))
    if staged.exists(): raise base.InstallError('Rollback staging collision')
    shutil.copytree(backup, staged, symlinks=True)
    if source.exists(): os.replace(source, failed)
    try: os.replace(staged, source)
    except OSError:
        if failed.exists(): os.replace(failed, source)
        raise
    # Keep failed build for diagnostics, not user data; don't delete automatically.
    return True


def _parallel_go_batch(base, names, state, *, update=False):
    """Install independent Go binaries concurrently after one verified Go setup.

    All state writes happen on the coordinator thread while the single global
    exclusive() lock remains held. APT and shared npm operations never run in
    this pool. Commands are logged separately for each worker.
    """
    failed, deferred = [], []
    pending = []
    for name in names:
        record = state['tools'].get(name, {})
        if update and record.get('status') not in ('ready', 'deferred'):
            base.log(f'[SKIP] {name}: not installed by RTools')
            continue
        if update and record.get('status') == 'ready' and not check_component(name, base):
            state['tools'][name] = {**record, 'status': 'deferred', 'operation': 'update',
                                    'previously_managed': True,
                                    'reason': 'Previously verified Go executable missing; manual repair required',
                                    'at': timestamp()}
            deferred.append(name)
            continue
        if not update and record.get('status') == 'ready' and check_component(name, base):
            base.log(f'[SKIP] {name}: verified installed')
            continue
        if update and record.get('sha256'):
            target = base.PREFIX / 'go-tools/bin' / name
            if target.is_symlink() or not target.is_file() or _file_digest(target) != record['sha256']:
                state['tools'][name] = {**record, 'status': 'conflict', 'operation': 'update',
                                        'reason': 'Managed Go executable changed since last verified install',
                                        'at': timestamp()}
                deferred.append(name)
                base.log('[CONFLICT] ' + name + ': executable differs from installed checksum')
                continue
        reason = ('Used by an active process' if update and _busy(name)
                  else resource_pressure(base.PREFIX))
        if reason:
            state['tools'][name] = {'status': 'deferred', 'reason': reason, 'at': timestamp(),
                                    'operation': 'update' if update else 'install',
                                    'previously_managed': update and (record.get('status') == 'ready' or record.get('previously_managed', False))}
            deferred.append(name)
            base.log(f'[DEFERRED] {name}: {reason}')
        else:
            pending.append(name)
    save_state(state)
    if not pending:
        return failed, deferred
    try:
        install_go(base)  # Exactly once, before concurrent workers start.
    except Exception as error:
        message = redact(error)
        for index, name in enumerate(pending):
            if update:
                # Toolchain failure happens before touching installed binaries.
                # Do not downgrade an already-working tool to "failed".
                previous = state['tools'].get(name, {})
                state['tools'][name] = {**previous, 'status': 'deferred',
                                         'previously_managed': True, 'operation': 'update',
                                         'reason': 'Shared Go toolchain unavailable: ' + message,
                                         'at': timestamp()}
                deferred.append(name)
            else:
                state['tools'][name] = {
                    'status': 'failed' if index == 0 else 'deferred',
                    'reason': 'Shared Go toolchain unavailable: ' + message, 'at': timestamp()}
                (failed if index == 0 else deferred).append(name)
        save_state(state)
        base.log('[FAILED] Go toolchain: ' + message)
        return failed, deferred

    for name in pending:
        state['tools'][name] = {**state['tools'].get(name, {}),
                                'status': 'installing', 'started': timestamp(),
                                'operation': 'update' if update else 'install'}
    save_state(state)

    def worker(name):
        scope = getattr(base, 'command_scope', None)
        with (scope(name) if scope else contextlib.nullcontext()):
            install_extra(name, base)
        if not check_component(name, base):
            raise base.InstallError('Installer finished but binary not verified')

    with ThreadPoolExecutor(max_workers=min(2, len(pending)), thread_name_prefix='rtools-go') as pool:
        futures = {pool.submit(worker, name): name for name in pending}
        for future in as_completed(futures):
            name = futures[future]
            clear_journal = False
            try:
                future.result()
                state['tools'][name] = {'status': 'ready', 'verified_at': timestamp()}
                target = base.PREFIX / 'go-tools/bin' / name
                if target.is_file() and not target.is_symlink():
                    state['tools'][name]['sha256'] = _file_digest(target)
                clear_journal = update and name in GO_TOOLS
                log_event('OK', name)
                base.log('[OK] ' + name)
            except Exception as error:
                message = redact(error)
                failed.append(name)
                if update and _go_journal_path(name).exists():
                    try:
                        resolved, clear_journal = _recover_go_update(name, base)
                        state['tools'][name] = {**resolved, 'update_error': message}
                    except Exception as recovery_error:
                        state['tools'][name] = {'status': 'conflict',
                                                'reason': 'Go recovery could not be verified: ' + redact(recovery_error),
                                                'failed_at': timestamp()}
                elif update and state['tools'].get(name, {}).get('status') == 'installing':
                    target = base.PREFIX / 'go-tools/bin' / name
                    if (target.is_file() and not target.is_symlink() and
                            check_component(name, base)):
                        state['tools'][name] = {'status': 'deferred', 'operation': 'update',
                                                'previously_managed': True,
                                                'reason': 'Update failed before replacement: ' + message,
                                                'at': timestamp(),
                                                **({'sha256': state['tools'][name]['sha256']}
                                                   if state['tools'][name].get('sha256') else {})}
                    else:
                        state['tools'][name] = {'status': 'failed', 'reason': message,
                                                'failed_at': timestamp()}
                else:
                    state['tools'][name] = {'status': 'conflict' if isinstance(error, RollbackConflict)
                                            else 'failed', 'reason': message,
                                            'failed_at': timestamp()}
                log_event('FAILED', name, message)
                base.log('[FAILED] ' + name + ': ' + message)
            finally:
                save_state(state)
                # Never remove the write-ahead record before the state commit.
                if clear_journal:
                    _clear_go_journal(name)
    return failed, deferred


RECOVERY_PROBES = {
    'git': ('git', '--version'), 'curl': ('curl', '--version'),
    'ffuf': ('ffuf', '-V'), 'gobuster': ('gobuster', 'version'),
    'nmap': ('nmap', '--version'), 'radare2': ('r2', '-v'),
    'httpx': ('httpx', '-version'), 'subfinder': ('subfinder', '-version'),
    'katana': ('katana', '-version'),
    'nuclei': ('nuclei', '-version'),
}


def verify_interrupted_component(name, base):
    """Only reuse a partially journaled operation after a safe live probe.

    An existing executable is insufficient evidence of completed installation.
    If no reliable probe is known, re-run the idempotent installer instead.
    """
    command = RECOVERY_PROBES.get(name)
    if not command or not check_component(name, base):
        return False
    # Never probe another executable found on PATH: a pre-existing system
    # command could otherwise mark a damaged managed update as recovered.
    if name in GO_TOOLS:
        command = (str(base.PREFIX / 'go-tools/bin' / name), *command[1:])
    elif name == 'nuclei':
        command = (str(base.PREFIX / 'nuclei/bin/nuclei'), *command[1:])
    try:
        result = subprocess.run(command, timeout=8, capture_output=True, text=True, check=False)
        return result.returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


def verify_updated_component(name, base):
    """Verify that an update is executable, not merely present on disk.

    Return (valid, strength). An unverified smoke test must never be reported
    as a full functional test, even when a package has installed correctly.
    """
    if not check_component(name, base):
        return False, 'missing'
    if name in RECOVERY_PROBES:
        command = RECOVERY_PROBES[name]
        if name in GO_TOOLS:
            command = (str(base.PREFIX/'go-tools/bin'/name), *command[1:])
        elif name == 'nuclei':
            command = (str(base.PREFIX/'nuclei/bin/nuclei'), *command[1:])
        try:
            result = subprocess.run(command, timeout=12, capture_output=True,
                                    text=True, check=False)
            return result.returncode == 0, 'smoke-test'
        except (OSError, subprocess.TimeoutExpired):
            return False, 'smoke-test'
    return True, 'presence-only (live functionality unverified)'


def recover_interrupted_updates(base):
    """Resolve a previous update journal *before* starting another update.

    An interrupted update is never re-run blindly. If the new version passes
    a safe executable probe it is accepted. Otherwise a backed-up managed
    directory is restored only if doing so would not replace new files.
    """
    state = load_state()
    changed = False
    clear_go_journals = []
    for name, record in list(state['tools'].items()):
        # A process may die after committing the verified result but before
        # deleting its write-ahead file. The state is authoritative in that
        # case; only retire a matching journal, never repeat the update.
        if name in GO_TOOLS and record.get('status') == 'ready' and _go_journal_path(name).exists():
            try:
                previous = _read_go_journal(name)
                target = base.PREFIX / 'go-tools/bin' / name
                if (previous and previous.get('target') == str(target) and
                        target.is_file() and not target.is_symlink() and
                        _file_digest(target) == previous.get('new_sha256')):
                    clear_go_journals.append(name)
                    changed = True
                else:
                    state['tools'][name] = {**record, 'status': 'conflict',
                                            'snapshot': str(previous.get('backup', '')) if previous else '',
                                            'reason': 'Go binary differs from verified pre-crash update',
                                            'at': timestamp()}
                    changed = True
            except (OSError, ValueError, RuntimeError) as error:
                state['tools'][name] = {**record, 'status': 'conflict',
                                        'reason': 'Go journal validation failed: ' + redact(error),
                                        'at': timestamp()}
                changed = True
            continue
        if name in GO_TOOLS and record.get('operation') == 'update' and \
                (record.get('status') == 'installing' or
                 (_go_journal_path(name).exists() and record.get('status') in ('deferred', 'failed'))):
            try:
                result, clear = _recover_go_update(name, base)
                if result.get('status') == 'ready':
                    target = base.PREFIX / 'go-tools/bin' / name
                    result['sha256'] = _file_digest(target)
                elif result.get('status') == 'deferred' and not result.get('sha256'):
                    target = base.PREFIX / 'go-tools/bin' / name
                    previous = record.get('sha256')
                    if previous and target.is_file() and not target.is_symlink() and _file_digest(target) == previous:
                        result['sha256'] = previous
                state['tools'][name] = result
                if clear:
                    clear_go_journals.append(name)
                log_event('RECOVERY', name, result.get('reason', result['status']))
            except (OSError, ValueError, RuntimeError) as error:
                state['tools'][name] = {'status': 'conflict',
                                        'reason': 'Go recovery blocked: ' + redact(error),
                                        'at': timestamp()}
            changed = True
            continue
        if record.get('status') != 'installing' or record.get('operation') != 'update':
            continue
        if verify_interrupted_component(name, base):
            state['tools'][name] = {'status': 'ready', 'verified_at': timestamp(),
                                    'recovered_from': 'interrupted-update'}
            log_event('RECOVERED', name, 'Post-crash executable probe passed')
        else:
            backup_name = record.get('snapshot')
            result = {'status': 'failed', 'at': timestamp(),
                      'reason': 'Interrupted update could not be verified; manual repair required'}
            if backup_name:
                try:
                    if _restore(base, name, Path(backup_name),
                                expected_fingerprint=record.get('swap_fingerprint')) and check_component(name, base):
                        result = {'status': 'deferred', 'operation': 'update',
                                  'previously_managed': True, 'at': timestamp(),
                                  'reason': 'Interrupted update rolled back; next update may retry',
                                  'snapshot': backup_name}
                        log_event('ROLLBACK', name, 'Interrupted update restored, snapshot retained')
                except RollbackConflict as conflict:
                    result = {'status': 'conflict', 'reason': redact(conflict),
                              'snapshot': backup_name, 'at': timestamp()}
                    log_event('CONFLICT', name, redact(conflict))
                except Exception as error:
                    result['reason'] += ': ' + redact(error)
            state['tools'][name] = result
        changed = True
    if changed:
        save_state(state)
        for name in clear_go_journals:
            _clear_go_journal(name)


def process(base, selected, *, update=False):
    if not managed_guest():
        raise base.InstallError('Only freshly managed Ubuntu is auto-installed; use manual migration for older guests')
    base.host_arch(); base.ubuntu_os_release()
    base.PREFIX.mkdir(parents=True, exist_ok=True)
    base.write_profile()
    handlers = {
        'terminal-shell': lambda: install_terminal_shell(base, install_optional_addons=update),
        'opencode': base.install_opencode, 'rea': base.install_rea, 'electron': base.install_electron,
        'jadx': base.install_jadx,
        'ghidra': base.ghidra_install,
        'kuna': lambda: base.install_kuna(force=True) if update else base.install_kuna(),
        'nuclei': lambda: base.install_nuclei(force=True) if update else base.install_nuclei(),
        'apktool': lambda: base.pkg_install('apktool'),
        'apksigner': lambda: base.install_apksigner(),
        'adb': lambda: base.pkg_install('adb'),
        'mcp': lambda: install_mcp(base),
        'global-config': lambda: global_config(base),
    }
    state = load_state()
    failed, deferred = [], []
    apt_failure = None
    total_tasks = len(selected)
    completed_tasks = 0
    # Only Go executables are independent enough for a bounded parallel batch.
    # Move that batch after serial APT/npm work; it cannot race dpkg or npm.
    go_batch = [name for name in selected if name in GO_TOOLS]
    # Even a single Go executable must use the journaled update path. The
    # serial generic handler lacks Go-specific crash reconciliation.
    if go_batch:
        selected = [name for name in selected if name not in GO_TOOLS]
    for index, name in enumerate(selected, 1):
        if os.environ.get('RTOOLS_COMPACT') == '1':
            percentage = round(100 * completed_tasks / max(1, total_tasks))
            bar = '█' * (percentage // 5) + '░' * (20 - percentage // 5)
            base.log(f'\033[1;31m[{bar}] {percentage:3d}%\033[0m  [{index}/{total_tasks}] {name}')
        record = state['tools'].get(name, {})
        if record.get('status') == 'conflict':
            base.log(f'[CONFLICT] {name}: manual resolution required in rtools menu')
            deferred.append(name)
            continue
        if update and record.get('status') == 'ready' and not check_component(name, base):
            reason = 'Previously verified component has changed or is missing; refusing unattended replacement'
            state['tools'][name] = {**record, 'status': 'deferred',
                                    'previously_managed': True, 'operation': 'update',
                                    'reason': reason, 'at': timestamp()}
            save_state(state)
            log_event('DEFERRED', name, reason)
            base.log(f'[DEFERRED] {name}: {reason}; use rtools doctor and manual repair')
            deferred.append(name)
            continue
        if update and name in PINNED_COMPONENTS:
            base.log(f'[PINNED] {name}: {PINNED_COMPONENTS[name]}')
            log_event('PINNED', name, PINNED_COMPONENTS[name])
            completed_tasks += 1
            continue
        if update and not (record.get('status') == 'ready' or
                           (record.get('status') == 'deferred' and record.get('previously_managed'))):
            base.log(f'[SKIP] {name}: not a previously verified managed component; use rtools retry')
            continue
        update_reason = None
        if update and name in SYSTEM_PACKAGES and not system_update_permission():
            update_reason = 'Ubuntu system package update requires a verified idle guest restart'
        elif update and (_busy(name) or (name in ('mcp', 'global-config', 'rea') and _busy('opencode'))):
            update_reason = 'Used by an active process; retry after it exits'
        if update_reason:
            state['tools'][name] = {**record, 'status': 'deferred',
                                    'reason': update_reason, 'at': timestamp(),
                                    'previously_managed': True, 'operation': 'update'}
            save_state(state)
            log_event('DEFERRED', name, update_reason)
            base.log(f'[DEFERRED] {name}: {update_reason}')
            deferred.append(name)
            continue
        if not update and record.get('status') == 'ready' and check_component(name, base):
            base.log(f'[SKIP] {name}: ready and executable')
            completed_tasks += 1
            continue
        if not update and record.get('status') == 'installing' and verify_interrupted_component(name, base):
            state['tools'][name] = {'status': 'ready', 'verified_at': timestamp(),
                                   'recovered_from': 'interrupted'}
            save_state(state)
            completed_tasks += 1
            base.log(f'[RECOVERED] {name}: passed live binary check after interruption')
            log_event('RECOVERED', name, 'Completed installation verified after interruption')
            continue
        reason = None
        if apt_failure and name in APT_DEPENDENT:
            reason = 'APT paused after first failure; see `rtools dpkg doctor` and `dpkg --audit` (original error is logged once)'
        elif name == 'global-config' and not check_component('mcp', base):
            reason = 'MCP installation incomplete; postpone global configuration'
        else:
            reason = resource_pressure(base.PREFIX)
        if reason:
            state['tools'][name] = {'status': 'deferred', 'reason': reason, 'at': timestamp()}
            save_state(state)
            deferred.append(name)
            base.log('[DEFERRED] ' + name + ': ' + reason)
            log_event('DEFERRED', name, reason)
            continue
        base.log('\n=== ' + ('Updating ' if update else 'Installing ') + name + ' ===')
        snapshot = None
        try:
            if update and name in ('ghidra','jadx','kuna','nuclei'):
                snapshot = _snapshot(base, name)
            state['tools'][name] = {'status': 'installing', 'started': timestamp(),
                                    'operation': 'update' if update else 'install'}
            if snapshot:
                state['tools'][name]['snapshot'] = str(snapshot)
            save_state(state)
            (handlers[name] if name in handlers else lambda: install_extra(name, base))()
            if update:
                valid, strength = verify_updated_component(name, base)
                if not valid:
                    raise base.InstallError('Updated executable failed verification: ' + strength)
                base.log('[VERIFY] ' + name + ': ' + strength)
            elif not check_component(name, base):
                raise base.InstallError('Installer finished but executable not found')
            state['tools'][name] = {'status': 'ready', 'verified_at': timestamp()}
            completed_tasks += 1
            log_event('OK', name)
            base.log('[OK] ' + name)
        except Exception as exc:
            message = redact(exc)
            if isinstance(exc, getattr(base, 'AptUnavailable', ())):
                apt_failure = message
            conflict = None
            restored = False
            if snapshot:
                try:
                    swapped = load_state()['tools'].get(name, {}).get('swap_fingerprint')
                    if _restore(base, name, snapshot, expected_fingerprint=swapped):
                        restored = check_component(name, base)
                        base.log(f'[ROLLBACK] {name}: managed version restored')
                        log_event('ROLLBACK', name, 'Previous managed version restored; backup retained')
                except RollbackConflict as rollback_conflict:
                    conflict = redact(rollback_conflict)
                    message += '; rollback requires user decision: ' + conflict
                except Exception as rollback_error:
                    message += '; rollback failed: ' + redact(rollback_error)
            elif update:
                message += '; automatic rollback unsupported for this component; manual recovery may be required'
                log_event('NO_ROLLBACK', name, 'No safe managed snapshot for this update')
            failed.append(name)
            state['tools'][name] = {'status': 'conflict' if conflict else 'ready' if restored else 'failed',
                                    'reason': message, 'failed_at': timestamp()}
            if snapshot:
                state['tools'][name]['snapshot'] = str(snapshot)
            log_event('FAILED', name, message)
            base.log(f'[FAILED] {name}: {message}')
        finally: save_state(state)
    if go_batch:
        go_failed, go_deferred = _parallel_go_batch(base, go_batch, state, update=update)
        failed.extend(go_failed)
        deferred.extend(go_deferred)
        completed_tasks += sum(
            state['tools'].get(name, {}).get('status') == 'ready'
            and check_component(name, base) for name in go_batch)
    if os.environ.get('RTOOLS_COMPACT') == '1':
        percentage = round(100 * completed_tasks / max(1, total_tasks))
        base.log(f'\033[1;31m[INSTALL] {percentage}% verified ({completed_tasks}/{total_tasks}); '
                 f'{len(failed)} failed, {len(deferred)} deferred\033[0m')
    return failed, deferred


def lower_installer_priority():
    """Keep active interactive terminal processes ahead of maintenance work.

    Lower the scheduling priority only of the installer process; never change
    priorities, signals or process ownership of a user's terminal or OpenCode.
    """
    if os.environ.get('TERMAI_TEST_MANAGED') == '1':
        return
    try:
        os.nice(8)
    except (OSError, AttributeError):
        pass


def run_install(base, tools, *, update=False):
    # Reject an unsupported/unmanaged guest before acquiring the installation
    # lock. The lock lives under /var/lib, which must never be created (or
    # attempted) when the caller is not in an eligible Ubuntu PRoot guest.
    base.host_arch()
    base.ubuntu_os_release()
    if not managed_guest():
        raise base.InstallError(
            'Only freshly managed Ubuntu is auto-installed; use manual migration for older guests'
        )
    with exclusive():
        lower_installer_priority()
        if update:
            recover_interrupted_updates(base)
        if not tools or tools == ['all']:
            chosen = None if update else selected_tools(base)
            tools = list(base.TOOLS) if update else (chosen if chosen is not None else [
                t for t in base.TOOLS if t not in ('mcp', 'global-config')])
        missing = [x for x in tools if x not in base.TOOLS]
        if missing: raise base.InstallError('Unknown tools: ' + ', '.join(missing))
        tools = list(dict.fromkeys(tools))  # Stable order; never run a component twice.
        if update:
            existing = load_state()['tools']
            tools = [t for t in tools if existing.get(t, {}).get('status') == 'ready' or
                     (existing.get(t, {}).get('status') == 'deferred' and
                      existing.get(t, {}).get('previously_managed')) or
                     existing.get(t, {}).get('status') == 'conflict']
            # The same restrictions apply to the implicit dependencies below.
        # Configure global settings only after tool binaries have been installed.
        if update:
            tools = [t for t in tools if t not in ('mcp','global-config')] + [
                t for t in ('mcp','global-config') if t in tools]
        else:
            tools = [t for t in tools if t not in ('mcp','global-config')] + [
                t for t in ('mcp','global-config') if t in tools or len(tools) == len(base.TOOLS)-2]
        failed, deferred = process(base, tools, update=update)
        state = load_state()
        # A successful one-tool repair must never mark a partially populated
        # installation as complete. Every required component must be present
        # in the journal AND verifiable before the initial setup is complete.
        state['first_run_complete'] = state.get('first_run_complete', False) or (not (failed or deferred) and all(
            state['tools'].get(name, {}).get('status') == 'ready' and
            check_component(name, base) for name in active_tools(base)))
        save_state(state)
        base.log('\n=== Final RTools report ===')
        managed_status(base)
        base.log('Report: ' + str(LOG_DIR/'events.log'))
        if failed:
            base.log('Not installed: ' + ', '.join(failed))
            base.log('Install missing: rtools retry')
        if deferred: base.log('Deferred (in use): ' + ', '.join(deferred))
        return 1 if (failed or deferred) else 0


def retry(base):
    state = load_state()
    active = active_tools(base)
    needed = [name for name in active
              if state['tools'].get(name, {}).get('status') not in ('conflict', 'paused') and
              not (state['tools'].get(name, {}).get('status') == 'deferred' and
                   state['tools'].get(name, {}).get('operation') == 'update' and
                   state['tools'].get(name, {}).get('previously_managed')) and
              (state['tools'].get(name, {}).get('status') != 'ready' or not check_component(name, base))]
    conflicts = [name for name in active if state['tools'].get(name, {}).get('status') == 'conflict']
    if conflicts:
        base.log('Unresolved rollback conflicts (rtools menu): ' + ', '.join(conflicts))
    result = run_install(base, needed) if needed else 0
    return 1 if conflicts else result


def watch_updates(base, *, interval=5, max_wait=12 * 60 * 60):
    """Retry a busy component after its process exits, without holding locks.

    Android owns the Updates terminal's lifetime. This bounded watcher is
    cancellable and does not prevent opening other shell tabs; after an OS
    termination the journal is retried on the next app launch.
    """
    result = run_install(base, ['all'], update=True)
    deadline = time.monotonic() + max_wait
    while time.monotonic() < deadline:
        state = load_state()['tools']
        busy = [name for name, record in state.items()
                if record.get('status') == 'deferred' and
                record.get('operation') == 'update' and
                'active process' in record.get('reason', '').lower()]
        if not busy:
            return result
        ready_to_retry = [name for name in busy
                          if not (_busy(name) or (name in ('mcp', 'global-config', 'rea') and _busy('opencode')))]
        if not ready_to_retry:
            time.sleep(interval)
            continue
        base.log('[RESUME] Processes exited: ' + ', '.join(ready_to_retry))
        result = run_install(base, ready_to_retry, update=True)
    base.log('[DEFERRED] Busy components remain; automatic retry will run next launch')
    return 1


def resolve_rollback(base, name, *, confirmation):
    """Manual recovery only, with an exact one-time user confirmation."""
    if confirmation != 'RESTORE ' + name:
        raise base.InstallError('Exact RESTORE confirmation is required')
    base.host_arch(); base.ubuntu_os_release()
    if not managed_guest():
        raise base.InstallError('Cannot restore an unmanaged Ubuntu')
    with exclusive():
        state = load_state()
        record = state['tools'].get(name, {})
        if record.get('status') != 'conflict':
            raise base.InstallError('No unresolved rollback conflict for ' + name)
        if not record.get('snapshot'):
            raise base.InstallError('No verified rollback snapshot for ' + name +
                                    '; current files are preserved. Choose KEEP, then repair manually.')
        backup = Path(record['snapshot'])
        if name in GO_TOOLS:
            _restore_go_conflict(base, name, backup)
        elif not _restore(base, name, backup, confirmed=True):
            raise base.InstallError('Snapshot could not be restored')
        valid = check_component(name, base)
        state['tools'][name] = {'status': 'ready' if valid else 'failed',
                                'recovered_at': timestamp(),
                                'snapshot': str(backup)}
        if name in GO_TOOLS and valid:
            state['tools'][name]['sha256'] = _file_digest(base.PREFIX/'go-tools/bin'/name)
        save_state(state)
        if name in GO_TOOLS:
            _clear_go_journal(name)
        log_event('MANUAL_ROLLBACK', name, 'Explicitly approved by interactive user')
        return 0 if valid else 1


def _restore_go_conflict(base, name, backup):
    """Explicitly requested restore. Preserve the rejected binary as evidence."""
    if name not in GO_TOOLS:
        raise base.InstallError('Not a managed Go component')
    backup_root = (STATE_DIR/'rollback-go').resolve()
    if (backup.is_symlink() or not backup.is_file() or
            backup.parent.resolve() != backup_root):
        raise base.InstallError('Go rollback backup missing or outside managed storage')
    journal = _read_go_journal(name)
    if journal is not None and (journal.get('backup') != str(backup) or
                               journal.get('old_sha256') != _file_digest(backup)):
        raise base.InstallError('Go backup failed integrity verification')
    target = base.PREFIX/'go-tools/bin'/name
    if (target.is_symlink() or not target.is_file() or _busy(name)):
        raise base.InstallError('Go component changed type or is still running; refusing restore')
    previous_digest = _file_digest(target)
    displaced = backup.with_name(backup.name + '.user-preserved-' + str(time.time_ns()))
    staged = target.with_name('.rtools-restore-' + name + '-' + str(time.time_ns()))
    try:
        shutil.copy2(backup, staged, follow_symlinks=False)
        if (target.is_symlink() or not target.is_file() or
                _file_digest(target) != previous_digest):
            raise RollbackConflict('Go executable changed during approved restore')
        os.replace(target, displaced)
        try:
            os.replace(staged, target)
        except OSError:
            os.replace(displaced, target)
            raise
    finally:
        staged.unlink(missing_ok=True)


def keep_conflict(base, name, *, confirmation):
    """Explicitly retain conflicting files; never auto-retry this component."""
    if confirmation != 'KEEP ' + name:
        raise base.InstallError('Exact KEEP confirmation is required')
    base.host_arch(); base.ubuntu_os_release()
    if not managed_guest():
        raise base.InstallError('Cannot change an unmanaged Ubuntu')
    with exclusive():
        state = load_state()
        record = state['tools'].get(name, {})
        if record.get('status') != 'conflict':
            raise base.InstallError('No unresolved rollback conflict for ' + name)
        state['tools'][name] = {**record, 'status': 'paused',
                                'reason': 'User chose to preserve current files; manual repair required',
                                'user_decision_at': timestamp()}
        save_state(state)
        log_event('USER_KEEP', name, 'Current files preserved; automatic repairs suspended')
        return 0


def probe_components(base):
    """Safe local version/file probes. Unknown capabilities stay UNVERIFIED.

    Never scan public networks, introspect user projects or guess support from
    executable existence. In particular, a successful --version is not proof
    that kernel-dependent PRoot features will function on Android.
    """
    checks = {
        'opencode': [str(base.opencode_v2_binary()), '--version'],
        'rea': ['rea', '--version'],
        'jadx': ['jadx', '--version'],
        'ffuf': ['ffuf', '-V'],
        'radare2': ['r2', '-v'],
        'file': ['file', '/etc/os-release'],
        'nmap': ['nmap', '--version'],
        'tshark': ['tshark', '--version'],
        'git': ['git', '--version'],
        'adb': ['adb', 'version'],
        'apktool': ['apktool', '--version'],
        'yara': ['yara', '--version'],
        'sqlite': ['sqlite3', '--version'],
        'curl': ['curl', '--version'],
        'jq': ['jq', '--version'],
        'ripgrep': ['rg', '--version'],
        'python-venv': ['python3', '--version'],
        'backup-crypto': ['gpg', '--version'],
        'binutils': ['readelf', '--version'],
    }
    failed = []
    for name in base.TOOLS:
        if name in ('global-config', 'mcp'): continue
        if not check_component(name, base):
            continue  # doctor() reports uninstalled components separately.
        if name not in checks:
            status, note = tool_capability(name)
            base.log('[UNVERIFIED] ' + name + ': no safe universal smoke probe; ' + note)
            continue
        try:
            result = subprocess.run(checks[name], capture_output=True, text=True,
                                    timeout=12, check=False)
            if result.returncode == 0:
                base.log('[PASS SMOKE] ' + name + ' (version/command only; Android PRoot features unverified)')
            else:
                base.log('[FAIL SMOKE] ' + name + ': exit ' + str(result.returncode))
                failed.append(name)
        except (OSError, subprocess.TimeoutExpired) as exc:
            failed.append(name)
            base.log('[FAIL SMOKE] ' + name + ': ' + redact(exc))
    return failed


def probe_safe_samples(base):
    """Execute local, harmless fixture tests; never scan remote targets."""
    tests = {
        'sqlite': (['sqlite3', ':memory:', 'select 42;'], '42'),
        'jq': (['jq', '-n', '42'], '42'),
    }
    errors = []
    for component, (argv, expected) in tests.items():
        if not check_component(component, base): continue
        try:
            output = subprocess.run(argv, check=False, timeout=12,
                                    capture_output=True, text=True)
            if output.returncode == 0 and output.stdout.strip() == expected:
                base.log('[PASS SAMPLE] ' + component)
            else:
                base.log('[FAIL SAMPLE] ' + component + ': safe fixture check failed')
                errors.append(component)
        except (OSError, subprocess.TimeoutExpired) as error:
            base.log('[FAIL SAMPLE] ' + component + ': ' + redact(type(error).__name__))
            errors.append(component)
    return errors


def probe_mcp_runtime(base):
    """Best-effort MCP list; registration is not proof of live MCP transport."""
    if not global_config_is_ready(base):
        base.log('[UNVERIFIED MCP] Configuration or required entrypoint missing')
        return
    executable = base.opencode_v2_binary()
    if base.opencode_v2_version() is None:
        base.log('[UNVERIFIED MCP] OpenCode binary unavailable')
        return
    try:
        result = subprocess.run([str(executable), 'mcp', 'list'],
                                capture_output=True, text=True, timeout=18, check=False)
        if result.returncode:
            base.log('[UNVERIFIED MCP] list command exit=' + str(result.returncode) +
                     '; authorize services and inspect with OpenCode /mcps')
        else:
            base.log('[PASS MCP] OpenCode MCP list command executed; individual transport/auth unverified')
    except (OSError, subprocess.TimeoutExpired):
        base.log('[UNVERIFIED MCP] OpenCode could not list MCP services in time')


def probe_public_api(base):
    """Only public provider model catalogs; no auth or active target scanning."""
    import urllib.error
    import urllib.request
    for ident, (_, url, _) in CUSTOM_PROVIDERS.items():
        try:
            request = urllib.request.Request(url.rstrip('/') + '/models', method='GET',
                                             headers={'User-Agent': 'RTools-Doctor/1.0'})
            with urllib.request.urlopen(request, timeout=6) as response:
                base.log('[PASS API] ' + ident + ': HTTP ' + str(response.status) + ' (public endpoint only)')
        except urllib.error.HTTPError as error:
            if error.code in (401, 403):
                base.log('[UNVERIFIED API] ' + ident + ': reachable; authentication required')
            else:
                base.log('[UNVERIFIED API] ' + ident + ': HTTP ' + str(error.code))
        except (OSError, TimeoutError, ValueError) as error:
            base.log('[UNVERIFIED API] ' + ident + ': network unavailable (' + redact(type(error).__name__) + ')')


def doctor(base):
    state = managed_status(base)
    errors = []
    # Report every absent or broken required component. A missing journal
    # record or skipped install is not proof that the package is healthy.
    active = active_tools(base)
    agent_selected = 'global-config' in active
    for name in active:
        item = state.get('tools', {}).get(name, {})
        if item.get('status') != 'ready' or not check_component(name, base):
            errors.append(name)
    if not agent_selected:
        base.log('[SKIPPED] AI agent configuration is not selected')
    elif not global_config_is_ready(base):
        errors.append('global-config / agents / MCP entrypoints')
    else:
        base.log('[CONFIG OK] 10 global agents; 7 MCP servers + Context-mode plugin')
        base.log('[UNVERIFIED] MCP transport and OAuth: start OpenCode and run /mcps')
        base.log('[UNVERIFIED] AI providers: authenticate manually through /connect')
    errors.extend(probe_components(base))
    errors.extend(probe_safe_samples(base))
    if os.environ.get('RTOOLS_OFFLINE_BOOT') == '1':
        base.log('[UNVERIFIED] Offline bootstrap: remote MCP transports and provider endpoints not contacted')
    elif agent_selected:
        probe_mcp_runtime(base)
        probe_public_api(base)
    base.log('Doctor: ' + ('PASS (local checks; provider auth not tested)' if not errors else 'FAILED ' + ', '.join(errors)))
    return 1 if errors else 0


def migrate(base):
    """Never modify an existing Ubuntu until a verified backup and explicit consent."""
    if not sys.stdin.isatty():
        raise base.InstallError('Migration requires an interactive terminal')
    from rtools_backup import wizard, BackupError
    print('Existing Ubuntu will NOT be migrated automatically.')
    try:
        archive = wizard(migration=True)
    except BackupError as error:
        raise base.InstallError(redact(error)) from error
    print('Verified archive: ' + str(archive))
    print('Existing projects and OpenCode configuration are retained.')
    if input('Authorize manual migration? Type MIGRATE: ').strip() != 'MIGRATE':
        print('Backup retained; environment unchanged.')
        return 0
    marker = Path('/var/lib/rtools/rtools-first-run')
    if marker.is_symlink() or marker.parent.is_symlink():
        raise base.InstallError('Unsafe migration marker path')
    marker.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not marker.exists():
        with marker.open('x', encoding='utf-8') as out:
            out.write('RTOOLS_MANUAL_MIGRATION_2026\n')
    log_event('manual-migration', 'ubuntu', 'Backup verified and user explicitly approved migration')
    return run_install(base, ['all'])


def backup_command(base, args):
    """Backups are always interactive for creation/deletion; no implicit cleanup."""
    from rtools_backup import BackupError, wizard, destination_for, inventory, delete, verify, ARCHIVE_RE
    command = args[0] if args else 'menu'
    try:
        if command in ('create', 'menu'):
            archive = wizard()
            log_event('backup-created', 'ubuntu', archive.name)
            return 0
        if command in ('list', 'delete', 'verify', 'export'):
            if command == 'export':
                if len(args) != 2 or not ARCHIVE_RE.fullmatch(args[1]):
                    raise BackupError('Usage: rtools backup export ARCHIVE_NAME')
                archive = destination_for('private') / args[1]
                if not archive.is_file() or archive.is_symlink():
                    raise BackupError('Archive not available in private staging')
                print('\033]7701;rtools-backup-export/' + archive.name + '\007', end='', flush=True)
                print('Choose Android SAF destination when prompted; archive remains in private storage')
                return 0
            dest = destination_for(args[1] if len(args) >= 2 else 'private')
            if command == 'list':
                for path, size, when in inventory(dest):
                    print(f'{when:%Y-%m-%d %H:%M}  {size:>14,} B  {path.name}')
                return 0
            if len(args) < 3 or not ARCHIVE_RE.fullmatch(args[2]):
                raise BackupError('Usage: rtools backup ' + command + ' private|shared ARCHIVE_NAME')
            name = args[2]
            if command == 'verify':
                password = getpass.getpass('Backup password: ') if name.endswith('.gpg') else None
                print('Verified entries: ' + str(verify(dest / name, password=password)))
                return 0
            if command == 'delete':
                if not sys.stdin.isatty():
                    raise BackupError('Deletion requires an interactive terminal')
                confirmation = input('Type DELETE ' + name + ': ')
                delete(dest, name, confirmation=confirmation)
                log_event('backup-deleted', 'ubuntu', name)
                return 0
        raise BackupError('Usage: rtools backup [create|list|verify|delete|export]')
    except BackupError as error:
        raise base.InstallError(redact(error)) from error


def menu(base):
    if not sys.stdin.isatty(): raise base.InstallError('Interactive menu requires a terminal')
    def rollback_menu():
        state = load_state()['tools']
        conflicts = [name for name, record in state.items() if record.get('status') == 'conflict']
        if not conflicts:
            print('No unresolved rollback conflicts')
            return
        print('Conflicts: ' + ', '.join(sorted(conflicts)))
        name = input('Component to restore (leave empty to cancel): ').strip()
        if name not in conflicts:
            print('Cancelled; no changes made')
            return
        print('KEEP preserves all current files and pauses automatic repair. '
              'RESTORE replaces the managed binary or directory from its saved snapshot, '
              'potentially overwriting recent changes. The rejected version is retained.')
        confirmation = input('Type KEEP ' + name + ' or RESTORE ' + name + ': ').strip()
        if confirmation == 'KEEP ' + name:
            keep_conflict(base, name, confirmation=confirmation)
        elif confirmation == 'RESTORE ' + name:
            resolve_rollback(base, name, confirmation=confirmation)
        else:
            print('Cancelled; no changes made')

    actions = {'1':lambda:managed_status(base), '2':lambda:doctor(base),
               '3':lambda:retry(base), '4':lambda:run_install(base, ['all'], update=True),
               '5':lambda:migrate(base), '6':lambda:print((LOG_DIR/'events.log').read_text()[-12000:] if (LOG_DIR/'events.log').exists() else 'No logs'),
               '7':rollback_menu,
               '8':lambda:backup_command(base, ['create']),
               '9':lambda:backup_command(base, ['list', 'private']),
               's':lambda:select_command(base, [])}
    while True:
        print('\nRTools Management\n1 Status   2 Doctor   3 Install missing\n4 Update   5 Backup/migration   6 Logs   7 Resolve rollback conflict\n8 Create backup   9 List private backups\nS Select tools   0 Exit')
        answer = input('> ').strip().lower()
        if answer == '0': return 0
        if answer not in actions: print('Unknown action'); continue
        try: actions[answer]()
        except Exception as error: print('ERROR: ' + redact(error))
