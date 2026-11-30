#!/usr/bin/env python3
# TERMAI_RETOOLS_MANAGED_V1
"""User-approved Ubuntu backup archives. No extraction, deletion or migration by default.

The app bind-mounts its *private Android* backup directory at
/mnt/rtools-backups. Shared storage is optional. SAF uses that private staging
area and an explicit Android document-tree export; the guest does not possess
Android ContentResolver permissions.
"""
from __future__ import annotations

import datetime as dt
import getpass
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile

ARCHIVE_RE = re.compile(r'^rtools-(?:full|selective)-\d{8}T\d{6}-[0-9a-f]{8}\.tar\.gz(?:\.gpg)?$')
# Mounted pseudo-filesystems, external Android storage and the backup folder
# must never be recursed into by a full rootfs snapshot.
VIRTUAL = ('proc', 'sys', 'dev', 'run', 'tmp', 'mnt', 'sdcard', 'storage', 'media')
PRIVATE = Path(os.environ.get('RTOOLS_PRIVATE_BACKUP_DIR', '/mnt/rtools-backups'))
SHARED = Path(os.environ.get('RTOOLS_SHARED_BACKUP_DIR', '/sdcard/RTools/backups'))


class BackupError(RuntimeError):
    pass


def _real_directory(path: Path, *, make=False):
    if path.is_symlink():
        raise BackupError(f'Refusing symlinked backup destination: {path}')
    if make:
        path.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not path.is_dir():
        raise BackupError(f'Backup destination unavailable: {path}')
    if not os.access(path, os.W_OK | os.X_OK):
        raise BackupError(f'Backup destination is not writable: {path}')
    return path.resolve(strict=True)


def destination_for(choice: str):
    if choice in ('private', 'saf'):
        # The Android host, not the guest rootfs, owns the backing directory.
        if not PRIVATE.is_dir():
            raise BackupError('Android private backup mount unavailable; do not write inside Ubuntu instead')
        return _real_directory(PRIVATE)
    if choice == 'shared':
        if not SHARED.parent.parent.is_dir() or not os.access(SHARED.parent.parent, os.W_OK):
            raise BackupError('Shared Android storage unavailable; enable Setup Shared Storage first')
        if SHARED.parent.is_symlink(): raise BackupError('Symlinked shared backup parent')
        SHARED.parent.mkdir(parents=True, exist_ok=True)
        return _real_directory(SHARED, make=True)
    raise BackupError('Choose private, shared or saf')


