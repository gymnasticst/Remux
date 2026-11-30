#!/usr/bin/env python3
# TERMAI_RETOOLS_MANAGED_V1
"""User-approved, resumable RE tool installation for ARM64 PRoot guests.

Ubuntu 24.04 ARM64 only; no destructive changes to an existing rootfs or dpkg database.
Official sources only; GitHub SHA-256 release digests verified when published.
"""
from __future__ import annotations
import hashlib
import contextlib
import threading
import json
import os
from pathlib import Path
import re
import signal
import shlex
import shutil
import stat
import subprocess
import sys
import tarfile
import datetime as dt
import tempfile
import types
import urllib.request
import zipfile
# Tests and direct-file imports must resolve the adjacent managed runtime as well.
if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
import retools_managed as managed

PREFIX = Path(os.environ.get("RTOOLS_PREFIX", "/usr/local/share/rtools"))
NPM = Path(os.environ.get("RTOOLS_NPM_PREFIX", "/usr/local"))
# Isolated from any legacy npm 'opencode-ai' executable in /usr/local/bin.
OPENCODE_V2_HOME = PREFIX / 'opencode-v2'

# Lightweight package-managed utilities first; large archives (Ghidra) last.
TOOLS = ("terminal-shell", "apktool", "adb", "apksigner", "opencode", "rea", "jadx", "nuclei", "kuna", "electron", "ghidra",
         *managed.CANDIDATES.keys(), *managed.GO_TOOLS.keys(), *managed.OTHER_TOOLS, "mcp", "global-config")
UA = "RTools-RETools/0.2.5 (https://rea.tools)"
PROFILE = Path("/etc/profile.d/rtools-path.sh")
WORKSPACE = Path(os.environ.get("RTOOLS_WORKSPACE", "/root/rtools-lab"))
GHIDRA_TAG = "Ghidra_12.1.4_build"  # compatible with REA bridge, Java 21
# Official release checksum in NationalSecurityAgency/ghidra GitHub release notes.
GHIDRA_SHA256 = "ddac49f903da9d5bac833e5cc79395098b9c33cfd3279be5f31bd00387d2d4db"
# REA v6.x explicitly requires this older upstream JAR, not plain jadx CLI.
JADX_MCP_FILE = "jadx-headless-mcp-0.7.1-all.jar"
JADX_MCP_URL = "https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.7.1/" + JADX_MCP_FILE
JADX_MCP_SHA256 = "6e5eacf500b64292bfb73c49797c1958f6ee44646e43e868039ae7feb573ff75"
# Google SDK repository2-3.xml, Build-Tools 35.0.1 (Linux): publisher SHA-1.
# The Java apksigner JAR is platform-independent. Other SDK binaries in this
# archive are x86_64 and MUST NOT be installed as Android ARM64 utilities.
APKSIGNER_SDK_URL = "https://dl.google.com/android/repository/build-tools_r35.0.1_linux.zip"
APKSIGNER_SDK_SHA1 = "e009a9b188cfeb1d2b4c318ab5cb4f1ddc368861"
APKSIGNER_JAR = "apksigner.jar"



class InstallError(Exception):
    pass


class AptUnavailable(InstallError):
    """Stop only APT-dependent steps after the first package-manager failure."""
    pass

def log(s):
    """Render a readable terminal status while keeping errors discoverable."""
    message = managed.redact(s)
    if os.environ.get('RTOOLS_COMPACT') == '1':
        if message.startswith('+ '):
            return  # The command and its complete stdout go to commands.log.
        if message.startswith(('  SHA-256:', 'Using cached', 'Downloaded ')):
            return
        if message.startswith('  ') and 'MiB' in message:
            # Downloads have genuine byte-based progress; never invent a percent.
            output = '\r\033[2K\033[31m' + message.strip()[:65] + '\033[0m'
            print(output, end='', flush=True)
            return
        print('\r\033[2K' + message, flush=True)
    else:
        print(message, flush=True)


_command_context = threading.local()


@contextlib.contextmanager
def command_scope(component):
    """Keep parallel tool logs separate, without changing shared subprocess state."""
    previous = getattr(_command_context, 'component', None)
    _command_context.component = component
    try:
        yield
    finally:
        _command_context.component = previous


