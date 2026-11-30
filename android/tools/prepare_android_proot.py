#!/usr/bin/env python3
"""Prepare reproducible Android ARM64 PRoot native libraries for the APK.

Source: Termux official packages, PRoot 5.1.107.102 (2026-11-01).
Three exact package hashes prevent silently substituting a rolling package.
Only generated Android jniLibs are modified; the user's Ubuntu is never touched.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

VERSION = "5.1.107.102"
PACKAGES = {
    "proot": ("p/proot/proot_5.1.107.102_aarch64.deb", "10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030"),
    "libtalloc": ("libt/libtalloc/libtalloc_2.5.0_aarch64.deb", "556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7"),
    "libandroid-shmem": ("liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb", "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"),
}
MIRRORS = (
    "https://packages-cf.termux.dev/apt/termux-main/pool/main",
    "https://termux.librehat.com/apt/termux-main/pool/main",
)
NATIVE = {
    "proot": ("bin/proot", "libproot.so"),
    "loader": ("libexec/proot/loader", "libproot-loader.so"),
    "talloc": ("lib/libtalloc.so.2.5.0", "libtalloc.so"),
    "shmem": ("lib/libandroid-shmem.so", "libandroid-shmem.so"),
}
GUEST_PREFIX = "data/data/com.termux/files/usr/"
MAX_PACKAGE_BYTES = 10 * 1024 * 1024


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def is_valid_package(data: bytes, expected: str) -> bool:
    return 0 < len(data) <= MAX_PACKAGE_BYTES and sha256(data) == expected


def download_packages(cache: Path) -> dict[str, bytes]:
    cache.mkdir(parents=True, exist_ok=True)
    downloaded = {}
    for name, (path, expected) in PACKAGES.items():
        dest = cache / Path(path).name
        if dest.is_file() and is_valid_package(dest.read_bytes(), expected):
            downloaded[name] = dest.read_bytes()
            print(f"Verified cached {dest.name}: {expected}")
            continue
        failures = []
        for mirror in MIRRORS:
            try:
                url = mirror + "/" + path
                with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "RTools-Build/1"}), timeout=45) as reply:
                    body = reply.read(MAX_PACKAGE_BYTES + 1)
                if not is_valid_package(body, expected):
                    raise RuntimeError(f"SHA-256 or size mismatch for {name}; refusing this download")
                tmp = dest.with_suffix(".partial")
                tmp.write_bytes(body)
                tmp.replace(dest)
                downloaded[name] = body
                print(f"Downloaded and verified {dest.name}: {expected}")
                break
            except Exception as exc:
                failures.append(f"{mirror}: {type(exc).__name__}: {exc}")
        if name not in downloaded:
            raise RuntimeError(f"Cannot retrieve verified {name} {VERSION}: " + " | ".join(failures))
    return downloaded


def extract_data_tar(deb: bytes) -> bytes:
    """Read the data.tar.xz member directly from ar; refuse malformed archives."""
    if not deb.startswith(b"!<arch>\n"):
        raise ValueError("Not a .deb ar archive")
    offset = 8
    while offset + 60 <= len(deb):
        hdr = deb[offset:offset + 60]
        if hdr[58:60] != b"`\n":
            raise ValueError("Invalid ar header")
        name = hdr[:16].decode("ascii", "replace").strip().rstrip("/")
        size = int(hdr[48:58].decode("ascii").strip())
        offset += 60
        if size < 0 or offset + size > len(deb):
            raise ValueError("Truncated ar archive")
        payload = deb[offset:offset + size]
        if name.startswith("data.tar."):
            return payload
        offset += size + (size & 1)
    raise ValueError("Missing data.tar archive")


def read_member(deb: bytes, suffix: str) -> bytes:
    tarbytes = extract_data_tar(deb)
    with tarfile.open(fileobj=io.BytesIO(tarbytes), mode="r:*") as tf:
        wanted = GUEST_PREFIX + suffix
        candidates = [m for m in tf.getmembers() if m.name.lstrip("./") == wanted]
        if len(candidates) != 1 or not candidates[0].isfile():
            raise ValueError(f"Missing / unsafe package member: {wanted}")
        member = candidates[0]
        if member.size <= 0 or member.size > MAX_PACKAGE_BYTES:
            raise ValueError(f"Invalid ELF size: {member.name}")
        fileobj = tf.extractfile(member)
        if fileobj is None:
            raise ValueError(f"Cannot read {wanted}")
        return fileobj.read()


def check_aarch64_elf(contents: bytes, label: str) -> None:
    if (len(contents) < 64 or contents[:4] != b"\x7fELF" or
            contents[4] != 2 or contents[5] != 1 or
            struct.unpack_from("<H", contents, 18)[0] != 183):
        raise ValueError(f"{label} is not Android ARM64 ELF")


def run_patchelf(*args: str, exe: str = "patchelf") -> str:
    result = subprocess.run([exe, *args], text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        raise RuntimeError(f"patchelf {' '.join(args[:2])}: {result.stderr.strip()}")
    return result.stdout.strip()


def prepare(output: Path, cache: Path, patchelf: str = "patchelf") -> dict:
    downloaded = download_packages(cache)
    names = {"proot": "proot", "loader": "proot", "talloc": "libtalloc", "shmem": "libandroid-shmem"}
    parent = output.parent
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".proot-new-", dir=parent) as temp:
        staging = Path(temp)
        for label, (source_member, destination) in NATIVE.items():
            contents = read_member(downloaded[names[label]], source_member)
            check_aarch64_elf(contents, label)
            path = staging / destination
            path.write_bytes(contents)
            path.chmod(0o755)
        main = staging / "libproot.so"
        talloc = staging / "libtalloc.so"
        old_needed = run_patchelf("--print-needed", str(main), exe=patchelf).splitlines()
        if "libtalloc.so.2" not in old_needed and "libtalloc.so" not in old_needed:
            raise ValueError("Downloaded PRoot does not link against expected Termux talloc")
        if "libtalloc.so.2" in old_needed:
            run_patchelf("--replace-needed", "libtalloc.so.2", "libtalloc.so", str(main), exe=patchelf)
        run_patchelf("--remove-rpath", str(main), exe=patchelf)
        run_patchelf("--set-soname", "libtalloc.so", str(talloc), exe=patchelf)
        run_patchelf("--remove-rpath", str(talloc), exe=patchelf)
        shmem = staging / "libandroid-shmem.so"
        # The shmem package may have no RPATH; patchelf remove-rpath is harmless.
        run_patchelf("--remove-rpath", str(shmem), exe=patchelf)
        needed = run_patchelf("--print-needed", str(main), exe=patchelf).splitlines()
        if "libtalloc.so" not in needed or "libtalloc.so.2" in needed:
            raise ValueError("PRoot talloc dependency rewrite failed")
        if "libandroid-shmem.so" not in needed:
            raise ValueError("PRoot lacks required Android shared-memory dependency")
        info = {
            "source": "official Termux packages", "proot_version": VERSION,
            "packages": {name: {"name": Path(part).name, "sha256": digest} for name, (part, digest) in PACKAGES.items()},
            "files": {path.name: sha256(path.read_bytes()) for path in sorted(staging.glob("*.so"))},
            "needed": needed,
        }
        (staging / "proot-build.json").write_text(json.dumps(info, indent=2, sort_keys=True) + "\n")
        # Build-generated paths only. If old output exists, reject user-controlled symlinks.
        if output.is_symlink():
            raise ValueError(f"Refusing symlink output: {output}")
        if output.exists():
            if not output.is_dir():
                raise ValueError(f"Refusing non-directory output: {output}")
            shutil.rmtree(output)
        output.mkdir(parents=True)
        for path in staging.iterdir():
            shutil.copy2(path, output / path.name)
        print("Prepared PRoot", VERSION, "for ARM64:", output)
        return info


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("app/build/generated/proot-libs/arm64-v8a"))
    parser.add_argument("--cache", type=Path, default=Path("app/build/proot-downloads"))
    parser.add_argument("--patchelf", default="patchelf")
    args = parser.parse_args()
    # Reverify a generated artifact; do not silently use legacy binaries.
    manifest_path = args.output / "proot-build.json"
    if args.output.is_dir() and manifest_path.is_file() and not args.output.is_symlink():
        try:
            manifest = json.loads(manifest_path.read_text())
            if (manifest.get("proot_version") == VERSION
                and manifest.get("packages") == {name: {"name": Path(part).name, "sha256": digest} for name, (part, digest) in PACKAGES.items()}
                and all((args.output / filename).is_file()
                        and not (args.output / filename).is_symlink()
                        and sha256((args.output / filename).read_bytes()) == digest
                        for filename, digest in manifest["files"].items())
                and set(manifest["files"]) == {out for _, out in NATIVE.values()}):
                print("Verified existing PRoot", VERSION, "native libraries")
                return 0
        except (OSError, ValueError, KeyError, TypeError):
            pass
    try:
        prepare(args.output, args.cache, patchelf=args.patchelf)
        return 0
    except Exception as exc:
        print(f"PRoot preparation failed, APK build must STOP: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