def _sha256(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def _source_roots(root: Path, kind: str):
    if kind == 'full':
        return [p for p in root.iterdir() if p.name not in VIRTUAL]
    if kind == 'selective':
        return [root / name for name in ('root', 'home', 'etc', 'usr/local', 'opt') if (root / name).exists()]
    raise BackupError('Choose full or selective')


def _inside(path, folder):
    try:
        path.relative_to(folder)
        return True
    except ValueError:
        return False


def _filter(root: Path, target: Path):
    def inside(ti):
        # Tarfile receives names relative to root, without leading slash.
        parts = PurePosixPath(ti.name).parts
        if not parts or '..' in parts or parts[0] in VIRTUAL:
            return None
        if parts[:2] == ('root', 'storage') or parts[:2] == ('root', '.cache'):
            return None
        p = root.joinpath(*parts)
        if _inside(p, target):
            return None
        # Never copy special files. Preserve symlinks as links, not as targets.
        if not (ti.isfile() or ti.isdir() or ti.issym() or ti.islnk()):
            return None
        return ti
    return inside


def estimate(root: Path, kind: str, *, exclude: Path | None = None):
    root = root.resolve(strict=True)
    if not root.is_dir():
        raise BackupError('Ubuntu filesystem unavailable')
    size = 0
    for start in _source_roots(root, kind):
        if not start.exists() or start.is_symlink():
            continue
        for directory, folders, files in os.walk(start, followlinks=False):
            at = Path(directory)
            if exclude and _inside(at, exclude):
                folders.clear()
                continue
            if at == root:
                folders[:] = [f for f in folders if f not in VIRTUAL]
            folders[:] = [f for f in folders if not (at / f).is_symlink() and not (exclude and _inside(at / f, exclude))]
            for name in files:
                p = at / name
                if p.is_file() and not p.is_symlink() and not (exclude and _inside(p, exclude)):
                    size += p.stat().st_size
    return size


def _gpg(argv, password, *, stdin=None, stdout=None):
    if not shutil.which('gpg'):
        raise BackupError('GnuPG is required for password-protected backups; install gnupg first')
    r, w = os.pipe()
    # Secret goes through inherited FD only; never argv/env/diagnostic output.
    try:
        os.write(w, password.encode('utf-8') + b'\n')
    finally:
        os.close(w)
    try:
        return subprocess.Popen(['gpg', '--batch', '--no-tty', '--yes', '--no-symkey-cache',
            '--pinentry-mode', 'loopback', '--passphrase-fd', str(r), *argv],
            pass_fds=(r,), stdin=stdin, stdout=stdout, stderr=subprocess.PIPE)
    finally:
        os.close(r)


def _verify_tar(fileobj, mode):
    count = 0
    with tarfile.open(fileobj=fileobj, mode=mode) as tf:
        for entry in tf:
            p = PurePosixPath(entry.name)
            if p.is_absolute() or '..' in p.parts or not p.parts:
                raise BackupError('Unsafe member name in backup')
            if entry.isfile():
                source = tf.extractfile(entry)
                if source:
                    while source.read(1024 * 1024):
                        pass
            count += 1
    # Stream tar readers may stop at the end-of-archive blocks before the
    # GPG output stream has reached EOF. Drain it so GPG can authenticate the
    # complete ciphertext and report integrity errors reliably.
    while fileobj.read(64 * 1024):
        pass
    if not count:
        raise BackupError('Backup archive contains no files')
    return count


def verify(archive: Path, *, password=None):
    archive = Path(archive)
    if not ARCHIVE_RE.fullmatch(archive.name) or archive.is_symlink() or not archive.is_file():
        raise BackupError('Backup archive missing or name invalid')
    sidecar = archive.with_name(archive.name + '.json')
    if sidecar.is_symlink() or not sidecar.is_file():
        raise BackupError('Backup checksum manifest missing')
    meta = json.loads(sidecar.read_text(encoding='utf-8'))
    if meta.get('sha256') != _sha256(archive) or meta.get('size') != archive.stat().st_size:
        raise BackupError('Backup checksum mismatch')
    if archive.name.endswith('.gpg'):
        if password is None:
            raise BackupError('Password required to verify encrypted backup')
        proc = _gpg(['--decrypt', str(archive)], password, stdout=subprocess.PIPE)
        try:
            try:
                try:
                    result = _verify_tar(proc.stdout, 'r|gz')
                except (tarfile.TarError, EOFError, OSError) as error:
                    raise BackupError('Cannot decrypt or verify backup (incorrect password or corruption)') from error
            finally:
                if proc.stdout: proc.stdout.close()
            err = proc.stderr.read(2000) if proc.stderr else b''
            if proc.wait() != 0:
                raise BackupError('Encrypted backup authentication failed or archive corrupted')
            return result
        finally:
            if proc.poll() is None:
                proc.kill(); proc.wait()
            if proc.stderr: proc.stderr.close()
    try:
        with archive.open('rb') as f:
            return _verify_tar(f, 'r|gz')
    except (tarfile.TarError, EOFError, OSError) as error:
        raise BackupError('Damaged backup archive') from error


def create(root: Path, dest: Path, kind: str, *, encrypted: bool, password=None, free_space_multiplier=1.1):
    root = Path(root).resolve(strict=True)
    dest = _real_directory(Path(dest))
    if kind not in ('full', 'selective'):
        raise BackupError('Invalid backup kind')
    if not encrypted and password:
        raise BackupError('Password supplied for unencrypted archive')
    if encrypted and not password:
        raise BackupError('Encrypted backup requires a nonempty password')
    # Do not archive the backup destination (or its parent staging directory).
    sizes = estimate(root, kind, exclude=dest)
    free = shutil.disk_usage(dest).free
    if free < max(16 * 1024 * 1024, int(sizes * free_space_multiplier)):
        raise BackupError(f'Insufficient free storage: {free} bytes available for {sizes} bytes input')
    now = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%dT%H%M%S')
    unique = os.urandom(4).hex()
    name = f'rtools-{kind}-{now}-{unique}.tar.gz' + ('.gpg' if encrypted else '')
    result = dest / name
    if result.exists() or result.is_symlink():
        raise BackupError('Backup collision')
    part = dest / ('.' + name + '.partial')
    if part.exists() or part.is_symlink():
        raise BackupError('Partial backup collision')
    manifest = result.with_name(result.name + '.json')
    try:
        # Stream directly into GPG; no unencrypted temporary file is ever made.
        if encrypted:
            proc = _gpg(['--symmetric', '--cipher-algo', 'AES256',
                '--s2k-mode', '3', '--s2k-digest-algo', 'SHA512',
                '--output', str(part), '-'], password, stdin=subprocess.PIPE)
            try:
                with tarfile.open(fileobj=proc.stdin, mode='w|gz', dereference=False) as tf:
                    add = _filter(root, dest)
                    for source in _source_roots(root, kind):
                        tf.add(str(source), arcname=str(source.relative_to(root)), recursive=True, filter=add)
                # tarfile closes its compressor, but does not close a caller-owned pipe.
                proc.stdin.close()
                stderr = proc.stderr.read(2000) if proc.stderr else b''
                if proc.wait() != 0:
                    raise BackupError('GPG encryption failed: ' + stderr.decode('utf-8', 'replace')[:180])
            finally:
                if proc.poll() is None:
                    proc.kill(); proc.wait()
                if proc.stderr: proc.stderr.close()
        else:
            with part.open('xb') as output:
                os.fchmod(output.fileno(), 0o600)
                with tarfile.open(fileobj=output, mode='w|gz', dereference=False) as tf:
                    add = _filter(root, dest)
                    for source in _source_roots(root, kind):
                        tf.add(str(source), arcname=str(source.relative_to(root)), recursive=True, filter=add)
                output.flush(); os.fsync(output.fileno())
        os.chmod(part, 0o600)
        os.replace(part, result)
        metadata = {'schema': 1, 'kind': kind, 'encrypted': encrypted,
            'created_utc': dt.datetime.now(dt.timezone.utc).isoformat(),
            'size': result.stat().st_size, 'sha256': _sha256(result)}
        tmp_meta = manifest.with_name('.' + manifest.name + '.partial')
        with tmp_meta.open('x', encoding='utf-8') as out:
            os.fchmod(out.fileno(), 0o600)
            json.dump(metadata, out, ensure_ascii=False, indent=2)
            out.flush(); os.fsync(out.fileno())
        os.replace(tmp_meta, manifest)
        verify(result, password=password if encrypted else None)
        return result
    except BaseException:
        for p in (part, result, manifest, manifest.with_name('.' + manifest.name + '.partial')):
            try:
                if p.is_file() and not p.is_symlink(): p.unlink()
            except OSError:
                pass
        raise


def inventory(dest: Path):
    dest = _real_directory(Path(dest))
    result = []
    for p in dest.iterdir():
        if ARCHIVE_RE.fullmatch(p.name) and p.is_file() and not p.is_symlink():
            result.append((p, p.stat().st_size, dt.datetime.fromtimestamp(p.stat().st_mtime)))
    return sorted(result, key=lambda row: row[2], reverse=True)


def delete(dest: Path, name: str, *, confirmation: str):
    if not ARCHIVE_RE.fullmatch(name) or confirmation != 'DELETE ' + name:
        raise BackupError('Explicit DELETE confirmation required')
    dest = _real_directory(Path(dest))
    archive = dest / name
    manifest = dest / (name + '.json')
    for p in (archive, manifest):
        if not p.is_file() or p.is_symlink():
            raise BackupError(f'Backup not found or not safe to delete: {p}')
    archive.unlink()
    manifest.unlink()


def wizard(root: Path = Path('/'), *, migration: bool = False):
    if not os.isatty(0):
        raise BackupError('Backup requires a real interactive terminal')
    kind = input('Archive type [full/selective]: ').strip().lower()
    if kind not in ('full', 'selective'):
        raise BackupError('Backup cancelled')
    choice = input('Destination [private/shared/saf]: ').strip().lower()
    dest = destination_for(choice)
    encrypted = input('Encrypt archive? [Y/n]: ').strip().lower() not in ('n', 'no')
    if not encrypted and input('Unencrypted backup can expose credentials. Type UNSAFE: ').strip() != 'UNSAFE':
        raise BackupError('Backup cancelled')
    estimated = estimate(root, kind, exclude=dest)
    print(f'Sources: {kind}; estimated uncompressed bytes: {estimated:,}; free bytes: {shutil.disk_usage(dest).free:,}')
    if input('Create backup? Type BACKUP: ').strip() != 'BACKUP':
        raise BackupError('Backup cancelled')
    password = None
    if encrypted:
        password = getpass.getpass('New backup password: ')
        if not password or password != getpass.getpass('Confirm password: '):
            raise BackupError('Password mismatch; backup cancelled')
    archive = create(root, dest, kind, encrypted=encrypted, password=password)
    print(f'Backup verified: {archive.name} ({archive.stat().st_size:,} bytes)')
    for p, size, when in inventory(dest):
        print(f'  {when:%Y-%m-%d %H:%M}  {size:>14,} B  {p.name}')
    print('Old backups are retained. Delete only with rtools backup delete and exact confirmation.')
    if choice == 'saf':
        # This command is handled by MainActivity via the Android document-tree
        # picker. Migration must not assume successful export until a receipt
        # is created by the host after re-reading the exported bytes.
        print('Choose an Android folder to export the verified encrypted archive.')
        print('\033]7701;rtools-backup-export/' + archive.name + '\007', end='', flush=True)
        receipt = dest / (archive.name + '.exported')
        print('The archive stays private if Android export is cancelled. No migration starts without a verified receipt.')
        while True:
            if (receipt.is_file() and not receipt.is_symlink() and
                    receipt.read_text(encoding='utf-8').strip() == _sha256(archive)):
                break
            answer = input('After Android confirms export, press Enter to verify or type CANCEL: ').strip()
            if answer.upper() == 'CANCEL':
                raise BackupError('SAF export not verified; migration not started')
    return archive