def compact_output(command, cwd=None, env=None):
    """Capture noisy compilers/APT to diagnostics; show concise live stage names.

    No fabricated per-command percentages. The overall progress is emitted by
    the managed installation loop only after successful component verification.
    """
    log_dir = managed.LOG_DIR
    if log_dir.is_symlink():
        raise InstallError('Refusing symlinked installer log directory')
    log_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(log_dir, 0o700)
    component = getattr(_command_context, 'component', None)
    logfile = log_dir / (f'commands-{component}.log' if component else 'commands.log')
    if logfile.is_symlink():
        raise InstallError('Refusing symlinked command log')
    # Persist full output even when the terminal is showing compact status.
    from collections import deque
    last_errors = deque(maxlen=8)
    root_error = None
    flags = os.O_APPEND | os.O_CREAT | os.O_WRONLY | getattr(os, 'O_NOFOLLOW', 0)
    fd = os.open(logfile, flags, 0o600)
    with os.fdopen(fd, 'a', encoding='utf-8') as report:
        report.write('\n$ ' + managed.redact(' '.join(str(x) for x in command)) + '\n')
        report.flush()
        # This command owns a separate process group. If the installation
        # is cancelled, stop ONLY the child group spawned by this installer;
        # never signal Android terminal sessions or a user's OpenCode process.
        proc = subprocess.Popen([str(x) for x in command], cwd=cwd, env=env,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, encoding='utf-8', errors='replace', bufsize=1,
                                start_new_session=True)
        assert proc.stdout is not None
        seen = ''
        try:
            for line in proc.stdout:
                report.write(managed.redact(line))
                report.flush()
                clean = managed.redact(re.sub(r'\x1b\[[0-9;]*[A-Za-z]', '', line).strip())
                # Show actionable errors, plus the current compiler task.
                if clean.startswith(('> Task :', 'Downloading ', 'Setting up ', 'Unpacking ')):
                    stage = clean.removeprefix('> Task :')
                    if stage != seen:
                        seen = stage
                        print('\r\033[2K\033[1;31m  ↳ ' + stage[:62] + '\033[0m', end='', flush=True)
                elif re.search(r'(^|\s)(ERROR|FAILED|error:|fatal:|dpkg:|E:)', clean, re.I):
                    last_errors.append(clean[:300])
                    if (root_error is None or 'dpkg-statoverride:' in clean):
                        if (('error creating new backup file' in clean or
                             'dpkg-statoverride:' in clean or
                             'error processing package' in clean or
                             'subprocess returned error' in clean) and
                            'dependency problems prevent configuration' not in clean):
                            root_error = clean[:450]
                    print('\r\033[2K\033[31m  ! ' + clean[:95] + '\033[0m', flush=True)
        except BaseException:
            # APT/Gradle/Go may launch helper subprocesses. A Ctrl+C sent to
            # the installer must not leave its own abandoned helpers running.
            # Never send a signal to any process that we did not create.
            if proc.poll() is None:
                try:
                    os.killpg(proc.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                except OSError:
                    proc.terminate()  # Android PRoot may restrict process groups.
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    if proc.poll() is None:
                        try:
                            os.killpg(proc.pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                        except OSError:
                            proc.kill()
                    proc.wait()
            raise
        finally:
            proc.stdout.close()
        result = proc.wait()
        if seen and not result:
            # Finish the status line once, rather than filling scrollback with
            # hundreds of nearly identical Gradle/Ghidra task notifications.
            print(flush=True)
        if result:
            raise subprocess.CalledProcessError(result, [str(x) for x in command],
                                                output=' | '.join(([root_error] if root_error else []) + list(last_errors)))


def run(cmd, **kwargs):
    command = [str(x) for x in cmd]
    if (os.environ.get('RTOOLS_COMPACT') == '1' or getattr(_command_context, 'component', None)) and not kwargs.get('capture_output') and not kwargs.get('stdin'):
        return compact_output(command, cwd=kwargs.get('cwd'), env=kwargs.get('env'))
    log('+ ' + ' '.join(command))
    subprocess.run(command, check=True, **kwargs)

def cmd_exists(name):
    return shutil.which(name) is not None

def host_arch():
    import platform
    arch = platform.machine().lower()
    if arch not in ("aarch64", "arm64"):
        raise InstallError(f"This auto-installer supports Linux ARM64 only (found {arch}).")

def get_json(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/vnd.github+json"}), timeout=45) as response:
        return json.load(response)

def _existing_directory(path):
    directory = Path(path)
    while not directory.exists():
        parent = directory.parent
        if parent == directory:
            raise InstallError(f'Cannot locate storage for {path}')
        directory = parent
    return directory


def check_free_space(path, bytes_needed, reserve=32 * 1024 * 1024):
    """Check real available storage, not an arbitrary size cap per tool."""
    remaining = shutil.disk_usage(_existing_directory(path)).free
    if remaining < bytes_needed + reserve:
        raise InstallError(
            f'Insufficient space at {path}: need at least '
            f'{(bytes_needed + reserve) / (1024 * 1024):.1f} MiB, '
            f'available {remaining / (1024 * 1024):.1f} MiB. '
            'Free storage and run `rtools retry`; no user files were deleted.'
        )
    return remaining


def download(url, dest, digest=None, max_bytes=None):
    """Download with visible progress and HTTP Range resume.

    Only a full completed, digest-checked file becomes the final archive. A
    partial download is kept for the next run after a network interruption.
    """
    if not url.startswith("https://"):
        raise InstallError("Only HTTPS downloads are permitted")
    dest.parent.mkdir(parents=True, exist_ok=True)
    staging = dest.with_name(dest.name + ".partial")
    provenance = dest.with_name(dest.name + ".partial.url")
    if staging.is_symlink() or provenance.is_symlink():
        raise InstallError("Unsafe download staging path")
    if provenance.exists() and provenance.read_text() != url:
        staging.unlink(missing_ok=True)
    provenance.write_text(url)
    previous = staging.stat().st_size if staging.exists() else 0
    if max_bytes is not None and previous > max_bytes:
        raise InstallError("Existing partial download exceeds explicit safety limit")
    headers = {"User-Agent": UA}
    if previous:
        headers["Range"] = f"bytes={previous}-"
        log(f"Resuming {dest.name} from {previous / (1024 * 1024):.1f} MiB")
    request = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(request, timeout=75) as response:
        status = getattr(response, "status", response.getcode())
        content_range = response.headers.get("Content-Range", "")
        if previous and status == 206:
            match = re.fullmatch(r"bytes (\d+)-(\d+)/(\d+|\*)", content_range)
            if not match or int(match.group(1)) != previous:
                raise InstallError("Server returned an inconsistent resume range")
            full_size = int(match.group(3)) if match.group(3) != "*" else None
            mode = "ab"
        else:
            if previous:
                log("Server does not support resume; restarting the archive safely")
            previous = 0
            content_length = response.headers.get("Content-Length")
            full_size = int(content_length) if content_length and content_length.isdigit() else None
            mode = "wb"
        if max_bytes is not None and full_size is not None and full_size > max_bytes:
            raise InstallError("Archive exceeds explicit safety limit")
        if full_size is not None:
            check_free_space(staging.parent, max(0, full_size - previous))
        sha = hashlib.sha256()
        if previous:
            with staging.open("rb") as existing:
                for chunk in iter(lambda: existing.read(1024 * 1024), b""):
                    sha.update(chunk)
        done = previous
        report_at = done
        with staging.open(mode) as out:
            while True:
                chunk = response.read(256 * 1024)
                if not chunk:
                    break
                done += len(chunk)
                if max_bytes is not None and done > max_bytes:
                    raise InstallError("Archive exceeds explicit safety limit")
                if (done - previous) % (16 * 1024 * 1024) < len(chunk):
                    check_free_space(staging.parent, 0)
                sha.update(chunk)
                out.write(chunk)
                if done - report_at >= 4 * 1024 * 1024:
                    report_at = done
                    suffix = f" / {full_size / (1024 * 1024):.1f} MiB ({done / full_size:.0%})" if full_size else ""
                    log(f"  {dest.name}: {done / (1024 * 1024):.1f} MiB{suffix}")
    if full_size is not None and done != full_size:
        raise InstallError(f"Incomplete download: {done} of {full_size} bytes; retry to resume")
    actual = sha.hexdigest()
    if digest and actual.lower() != digest.lower():
        staging.unlink(missing_ok=True)
        provenance.unlink(missing_ok=True)
        raise InstallError("SHA-256 of downloaded archive does not match the official checksum")
    if not digest:
        log(f"  SHA-256: {actual} (publisher provided no digest; TLS-only provenance)")
    os.replace(staging, dest)
    provenance.unlink(missing_ok=True)
    log(f"Downloaded {dest.name}: {done / (1024 * 1024):.1f} MiB")
    return actual

def latest_release(repo, tag=None):
    path = f"https://api.github.com/repos/{repo}/releases/" + (f"tags/{tag}" if tag else "latest")
    return get_json(path)

def find_asset(release, predicate):
    matches = [a for a in release.get("assets", []) if predicate(a.get("name", ""))]
    if len(matches) != 1:
        raise InstallError(f"Expected one compatible release asset, found {len(matches)}: {[a['name'] for a in matches]}")
    return matches[0]

def download_cached(url, basename, digest=None):
    """Keep verified downloads and resumable .partial files outside temporary dirs."""
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,180}", basename):
        raise InstallError("Unexpected archive filename")
    cache = PREFIX / '.downloads'
    if cache.is_symlink():
        raise InstallError("Refusing symlinked download cache")
    cache.mkdir(parents=True, exist_ok=True)
    key = hashlib.sha256(url.encode('utf-8')).hexdigest()[:16]
    dest = cache / f"{key}-{basename}"
    if dest.is_symlink():
        raise InstallError("Refusing symlinked cached archive")
    if dest.exists():
        if digest:
            sha = hashlib.sha256()
            with dest.open('rb') as content:
                for block in iter(lambda: content.read(1024 * 1024), b''):
                    sha.update(block)
            if sha.hexdigest().lower() != digest.lower():
                log('Cached archive checksum mismatch, redownloading')
                dest.unlink()
        if dest.exists():
            log(f"Using cached {basename} ({dest.stat().st_size / (1024 * 1024):.1f} MiB)")
            return dest
    download(url, dest, digest=digest)
    return dest

def download_asset(asset):
    digest = asset.get("digest", "") or ""
    digest = digest[7:] if digest.startswith("sha256:") else None
    # GH release API may omit the digest even when release notes publish one.
    if asset.get('name', '').startswith('ghidra_12.1.4_PUBLIC_'):
        digest = GHIDRA_SHA256
    log(f"Downloading {asset['name']} from official release")
    return download_cached(asset['browser_download_url'], asset['name'], digest=digest)

def safe_part(name):
    p = Path(name.replace('\\', '/'))
    if p.is_absolute() or any(x in ("", ".", "..") for x in p.parts) or ":" in p.parts[0]:
        raise InstallError(f"Unsafe archive member: {name!r}")
    return p

def unzip_safe(archive, out):
    out.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as z:
        members = z.infolist()
        if len(members) > 200_000: raise InstallError("Too many archive members")
        total = sum(x.file_size for x in members)
        check_free_space(out, total)
        for item in members:
            name = item.filename.rstrip('/')
            if not name: continue
            rel = safe_part(name)
            mode = item.external_attr >> 16
            if stat.S_ISLNK(mode): raise InstallError("Archive contains symbolic links")
            target = out / rel
            if item.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            with z.open(item) as src, target.open('wb') as dst: shutil.copyfileobj(src, dst)
            if mode & 0o111: target.chmod(0o755)

def tar_safe(archive, out):
    out.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive, "r:*") as t:
        members = t.getmembers()
        if len(members) > 200_000: raise InstallError("Too many archive members")
        check_free_space(out, sum(m.size for m in members if m.isfile()))
        root = out.resolve()
        links = []
        for m in members:
            rel = safe_part(m.name.rstrip("/"))
            target = out / rel
            if m.isdev() or m.isfifo(): raise InstallError("Special archive file forbidden")
            if m.issym() or m.islnk():
                # Official Node.js archives use relative npm/npx symlinks.
                # Permit only links resolving wholly inside the extraction tree.
                link_value = m.linkname
                if not link_value or Path(link_value).is_absolute():
                    raise InstallError("Absolute archive symlink forbidden")
                resolved = ((out / link_value) if m.islnk() else (target.parent / link_value)).resolve()
                if not resolved.is_relative_to(root):
                    raise InstallError("Archive link escapes extraction directory")
                links.append((m, target, link_value))
                continue
            if m.isdir(): target.mkdir(parents=True, exist_ok=True)
            elif m.isfile():
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.parent.resolve().is_relative_to(root) is False:
                    raise InstallError("Archive writes through symlink")
                with t.extractfile(m) as src, target.open("wb") as dst: shutil.copyfileobj(src, dst)
                if m.mode & 0o111: target.chmod(0o755)
        for m, target, link_value in links:
            target.parent.mkdir(parents=True, exist_ok=True)
            if m.issym(): target.symlink_to(link_value)
            elif m.islnk(): os.link(out / link_value, target)

def atomic_dir(source, target, *, replace_managed=False, baseline=None):
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.is_symlink(): raise InstallError(f"Refusing to replace symlink: {target}")
    if target.exists():
        if not replace_managed:
            log(f"Existing installation preserved: {target}")
            return
        if baseline is None or managed._tree_fingerprint(target.parent) != baseline:
            raise managed.RollbackConflict('Managed component changed during download: ' + str(target))
        # Preserve the old binary tree outside its managed component directory.
        # Otherwise rollback would mistake that retained copy for a user file.
        displaced = target.parent.parent / (
            '.rtools-previous-' + target.parent.name + '-' + target.name +
            '-' + str(os.getpid()) + '-' + str(__import__('time').time_ns()))
        if displaced.exists() or displaced.is_symlink():
            raise InstallError('Previous version already preserved; manual recovery required: ' + str(displaced))
        os.replace(target, displaced)
        try:
            os.replace(source, target)
        except OSError:
            os.replace(displaced, target)
            raise
        managed.record_atomic_swap(target.parent.name,
                                   managed._tree_fingerprint(target.parent))
        return
    os.replace(source, target)

def ubuntu_os_release(path=Path('/etc/os-release')):
    """Check the actual guest identity, never infer Ubuntu merely from APT.

    ID_LIKE=debian is valid on Ubuntu; ID=debian is not. The check happens
    before every package operation and before any download or filesystem write
    triggered by the complete installer.
    """
    try:
        value = path.read_text(encoding='utf-8')
    except OSError as exc:
        raise InstallError(f'Cannot determine Ubuntu guest from {path}: {exc}') from exc
    pairs = {}
    for line in value.splitlines():
        if '=' not in line or line.lstrip().startswith('#'): continue
        key, raw = line.split('=', 1)
        pairs[key.strip()] = raw.strip().strip('\"\'')
    if pairs.get('ID') != 'ubuntu' or pairs.get('VERSION_ID') != '24.04':
        raise InstallError(f"RTools auto-install supports Ubuntu 24.04 only (found {pairs.get('ID', 'unknown')} {pairs.get('VERSION_ID', 'unknown')})")
    return pairs


# PRoot --link2symlink stores backing file *host* paths in intermediate
# symlinks.  From inside a guest a valid host-absolute target might look
# dangling, since the guest sees /.l2s rather than /data/.../rootfs/.l2s.
# Never treat an unresolved guest path alone as proof of corruption.
# Conversely, never suppress a genuinely absent backing file: old PRoot
# versions can lose the source inode on the next hard-link attempt (termux/
# proot#393). The store is read-only here; no automatic re-link/unlink.
def _l2s_backing_file_present(store, target):
    """Verify a backing file by locating it in the guest-visible store.

    No arbitrary host path or symlink is followed: only a single, regular
    file in the *same* trusted store may satisfy this check.
    """
    if not target:
        return False
    host_store = os.environ.get('PROOT_L2S_DIR', '').rstrip('/')
    guest_store = str(store).rstrip('/')
    if os.path.isabs(target):
        prefix = next((value for value in (host_store, guest_store)
                       if value and target.startswith(value + '/')), None)
        if prefix is None:
            return False
        filename = target[len(prefix) + 1:]
    else:
        filename = target
    if (not filename or filename in ('.', '..') or '/' in filename
            or '\\' in filename or not filename.startswith('.l2s.')):
        return False
    backing_file = store / filename
    try:
        # lstat avoids traversing unexpected symlinks in the backing store.
        return backing_file.is_file() and not backing_file.is_symlink()
    except OSError:
        return False


def dpkg_linkstore_check(store=Path('/.l2s')):
    store = Path(store)
    if not store.exists() and not store.is_symlink():
        if os.environ.get('PROOT_L2S_DIR'):
            raise AptUnavailable('Configured PRoot link2symlink store is unavailable; APT paused')
        return True
    if store.is_symlink() or not store.is_dir():
        raise AptUnavailable('Unsafe PRoot link2symlink backing store; APT paused')
    # The older reservation logic can collide with a dangling link or a
    # saturated 0001..0999 suffix namespace. Preserve both safeguards.
    try:
        with os.scandir(store) as entries:
            for entry in entries:
                name = entry.name
                if not name.startswith('.l2s.') or len(name) < 10:
                    continue
                suffix = name[-4:]
                if not suffix.isdecimal():
                    continue
                # Orphan final files are also unsafe: an old PRoot may
                # reuse the same slot and overwrite their contents on link().
                # Final name: .l2s.<basename><slot4>.<linkcount4>.
                stem, dot, count = name.rpartition('.')
                if (dot and len(count) == 4 and count.isdecimal()
                        and len(stem) >= 4 and stem[-4:].isdecimal()
                        and entry.is_file()):
                    intermediate = store / stem
                    if not intermediate.exists() and not intermediate.is_symlink():
                        raise AptUnavailable(
                            'Orphan PRoot link2symlink backing file (' + name[:125] + '); '
                            'APT paused to prevent overwrite of package files. '
                            'Preserve /.l2s and run `rtools dpkg doctor`.')
                if entry.is_symlink():
                    target = os.readlink(entry.path)
                    if not _l2s_backing_file_present(store, target):
                        raise AptUnavailable(
                            'Unverified PRoot link2symlink backing target (' + name[:125] + '); '
                            'APT paused to prevent possible package-file loss. '
                            'Run `rtools dpkg doctor`; do not modify /.l2s manually.')
                if int(suffix) >= 950:
                    raise AptUnavailable(
                        'PRoot link2symlink slot exhaustion risk (' + name[:125] + '). '
                        'APT paused before a possible source-file loss. Do not delete '
                        'the .l2s store; preserve the Ubuntu rootfs and repair PRoot first.')
    except OSError as error:
        raise AptUnavailable('Cannot inspect PRoot link2symlink backing store: '
                             + managed.redact(error)) from error
    return True


def dpkg_filesystem_probe(admin_dir=Path('/var/lib/dpkg')):
    admin_dir = Path(admin_dir)
    if admin_dir.is_symlink() or not admin_dir.is_dir():
        raise AptUnavailable('dpkg administration directory is missing or symlinked; no APT changes made')
    dpkg_linkstore_check()
    source = backup = moved = None
    try:
        fd, name = tempfile.mkstemp(dir=admin_dir, prefix='.rtools-dpkg-probe-')
        source = Path(name)
        with os.fdopen(fd, 'wb') as stream:
            stream.write(b'RTools dpkg file-operation probe\n')
            stream.flush()
            os.fsync(stream.fileno())
        backup = source.with_name(source.name + '-old')
        moved = source.with_name(source.name + '-new')
        os.link(source, backup)
        if backup.read_bytes() != source.read_bytes():
            raise OSError('hard-link probe does not preserve file contents')
        os.replace(source, moved)
        if moved.read_bytes() != backup.read_bytes():
            raise OSError('rename probe changed file contents')
        # Only lstat real metadata, never create hard links to it. In PRoot,
        # link2symlink can move a genuine dpkg inode into /.l2s.
        for filename in ('statoverride', 'status'):
            real = admin_dir / filename
            if real.is_symlink():
                raise OSError('dpkg ' + filename + ' is a symlink; inspect its origin manually')
            if real.exists() and not real.is_file():
                raise OSError('dpkg ' + filename + ' is not a regular file')
        return True
    except OSError as error:
        raise AptUnavailable(
            'PRoot failed disposable dpkg backup link/rename check '
            '(statoverride-old/status-old risk): ' + managed.redact(error) + '. '
            'APT paused without writing package metadata. Use `rtools dpkg doctor`; '
            'do NOT delete dpkg files or use dpkg --force-all.') from error
    finally:
        for path in (source, backup, moved):
            if path is not None:
                try:
                    path.unlink(missing_ok=True)
                except OSError:
                    pass


# Packages with a systemd/D-Bus desktop stack have repeatedly poisoned dpkg
# in rootless Android PRoot. Inspect APT's plan before committing changes.
PROOT_UNSAFE_APT = frozenset({
    'dbus', 'dbus-user-session', 'libpam-systemd', 'systemd', 'systemd-sysv',
    'dconf-service', 'dconf-gsettings-backend', 'default-jre', 'openjdk-21-jre',
})


def apt_plan_guard(names, *, env):
    try:
        plan = subprocess.run(
            ['apt-get', '-s', '-y', 'install', '--no-install-recommends', *names],
            capture_output=True, text=True, timeout=60, check=False, env=env)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise AptUnavailable('Could not simulate APT transaction safely: ' + managed.redact(error)) from error
    if plan.returncode != 0:
        raise AptUnavailable('APT dependency simulation failed; dpkg is unchanged. '
                             + managed.redact((plan.stderr or plan.stdout or '')[:500]))
    planned = {m.group(1).split(':')[0] for line in plan.stdout.splitlines()
               if (m := re.match(r'^Inst\s+([^ ]+)', line))}
    blocked = planned & PROOT_UNSAFE_APT
    if blocked:
        raise InstallError('Unsafe desktop/systemd dependencies in Ubuntu PRoot APT plan: '
                           + ', '.join(sorted(blocked)) + '. This transaction was NOT started. '
                           'Use the headless RTools alternative or inspect `apt-get -s install` manually.')
    return planned


def dpkg_health():
    try:
        return subprocess.run(['dpkg', '--audit'], capture_output=True, text=True,
                              timeout=30, check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise AptUnavailable('Cannot verify dpkg state: ' + managed.redact(error)) from error


def pkg_install(*names):
    ubuntu_os_release()
    if not cmd_exists('apt-get'):
        raise InstallError('Ubuntu apt-get is missing; no other package managers are supported')
    env = dict(os.environ, DEBIAN_FRONTEND='noninteractive', LC_ALL='C')
    # Verify dpkg integrity *before* requesting network updates or modifying
    # package metadata. Never force dpkg recovery or overwrite user config.
    audit = dpkg_health()
    if audit.returncode or audit.stdout.strip():
        details = managed.redact(audit.stdout.strip() or audit.stderr.strip())[:900]
        raise AptUnavailable('dpkg contains incomplete packages; installation paused. '
                             'Inspect with `dpkg --audit` before manual recovery. ' + details)
    if os.environ.get('PROOT_LOADER') or os.environ.get('PROOT_L2S_DIR'):
        dpkg_filesystem_probe()
    marker = PREFIX / '.apt-index-refreshed'
    if not marker.exists():
        try:
            run(['apt-get', 'update'], env=env)
        except subprocess.CalledProcessError as exc:
            raise AptUnavailable('APT repository update failed; inspect commands.log before retry') from exc
        marker.touch()
    # If a package is absent from the configured APT sources (for example,
    # universe is disabled), report that specific issue instead of poisoning
    # subsequent independent APT steps as a generic dpkg failure.
    missing = [name for name in names if not managed.installed_apt_package(name)
               and not managed.apt_package_candidate(name)]
    if missing:
        raise InstallError('Ubuntu package unavailable in enabled APT repositories: '
                           + ', '.join(missing) + '. Verify the Ubuntu 24.04 ARM64 '
                           'sources and enable universe if required. No dpkg changes made.')
    apt_plan_guard(names, env=env)
    try:
        run(['apt-get', '-y', 'install', '--no-install-recommends', *names], env=env)
    except subprocess.CalledProcessError as exc:
        detail = managed.redact(str(exc.output or '')[:400])
        raise AptUnavailable(f'APT failed installing {", ".join(names)} (exit {exc.returncode}). '
                             f'First failure: {detail or "check commands.log"}. '
                             'Further APT packages are deferred. Inspect `dpkg --audit` '
                             'and `/var/log/rtools/commands.log`; recovery needs explicit approval.') from exc

def _verify_google_apksigner_archive(archive):
    # SHA-1 is the digest actually published in Google's SDK repository XML.
    # Reject mismatches before parsing/extracting any archive entry.
    actual = hashlib.sha1()
    with Path(archive).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            actual.update(block)
    if actual.hexdigest() != APKSIGNER_SDK_SHA1:
        if Path(archive).parent == PREFIX / '.downloads':
            Path(archive).unlink(missing_ok=True)  # only our verified cache, never user paths
        raise InstallError('Official Google Build-Tools SHA-1 mismatch; archive discarded')


def install_apksigner():
    """Install only Google's pure-Java signer, not Ubuntu's GUI JRE/D-Bus.

    Pinned SDK Build-Tools 35.0.1. Never run x86_64 tools from its Linux ZIP,
    overwrite /usr/bin/apksigner or mutate the Ubuntu dpkg database directly.
    """
    java_runtime()  # A headless JRE is enough to run Google's pure Java signer.
    target = PREFIX / 'apksigner'
    binary = PREFIX / 'bin/apksigner'
    if not target.exists():
        archive = download_cached(APKSIGNER_SDK_URL, 'build-tools_r35.0.1_linux.zip')
        _verify_google_apksigner_archive(archive)
        with tempfile.TemporaryDirectory(dir=PREFIX) as wd:
            stage = Path(wd) / 'apksigner'
            stage.mkdir()
            with zipfile.ZipFile(archive) as src:
                # Never unpack native SDK executables (they are not ARM64).
                matches = [x for x in src.infolist()
                           if x.filename.endswith('/lib/apksigner.jar') and
                           not x.is_dir() and not stat.S_ISLNK(x.external_attr >> 16)]
                if len(matches) != 1 or src.testzip() is not None:
                    raise InstallError('Official Android SDK archive lacks one valid signer JAR')
                if matches[0].file_size > 32 * 1024 * 1024:
                    raise InstallError('Unexpectedly large Android apksigner JAR')
                with src.open(matches[0]) as source, (stage / APKSIGNER_JAR).open('wb') as dest:
                    shutil.copyfileobj(source, dest)
            if (stage / APKSIGNER_JAR).stat().st_size < 1000:
                raise InstallError('Android apksigner JAR is too small')
            atomic_dir(stage, target)
    jar = target / APKSIGNER_JAR
    if jar.is_symlink() or not jar.is_file():
        raise InstallError('Portable apksigner JAR is absent or unsafe')
    body = ('#!/bin/sh\n# TERMAI_RETOOLS_MANAGED_V1\n'
            'exec java -cp ' + shlex.quote(str(jar)) +
            ' com.android.apksigner.ApkSignerTool "$@"\n')
    try:
        managed._owned_write(binary, body, mode=0o755)
    except (OSError, RuntimeError) as error:
        raise InstallError('User-managed apksigner wrapper preserved: ' + str(error)) from error
    try:
        check = subprocess.run([str(binary), '--version'], check=False,
                               timeout=20, capture_output=True, text=True)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise InstallError('Java apksigner smoke test failed: ' + str(error)) from error
    if check.returncode:
        raise InstallError('Portable apksigner could not start: '
                           + managed.redact((check.stderr or check.stdout)[:300]))
    log('[OK] apksigner: official Google SDK Java tool; Ubuntu GUI/D-Bus avoided')


def java_runtime():
    """Only a Java runtime is needed for SDK apksigner; never pull GUI default-jre.

    Prefer an existing supported runtime (Java 17+) and leave it untouched.
    APT fallback is headless and still passes the dpkg and dependency guards.
    """
    try:
        proc = subprocess.run(['java', '-version'], capture_output=True,
                              text=True, check=False, timeout=15)
        version = (proc.stdout or '') + (proc.stderr or '')
        match = re.search(r'\bversion\s+"(\d+)(?:\.|"|\+)', version)
        if proc.returncode == 0 and match and int(match.group(1)) >= 17:
            return
    except (OSError, subprocess.TimeoutExpired):
        pass
    pkg_install('openjdk-21-jre-headless')
    try:
        verify = subprocess.run(['java', '-version'], capture_output=True,
                                text=True, check=False, timeout=15)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise InstallError('Headless Java runtime could not start after APT installation') from error
    result = (verify.stdout or '') + (verify.stderr or '')
    match = re.search(r'\bversion\s+"(\d+)(?:\.|"|\+)', result)
    if verify.returncode != 0 or not match or int(match.group(1)) < 17:
        raise InstallError('Java 17+ runtime unavailable after headless APT installation; '
                           'check java alternatives and PATH without changing system files')


def java21():
    if cmd_exists("javac"):
        proc = subprocess.run(["javac", "-version"], capture_output=True, text=True)
        version = proc.stdout + proc.stderr
        match = re.search(r"javac\s+(\d+)", version)
        if match and int(match.group(1)) >= 21:
            return
    pkg_install("openjdk-21-jdk-headless")
    if not cmd_exists("javac"):
        raise InstallError("JDK compiler missing after installation")

def install_node():
    target = PREFIX / "node"
    if (target / "bin/node").is_file():
        os.environ["PATH"] = str(target / "bin") + os.pathsep + os.environ.get("PATH", "")
        return
    # Node 24.x LTS, arm64 official binaries, verified by nodejs.org SHASUMS256.txt.
    versions = get_json("https://nodejs.org/dist/index.json")
    matches = [x for x in versions if x.get("version", "").startswith("v24.") and "linux-arm64" in x.get("files", [])]
    if not matches: raise InstallError("No official Node 24 ARM64 release was found")
    v = matches[0]["version"]
    # Use current 24 LTS; REA may require >=24.22.1.
    minor, patch = (int(part) for part in v[1:].split(".")[1:3])
    if (minor, patch) < (22, 1):
        raise InstallError("REA requires Node.js 24.22.1+; no suitable LTS release was found")
    name = f"node-{v}-linux-arm64.tar.xz"
    sums = urllib.request.urlopen(f"https://nodejs.org/dist/{v}/SHASUMS256.txt", timeout=45).read().decode()
    expected = next((l.split()[0] for l in sums.splitlines() if l.split()[-1] == name), None)
    if not expected: raise InstallError("Node archive absent from official SHA256 manifest")
    with tempfile.TemporaryDirectory(dir=PREFIX) as wd:
        d = Path(wd)
        archive = download_cached(f"https://nodejs.org/dist/{v}/{name}", name, expected)
        unpack = d / "unpacked"
        tar_safe(archive, unpack)
        source = unpack / f"node-{v}-linux-arm64"
        if not (source / "bin/node").is_file(): raise InstallError("Node release archive has no node binary")
        atomic_dir(source, target)
    os.environ["PATH"] = str(target / "bin") + os.pathsep + os.environ.get("PATH", "")

def opencode_v2_binary():
    """The only OpenCode binary managed/launched by RTools.

    V1 and V2 are both named `opencode`; never rely on `which opencode` or
    an old global npm installation to identify V2.
    """
    return OPENCODE_V2_HOME / 'bin/opencode'


def opencode_v2_version(binary=None):
    """Return verified V2 version or None; never accept V1 as ready."""
    binary = Path(binary) if binary is not None else opencode_v2_binary()
    if not binary.is_file() or not os.access(binary, os.X_OK):
        return None
    try:
        result = subprocess.run([str(binary), '--version'], capture_output=True,
                                text=True, timeout=15, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if result.returncode:
        return None
    output = (result.stdout or result.stderr).strip()
    match = re.fullmatch(r'(?:opencode\s+)?v?(2\.\d+\.\d+(?:[-+][A-Za-z0-9.-]+)?)',
                         output, flags=re.IGNORECASE)
    return match.group(1) if match else None


def require_opencode_v2():
    binary = opencode_v2_binary()
    if opencode_v2_version(binary) is None:
        raise InstallError('OpenCode V2 is missing or incompatible at ' + str(binary) +
                           '; run rtools install opencode (never use legacy opencode-ai).')
    return binary


def install_opencode():
    """Install only OpenCode V2, isolated from legacy V1 and fail closed.

    An interrupted npm install must never turn an existing CLI into a false
    success. Verify the staged CLI before publishing it at its managed path.
    Do not delete/replace any unknown pre-existing installation or data.
    """
    install_node()
    if opencode_v2_version() is not None:
        return
    if OPENCODE_V2_HOME.is_symlink() or OPENCODE_V2_HOME.exists():
        raise InstallError('Incomplete or incompatible managed OpenCode V2 directory preserved at ' +
                           str(OPENCODE_V2_HOME) + '; inspect it before attempting recovery')
    OPENCODE_V2_HOME.parent.mkdir(parents=True, exist_ok=True)
    npm = PREFIX / 'node/bin/npm'
    # npm 12 blocks lifecycle scripts unless explicitly allowed. The official
    # V2 package needs its postinstall to select its Linux ARM64 binary.
    try:
        npm_version = subprocess.run([str(npm), '--version'], capture_output=True,
                                     text=True, timeout=15, check=True).stdout.strip()
        npm_major = int(npm_version.split('.', 1)[0])
    except (OSError, ValueError, IndexError, subprocess.CalledProcessError,
            subprocess.TimeoutExpired) as exc:
        raise InstallError('Cannot establish npm version for OpenCode V2 installation') from exc
    staging = Path(tempfile.mkdtemp(prefix='.opencode-v2-stage-', dir=OPENCODE_V2_HOME.parent))
    try:
        command = [npm, 'install', '--global', '--prefix', staging]
        if npm_major >= 12:
            command.append('--allow-scripts=@opencode/cli')
        # Never install opencode-ai, never use the V1 binary from PATH.
        command.extend(['--', '@opencode/cli@^2'])
        run(command)
        candidate = staging / 'bin/opencode'
        version = opencode_v2_version(candidate)
        if version is None:
            raise InstallError('Staged @opencode/cli does not execute as OpenCode V2')
        if OPENCODE_V2_HOME.exists() or OPENCODE_V2_HOME.is_symlink():
            raise InstallError('OpenCode V2 target appeared during install; preserving it')
        os.replace(staging, OPENCODE_V2_HOME)
        if opencode_v2_version() is None:
            raise InstallError('OpenCode V2 post-install runtime check failed; run rtools doctor')
    finally:
        if staging.exists():
            shutil.rmtree(staging)


def install_nuclei(*, force=False):
    target = PREFIX / 'nuclei/bin'
    if (target / 'nuclei').is_file() and not force: return
    baseline = managed._tree_fingerprint(target.parent) if force and target.is_dir() else None
    release = latest_release('projectdiscovery/nuclei')
    candidates = [a for a in release.get('assets', []) if re.fullmatch(
        r'nuclei_[0-9][^/]*_linux_arm64\.zip', a.get('name', ''), re.I)]
    if len(candidates) != 1:
        raise InstallError('No official Nuclei Linux ARM64 ZIP was found; check ProjectDiscovery releases')
    with tempfile.TemporaryDirectory(dir=PREFIX) as wd:
        d = Path(wd)
        archive = download_asset(candidates[0])
        unpack = d / 'unpacked'
        unzip_safe(archive, unpack)
        binaries = [x for x in unpack.rglob('nuclei') if x.is_file()]
        if len(binaries) != 1: raise InstallError('Nuclei release has no unique binary')
        binarydir = d / 'bin'
        binarydir.mkdir()
        shutil.copy2(binaries[0], binarydir / 'nuclei')
        (binarydir / 'nuclei').chmod(0o755)
        if force and managed._busy('nuclei'):
            raise InstallError('Nuclei started during update; deferring replacement')
        atomic_dir(binarydir, target, replace_managed=force, baseline=baseline)


AGENT_MARKER = '<!-- TERMAI_OPENCODE_AGENT_MANAGED_V1 -->'
AGENTS_CONTENT = """<!-- TERMAI_OPENCODE_AGENT_MANAGED_V1 -->
# RTools RE Lab — OpenCode v2

This workspace is for analysis of software you own or are authorized to inspect.
Do not assume a tool exists; first use `rtools status` or `command -v TOOL`.

## Tool routing
- First inspect target type and preserve the original. Work from copies. Never overwrite source APKs, binaries or firmware.
- Android APK / DEX: use `jadx` for Java/Kotlin bytecode, `apktool` for resources and smali; correlate findings via REA MCP when available.
- Native ELF / SO: use `kuna` for decompilation; Ghidra / REA for deeper function and cross-reference analysis when the ARM64 decompiler is installed.
- Device or emulator: use `adb` only on devices authorized by the owner. Do not silently install apps, change system settings or export private device data.
- JavaScript / Electron: inspect package metadata, scripts and bundled JavaScript with Node and REA. Running Electron GUIs in PRoot needs a supported display server.
- Web exposure checks: `nuclei` ONLY against explicitly authorized target hosts and scopes; prefer nonintrusive templates, limit concurrency, and ask before active scanning or internet access. Never scan arbitrary addresses.
- Up-to-date docs: consult the `context7` MCP server when available; if unavailable, state that and continue with local evidence.
- Context-mode plugin may compact or manage tool output. Never claim it is active without checking `/ctx-doctor`.
- REA MCP supplies provider-specific analysis tools; choose a provider based on what is actually installed and verify it with `rea doctor --json`.

## Workflow
1. Define the investigation goal, authorization and in-scope files/devices.
2. Check tools, provider versions and files; gather read-only evidence first.
3. Choose the most appropriate tool, not only REA. Record commands and evidence locations.
4. Ask before modifying files, network scans, device interactions, package installation, or running unknown binaries.
5. Report evidence, confidence, reproduction steps, and unknowns. Protect secrets and credentials.

This project configuration is local to this workspace; do not edit user global OpenCode settings.
"""

AGENT_SUB = """---
description: Authorized Android and Linux reverse engineering using REA, Ghidra, JADX, Kuna, Apktool and ADB
mode: subagent
permissions:
  - action: shell
    resource: "*"
    effect: ask
  - action: edit
    resource: "*"
    effect: ask
  - action: external_directory
    resource: "*"
    effect: ask
---

Investigate software whose owner has authorized the analysis. Use REA when a provider is available; otherwise select JADX, Apktool, Kuna or Ghidra explicitly according to file type. Preserve originals. Ask before executing untrusted samples, writing files or contacting devices or network targets. Provide paths, commands and evidence.
"""

AGENT_AUDIT = """---
description: Read-only security triage of files, code and explicitly authorized assets
mode: subagent
permissions:
  - action: shell
    resource: "*"
    effect: ask
  - action: edit
    resource: "*"
    effect: deny
  - action: external_directory
    resource: "*"
    effect: ask
---

Perform read-only analysis. Use Nuclei only for explicitly authorized hosts, with a human confirmation before running a scan. Prioritize code and configuration inspection, identify false positives and never extract secrets. Cite observable evidence.
"""


def managed_write(path, contents):
    path.parent.mkdir(parents=True, exist_ok=True)
    if any(parent.is_symlink() for parent in (path.parent, *path.parent.parents) if parent != Path('/')):
        raise InstallError(f'Symlinked workspace directory forbidden: {path.parent}')
    if path.is_symlink():
        raise InstallError(f'Cannot overwrite symlink: {path}')
    if path.exists():
        if path.read_text() == contents: return
        # Never overwrite user's agent instructions, but do not block REA MCP
        # registration or OpenCode startup just because a user edited AGENTS.md.
        log(f'[WARN] Existing workspace file preserved: {path}')
        return
    # No partial target write and no clobber on a concurrent attempt.
    with path.open('x', encoding='utf-8') as f:
        f.write(contents)


RE_LAB_SKILL = """---
name: rtools-reverse-engineering
description: Use RTools REA MCP, JADX, Ghidra and apktool for authorized evidence-based binary or APK analysis.
compatibility: opencode
---

# RTools Reverse Engineering

For a user-authorized reverse-engineering task, read the project's `AGENTS.md`.
Start with the REA MCP `rea` tool set when available. For APKs, use JADX and
apktool on a copy; for ELF and native objects, use Ghidra or REA's native
provider when its ARM64 decompiler is verified. Kuna is optional and must
be actually installed. Do not claim a provider is available just because a
CLI was downloaded. Record concrete paths, evidence and uncertainty.
Never scan third-party hosts with Nuclei or access devices with ADB without
explicit scope and confirmation. Do not reveal credentials.
This RTools project skill is not REA's official managed skill; its own
`rea doctor --skill` check may still require upstream setup.
"""

def _write_workspace_json(path, desired, register_rea=False):
    """Merge RTools-managed keys without destroying user providers or MCP entries.

    REA's setup wizard tries to edit the global XDG file, which can have broken
    stat metadata under older Android PRoot builds. Project registration avoids
    that dependency completely. Never replace non-regular files or symlinks.
    """
    if path.is_symlink() or (path.exists() and not path.is_file()):
        raise InstallError(f'OpenCode config is not a regular file; preserved: {path}')
    exists = path.exists()
    if exists:
        try:
            content = path.read_text(encoding='utf-8')
            config = json.loads(content)
        except (ValueError, UnicodeError) as exc:
            raise InstallError(f'OpenCode config cannot be safely merged; preserved: {path} ({exc})') from exc
        if not isinstance(config, dict):
            raise InstallError(f'OpenCode config must be a JSON object: {path}')
    else:
        config = {}
        content = None
    config.setdefault('$schema', 'https://opencode.ai/config.json')
    if 'plugins' not in config:
        config['plugins'] = list(desired['plugins'])
    elif isinstance(config['plugins'], list):
        if managed.CONTEXT_MODE_PLUGIN not in config['plugins']:
            config['plugins'].append(managed.CONTEXT_MODE_PLUGIN)
    else:
        raise InstallError('Existing OpenCode plugins setting must be an array; preserved')
    config.setdefault('permissions', list(desired['permissions']))
    if not isinstance(config['permissions'], list):
        raise InstallError('Existing OpenCode permissions setting is not an array; preserved')
    mcp = config.setdefault('mcp', {})
    if not isinstance(mcp, dict):
        raise InstallError('Existing OpenCode mcp setting must be an object; preserved')
    servers = mcp.setdefault('servers', {})
    if not isinstance(servers, dict):
        raise InstallError('Existing OpenCode mcp.servers must be an object; preserved')
    servers.setdefault('context7', desired['mcp']['servers']['context7'])
    if register_rea:
        expected = {
            'type': 'local',
            # Use the installed CLI directly, not a network-fetched latest package.
            'command': [str(NPM / 'bin/rea'), 'mcp'],
            'timeout': 60000,
        }
        available_env = {}
        bridge = PREFIX / 'jadx-mcp' / JADX_MCP_FILE
        if _valid_jadx_bridge(bridge):
            available_env['REA_JADX_MCP_JAR'] = str(bridge)
        kuna = PREFIX / 'kuna/bin/kuna'
        if kuna.is_file() and os.access(kuna, os.X_OK):
            available_env['REA_KUNA_COMMAND'] = str(kuna)
        native = PREFIX / 'ghidra'
        if native_ghidra(native):
            available_env['GHIDRA_INSTALL_DIR'] = str(native)
        actual = servers.get('rea')
        if actual is not None:
            if (not isinstance(actual, dict) or actual.get('command') != expected['command']
                    or actual.get('type') != 'local'):
                raise InstallError('Existing REA MCP registration is user-managed; preserved. Review it manually.')
            # Preserve custom fields and overrides without silently replacing them.
            merged = dict(actual)
            current_env = merged.get('environment', {})
            if not isinstance(current_env, dict):
                raise InstallError('Existing REA environment is not an object; preserved')
            current_env = dict(current_env)
            for key, value in available_env.items():
                current_env.setdefault(key, value)
            if current_env:
                merged['environment'] = current_env
            servers['rea'] = merged
        else:
            if available_env:
                expected['environment'] = available_env
            servers['rea'] = expected
    body = json.dumps(config, indent=2, ensure_ascii=False) + '\n'
    if content == body:
        return False
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.parent.is_symlink():
        raise InstallError('Symlinked workspace config directory forbidden')
    # Do not overwrite an existing config until an independent backup is saved.
    if exists:
        backup = path.with_name(path.name + '.rtools-backup')
        if backup.is_symlink() or (backup.exists() and not backup.is_file()):
            raise InstallError(f'Invalid backup path, preserving config: {backup}')
        if not backup.exists():
            with backup.open('x', encoding='utf-8') as out:
                out.write(content)
    fd, temp = tempfile.mkstemp(prefix='.opencode-', suffix='.tmp', dir=path.parent)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as out:
            out.write(body)
            out.flush()
            os.fsync(out.fileno())
        os.chmod(temp, 0o600)
        if path.is_symlink() or (path.exists() and not path.is_file()):
            raise InstallError('Config path changed during update; refusing to overwrite')
        os.replace(temp, path)
    finally:
        if os.path.exists(temp): os.unlink(temp)
    return True


def setup_opencode_workspace():
    require_opencode_v2()
    config = {
      '$schema': 'https://opencode.ai/config.json',
      'plugins': [managed.CONTEXT_MODE_PLUGIN],
      'mcp': {'servers': {'context7': {'type': 'remote', 'url': 'https://mcp.context7.com/mcp'}}},
      'permissions': [
        {'action': 'external_directory', 'resource': '*', 'effect': 'ask'},
        {'action': 'shell', 'resource': '*', 'effect': 'ask'},
        {'action': 'edit', 'resource': '*', 'effect': 'ask'},
      ],
    }
    WORKSPACE.mkdir(parents=True, exist_ok=True)
    if WORKSPACE.is_symlink(): raise InstallError('Workspace may not be a symlink')
    managed_write(WORKSPACE / 'AGENTS.md', AGENTS_CONTENT)
    # REA is registered directly in OpenCode V2. Its wizard targets a global
    # config and was crashing when PRoot returned corrupt stat metadata.
    has_rea = (NPM / 'bin/rea').exists()
    _write_workspace_json(WORKSPACE / 'opencode.json', config, register_rea=has_rea)
    managed_write(WORKSPACE / '.opencode/agents/reverse-engineer.md', AGENT_SUB)
    managed_write(WORKSPACE / '.opencode/agents/security-auditor.md', AGENT_AUDIT)
    managed_write(WORKSPACE / '.opencode/skills/rtools-reverse-engineering/SKILL.md', RE_LAB_SKILL)
    log('RE Lab configured: ' + str(WORKSPACE))
    log('Context7 and Context-mode included in OpenCode v2 project settings.')
    log('REA MCP: ' + ('registered in project settings' if has_rea else 'not installed'))
    log('Provider login and Context7 OAuth may still require user authorization.')


def connect_rea():
    if not (NPM / 'bin/rea').exists():
        raise InstallError('Install REA first: rtools install rea')
    setup_opencode_workspace()
    config = json.loads((WORKSPACE / 'opencode.json').read_text(encoding='utf-8'))
    if config.get('mcp', {}).get('servers', {}).get('rea', {}).get('command') != [str(NPM / 'bin/rea'), 'mcp']:
        raise InstallError('REA MCP registration verification failed')
    log('[OK] REA is registered for the RTools OpenCode project.')
    log('Global ~/.config/opencode/opencode.json is unchanged. REA doctor may report')
    log('a separate global registration issue; check the RE Lab from OpenCode.')
    log('Live MCP connection requires opening OpenCode and checking its MCP list.')


def _opencode_environment():
    """Isolate a malformed global config without touching the original path.

    Some old PRoot binaries report normal Linux JSON files as character devices.
    OpenCode/REA reject that metadata. The managed RE Lab gets its own XDG
    directory only in this case; existing global config remains untouched.
    """
    env = os.environ.copy()
    home = Path.home()
    global_config = Path(env.get('XDG_CONFIG_HOME', str(home / '.config'))) / 'opencode' / 'opencode.json'
    try:
        metadata = global_config.lstat()
    except FileNotFoundError:
        return env
    if not stat.S_ISREG(metadata.st_mode):
        isolated = WORKSPACE / '.rtools-xdg'
        if isolated.is_symlink() or (isolated.exists() and not isolated.is_dir()):
            raise InstallError('RTools isolated config path is unsafe: ' + str(isolated))
        isolated.mkdir(parents=True, exist_ok=True)
        env['XDG_CONFIG_HOME'] = str(isolated)
        log('[WARN] Existing global OpenCode config is not a regular file.')
        log('Starting RE Lab with separate XDG config; original config preserved.')
    return env


def open_opencode():
    setup_opencode_workspace()
    os.chdir(WORKSPACE)
    executable = str(require_opencode_v2())
    os.execve(executable, [executable], _opencode_environment())


def install_rea():
    install_node()
    NPM.mkdir(parents=True, exist_ok=True)
    npm = PREFIX / "node/bin/npm"
    run([npm, "install", "--global", "--prefix", NPM, "rea-agents@latest"])
    log("REA CLI installed. Global MCP registration follows the MCP installation stage; "
        "verify with 'rtools doctor' and OpenCode /mcps.")

def install_jadx_cli():
    target = PREFIX / "jadx"
    if (target / "bin/jadx").exists(): return
    java21()
    release = latest_release("skylot/jadx")
    asset = find_asset(release, lambda n: bool(re.fullmatch(r"jadx-[0-9][^/]*\.zip", n)) and "gui" not in n.lower())
    with tempfile.TemporaryDirectory(dir=PREFIX) as wd:
        d = Path(wd); archive = download_asset(asset)
        dest = d / 'content'; unzip_safe(archive, dest)
        dirs = [dest] + [p for p in dest.iterdir() if p.is_dir()]
        source = next((x for x in dirs if (x / 'bin/jadx').is_file()), None)
        if source is None: raise InstallError('JADX zip has no bin/jadx')
        (source / 'bin/jadx').chmod(0o755)
        atomic_dir(source, target)

def _file_sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def _valid_jadx_bridge(path):
    if path.is_symlink() or not path.is_file(): return False
    if _file_sha256(path).lower() != JADX_MCP_SHA256: return False
    try:
        with zipfile.ZipFile(path) as archive:
            names = set(archive.namelist())
            return all(c in names for c in (
                'com/atxx/jhmcp/JadxSession.class',
                'com/atxx/jhmcp/SessionHolder.class',
                'io/modelcontextprotocol/kotlin/sdk/server/Server.class',
            ))
    except (OSError, zipfile.BadZipFile):
        return False


def install_jadx_bridge():
    dest = PREFIX / 'jadx-mcp' / JADX_MCP_FILE
    if dest.is_symlink() or (dest.exists() and not dest.is_file()):
        raise InstallError('Unsafe JADX MCP installation path: ' + str(dest))
    if _valid_jadx_bridge(dest):
        log('JADX headless MCP JAR verified (0.7.1).')
        return
    archive = download_cached(JADX_MCP_URL, JADX_MCP_FILE, digest=JADX_MCP_SHA256)
    if not _valid_jadx_bridge(archive):
        raise InstallError('Downloaded JADX MCP JAR lacks required REA bridge classes')
    dest.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix='.jadx-mcp-', suffix='.jar', dir=dest.parent)
    try:
        with os.fdopen(fd, 'wb') as dst, archive.open('rb') as src:
            shutil.copyfileobj(src, dst)
            dst.flush()
            os.fsync(dst.fileno())
        os.chmod(tmp, 0o644)
        os.replace(tmp, dest)
    finally:
        if os.path.exists(tmp): os.unlink(tmp)
    if not _valid_jadx_bridge(dest):
        raise InstallError('JADX MCP JAR verification failed after installation')


def install_jadx():
    install_jadx_cli()
    install_jadx_bridge()


def ghidra_install():
    target = PREFIX / "ghidra"
    if (target / 'ghidraRun').exists() and native_ghidra(target):
        return
    java21()
    release = latest_release('NationalSecurityAgency/ghidra', GHIDRA_TAG)
    asset = find_asset(release, lambda n: bool(re.fullmatch(r'ghidra_12\.1\.4_PUBLIC_[0-9]+\.zip', n)))
    if not (target / 'ghidraRun').exists():
        with tempfile.TemporaryDirectory(dir=PREFIX) as wd:
            d = Path(wd); archive = download_asset(asset)
            dest = d / 'unpacked'; unzip_safe(archive, dest)
            source = next((x for x in dest.iterdir() if x.is_dir() and (x / 'ghidraRun').is_file()), None)
            if source is None: raise InstallError('Ghidra archive has no ghidraRun')
            atomic_dir(source, target)
    if not native_ghidra(target):
        pkg_install('g++', 'make', 'bison')
        gradlew = target / 'support/gradle/gradlew'
        if not gradlew.is_file(): raise InstallError('Ghidra native-build wrapper missing')
        gradlew.chmod(0o755)
        log('Compiling Ghidra native decompiler for Linux ARM64 (may take a long time)...')
        run([gradlew, '--no-daemon', 'buildNatives'], cwd=gradlew.parent)
    if not native_ghidra(target):
        raise InstallError('Ghidra downloaded but ARM64 native decompiler was not built')

def native_ghidra(target):
    paths = [
        target / 'Ghidra/Features/Decompiler/os/linux_arm_64/decompile',
        target / 'Ghidra/Features/Decompiler/build/os/linux_arm_64/decompile',
    ]
    return any(p.is_file() and os.access(p, os.X_OK) for p in paths)

def install_kuna(*, force=False):
    target = PREFIX / 'kuna/bin'
    if (target / 'kuna').is_file() and not force: return
    baseline = managed._tree_fingerprint(target.parent) if force and target.is_dir() else None
    release = latest_release('Noelo-Lab/kuna')
    candidates = [a for a in release.get('assets', []) if
                  re.search(r'linux', a.get('name',''), re.I) and
                  re.search(r'aarch64|arm64', a.get('name',''), re.I) and
                  re.search(r'\.(?:zip|tar\.gz|tgz)$', a.get('name',''), re.I) and
                  not re.search(r'debug|symbols|source', a.get('name',''), re.I)]
    if len(candidates) != 1:
        raise InstallError('No unambiguous prebuilt Kuna Linux ARM64 release. Build from official source manually: https://github.com/Noelo-Lab/kuna')
    asset = candidates[0]
    with tempfile.TemporaryDirectory(dir=PREFIX) as wd:
        d = Path(wd); archive = download_asset(asset)
        unpack = d / 'unpacked'
        if archive.name.lower().endswith('.zip'): unzip_safe(archive, unpack)
        else: tar_safe(archive, unpack)
        bins = [x for x in unpack.rglob('kuna') if x.is_file()]
        if len(bins) != 1: raise InstallError('Kuna archive has no unique kuna executable')
        build = d / 'bin'; build.mkdir(); shutil.copy2(bins[0], build / 'kuna')
        (build / 'kuna').chmod(0o755)
        if force and managed._busy('kuna'):
            raise InstallError('Kuna started during update; deferring replacement')
        atomic_dir(build, target, replace_managed=force, baseline=baseline)

def install_electron():
    install_node()
    NPM.mkdir(parents=True, exist_ok=True)
    run([PREFIX / 'node/bin/npm', 'install', '--global', '--prefix', NPM, 'electron@latest'])
    log('Electron binary requires a Linux display server (X11/Wayland); RTools itself is not an X server.')

def write_profile():
    """Expose managed Ubuntu binaries from all login shells, without touching .bashrc.

    /usr/local/share/rtools stores application-managed distributions, while
    their commands are discoverable globally via the standard /usr/local/bin and
    a controlled /etc/profile.d file. Never overwrite user-modified profiles.
    """
    binary_dirs = [
        OPENCODE_V2_HOME / 'bin', PREFIX / 'bin', PREFIX / 'node/bin', PREFIX / 'jadx/bin', PREFIX / 'kuna/bin',
        PREFIX / 'nuclei/bin', PREFIX / 'go-tools/bin',
        PREFIX / 'firmware-venv/bin', PREFIX / 'go/bin',
        NPM / 'bin', Path('/usr/local/bin'),
    ]
    paths = ':'.join(str(directory) for directory in dict.fromkeys(binary_dirs))
    # Prefix is allowed to be customized for controlled installations, but it
    # must be a well-formed absolute POSIX path (no shell metacharacters).
    for path in (PREFIX, NPM):
        if not path.is_absolute() or any(x in str(path) for x in '\n\r\0'):
            raise InstallError('Unsafe RTools installation prefix')
    def literal(path):
        return shlex.quote(str(path))
    body = ("# TERMAI_RETOOLS_MANAGED_V1\n"
            "# Managed RTools binaries for all Ubuntu login shells.\n"
            f'export PATH={literal(paths)}:"$PATH"\n'
            f'if [ -d {literal(PREFIX / "ghidra")} ]; then '
            f'export GHIDRA_INSTALL_DIR={literal(PREFIX / "ghidra")}; fi\n'
            f'if [ -f {literal(PREFIX / "jadx-mcp" / JADX_MCP_FILE)} ]; then '
            f'export REA_JADX_MCP_JAR={literal(PREFIX / "jadx-mcp" / JADX_MCP_FILE)}; fi\n'
            f'if [ -x {literal(PREFIX / "kuna/bin/kuna")} ]; then '
            f'export REA_KUNA_COMMAND={literal(PREFIX / "kuna/bin/kuna")}; fi\n'
            'if command -v javac >/dev/null 2>&1; then\n'
            '  _rtools_javac="$(command -v javac)"\n'
            '  _rtools_java_home="$(dirname "$(dirname "$(readlink -f "$_rtools_javac")")")"\n'
            '  export JAVA_HOME="$_rtools_java_home"\n'
            '  unset _rtools_javac _rtools_java_home\n'
            'fi\n')
    try:
        managed._owned_write(PROFILE, body, mode=0o644)
    except (OSError, RuntimeError) as exc:
        raise InstallError('Global Ubuntu PATH profile preserved: ' + str(exc)) from exc


def status():
    log(f"[{'+' if opencode_v2_version() else '-'}] OpenCode V2: " +
        (str(opencode_v2_binary()) if opencode_v2_version() else 'not installed or not executable'))
    for name, path in [
        ('REA', NPM/'bin/rea'), ('Ghidra', PREFIX/'ghidra/ghidraRun'),
        ('JADX', PREFIX/'jadx/bin/jadx'), ('Kuna', PREFIX/'kuna/bin/kuna'),
        ('Electron', NPM/'bin/electron'), ('Apktool', Path(shutil.which('apktool') or '/does-not-exist')),
        ('ADB', Path(shutil.which('adb') or '/does-not-exist')),
        ('Nuclei', PREFIX/'nuclei/bin/nuclei')]:
        log(f"{'[+]' if path.exists() else '[-]'} {name}: {path if path.exists() else 'not installed'}")
    if (PREFIX/'ghidra/ghidraRun').exists() and not native_ghidra(PREFIX/'ghidra'):
        log('[!] Ghidra ARM64 decompiler missing; rerun install ghidra to build it.')
    log('[+]' + ' JADX MCP 0.7.1: verified' if _valid_jadx_bridge(PREFIX/'jadx-mcp'/JADX_MCP_FILE) else '[-] JADX MCP 0.7.1: not installed')

def main(argv):
    if sys.stdout.isatty() and 'RTOOLS_COMPACT' not in os.environ:
        os.environ['RTOOLS_COMPACT'] = '1'
    base = types.SimpleNamespace(**globals())
    if not argv:
        log('Use: rtools menu | select | install all | retry | update | status | doctor | dpkg [doctor|repair] | migrate | logs')
        return 2
    mode = argv[0]
    if mode == 'dry-run':
        chosen = argv[1:] or list(TOOLS)
        if any(x not in TOOLS for x in chosen): raise InstallError('Unknown tool selected')
        log('Planned tools: ' + ', '.join(chosen))
        return 0
    if mode == 'status':
        managed.managed_status(base); return 0
    if mode == 'doctor': return managed.doctor(base)
    if mode == 'dpkg': return managed.dpkg_command(base, argv[1:])
    if mode == 'logs':
        name = managed.LOG_DIR / 'events.log'
        log(name.read_text()[-20000:] if name.is_file() else 'No diagnostic logs yet')
        return 0
    if mode == 'menu': return managed.menu(base)
    if mode == 'migrate': return managed.migrate(base)
    if mode == 'backup': return managed.backup_command(base, argv[1:])
    if mode == 'retry': return managed.retry(base)
    if mode == 'watch-updates': return managed.watch_updates(base)
    if mode == 'system-update':
        if not managed.system_update_permission():
            raise InstallError('Ubuntu package upgrades require an idle-boot maintenance session; close all Ubuntu sessions and use the dedicated maintenance action')
        selected = [name for name in TOOLS if name in managed.SYSTEM_PACKAGES]
        return managed.run_install(base, selected, update=True)
    if mode == 'model': return managed.model_default(base, argv[1:])
    if mode == 'providers': return managed.provider_status(base)
    if mode == 'select': return managed.select_command(base, argv[1:])
    if mode in ('install','update'):
        chosen = argv[1:] or ['all']
        if mode == 'install':
            chosen = managed.prepare_install(base, chosen)
            if chosen is None: return 1
        return managed.run_install(base, chosen, update=mode == 'update')
    if mode == 'setup-opencode':
        managed.global_config(base); return 0
    if mode == 'connect-rea':
        managed.global_config(base); return 0
    if mode == 'open-opencode':
        binary = require_opencode_v2()
        os.execv(str(binary), [str(binary)])
    raise InstallError('Unknown command: ' + mode)

if __name__ == '__main__':
    try: sys.exit(main(sys.argv[1:]))
    except (InstallError, OSError, ValueError, RuntimeError, subprocess.CalledProcessError, BlockingIOError) as e:
        log('[ERROR] ' + managed.redact(e))
        sys.exit(1)
