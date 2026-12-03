#!/usr/bin/env python3
"""Prepare reproducible Android PRoot native libraries for the APK.

Package metadata is resolved from the live Termux package index. The selected
packages are still verified by the SHA-256 from that signed index metadata.
Only generated jniLibs are modified; the user's Ubuntu is never touched.
Supported ABIs mirror the app's abiFilters: arm64-v8a and x86_64.
"""
from __future__ import annotations

import argparse
import gzip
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

TERMUX_REPOSITORIES = (
    "https://packages-cf.termux.dev/apt/termux-main",
    "https://packages.termux.dev/apt/termux-main",
    "https://termux.librehat.com/apt/termux-main",
)
NATIVE = {
    "proot": ("bin/proot", "libproot.so"),
    "loader": ("libexec/proot/loader", "libproot-loader.so"),
    "talloc": ("lib/libtalloc.so", "libtalloc.so"),
    "shmem": ("lib/libandroid-shmem.so", "libandroid-shmem.so"),
}
GUEST_PREFIX = "data/data/com.termux/files/usr/"
MAX_PACKAGE_BYTES = 20 * 1024 * 1024

ARCHES = {
    "arm64-v8a": {"machine": 183, "label": "ARM64", "termux_arch": "aarch64"},
    "x86_64": {"machine": 62, "label": "x86_64", "termux_arch": "x86_64"},
}


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def fetch(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "RTools-Build/1"})
    with urllib.request.urlopen(request, timeout=45) as reply:
        return reply.read(MAX_PACKAGE_BYTES + 1)


def parse_package_index(data: bytes, package_name: str) -> dict:
    stanza = None
    for paragraph in data.decode("utf-8", "replace").split("\n\n"):
        fields = {}
        for line in paragraph.splitlines():
            if ":" in line:
                key, value = line.split(":", 1)
                fields[key.strip()] = value.strip()
        if fields.get("Package") == package_name:
            stanza = fields
            break
    if stanza is None:
        raise RuntimeError(f"Package {package_name} missing from Termux package index")
    for required in ("Filename", "SHA256", "Version"):
        if not stanza.get(required):
            raise RuntimeError(f"Package {package_name} index entry lacks {required}")
    return stanza


def resolve_packages(abi: str) -> dict:
    termux_arch = ARCHES[abi]["termux_arch"]
    failures = []
    for repository in TERMUX_REPOSITORIES:
        index_urls = (
            f"{repository}/dists/stable/main/binary-{termux_arch}/Packages.gz",
            f"{repository}/dists/stable/main/binary-{termux_arch}/Packages",
        )
        try:
            raw = None
            for index_url in index_urls:
                try:
                    raw = fetch(index_url)
                    break
                except Exception:
                    continue
            if raw is None:
                raise RuntimeError("Package index unavailable")
            try:
                raw = gzip.decompress(raw)
            except gzip.BadGzipFile:
                pass

            proot = parse_package_index(raw, "proot")
            talloc = parse_package_index(raw, "libtalloc")
            shmem = parse_package_index(raw, "libandroid-shmem")
            return {
                "proot": proot,
                "libtalloc": talloc,
                "libandroid-shmem": shmem,
                "repository": repository,
            }
        except Exception as exc:
            failures.append(f"{repository}: {type(exc).__name__}: {exc}")
    raise RuntimeError("Cannot resolve verified Termux packages: " + " | ".join(failures))


def download_package(repository: str, filename: str, expected: str, cache: Path, abi: str, name: str) -> bytes:
    cache.mkdir(parents=True, exist_ok=True)
    dest = cache / f"{abi}-{name}-{Path(filename).name}"
    if dest.is_file():
        body = dest.read_bytes()
        if len(body) <= MAX_PACKAGE_BYTES and sha256(body) == expected:
            print(f"Verified cached {dest.name}: {expected}")
            return body

    failures = []
    for mirror in TERMUX_REPOSITORIES:
        url = f"{mirror}/{filename.lstrip('/')}"
        try:
            body = fetch(url)
            if len(body) > MAX_PACKAGE_BYTES:
                raise RuntimeError("Package exceeds size limit")
            if sha256(body) != expected:
                raise RuntimeError("SHA-256 mismatch; refusing this download")
            tmp = dest.with_suffix(".partial")
            tmp.write_bytes(body)
            tmp.replace(dest)
            print(f"Downloaded and verified {dest.name}: {expected}")
            return body
        except Exception as exc:
            failures.append(f"{url}: {type(exc).__name__}: {exc}")
    raise RuntimeError(f"Cannot retrieve verified {name}: " + " | ".join(failures))


def extract_data_tar(deb: bytes) -> bytes:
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

        # A package may contain a linker-name symlink or a versioned library
        # instead of a regular file at the requested path. For ELF extraction,
        # follow only a safe, in-package symlink chain within usr/lib.
        candidates = [m for m in tf.getmembers()
                      if m.name.lstrip("./") == wanted]

        if len(candidates) == 1 and candidates[0].isfile():
            member = candidates[0]
        elif len(candidates) == 1 and candidates[0].issym():
            member = resolve_package_symlink(tf, candidates[0], wanted)
        else:
            raise ValueError(f"Missing / unsafe package member: {wanted}")

        if member.size <= 0 or member.size > MAX_PACKAGE_BYTES:
            raise ValueError(f"Invalid ELF size: {member.name}")
        fileobj = tf.extractfile(member)
        if fileobj is None:
            raise ValueError(f"Cannot read {wanted}")
        return fileobj.read()


def resolve_package_symlink(tf: tarfile.TarFile, member: tarfile.TarInfo,
                            wanted: str) -> tarfile.TarInfo:
    """Resolve an absolute or relative symlink safely inside the package prefix."""
    for _ in range(8):
        link = member.linkname
        if link.startswith("/"):
            resolved = GUEST_PREFIX + link.lstrip("/")
        elif "/" in link:
            # Rare absolute-pkg-root-style targets are not accepted.
            resolved = str((Path(GUEST_PREFIX) / member.name.lstrip("./").replace(GUEST_PREFIX, "") /
                             Path(link)).resolve()).replace("//", "/")
            resolved = resolved.replace(str(Path.cwd()) + "/", "")
        else:
            base = member.name.lstrip("./")
            resolved = str(Path(base).parent / link)

        resolved = resolved.lstrip("./")
        candidates = [m for m in tf.getmembers()
                      if m.name.lstrip("./") == resolved]
        if len(candidates) != 1:
            raise ValueError(f"Missing / unsafe package symlink target: {resolved}")

        target = candidates[0]
        if target.isfile():
            if not resolved.startswith(GUEST_PREFIX):
                raise ValueError(f"Unsafe package symlink target: {resolved}")
            return target
        if not target.issym():
            raise ValueError(f"Unsafe package symlink target: {resolved}")
        member = target

    raise ValueError(f"Too many symlink levels for package member: {wanted}")


def check_elf(contents: bytes, label: str, machine: int, abi: str) -> None:
    if (len(contents) < 64 or contents[:4] != b"\x7fELF" or
            contents[4] != 2 or contents[5] != 1 or
            struct.unpack_from("<H", contents, 18)[0] != machine):
        raise ValueError(f"{label} is not an Android {ARCHES[abi]['label']} ELF")


def run_patchelf(*args: str, exe: str = "patchelf") -> str:
    result = subprocess.run([exe, *args], text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        raise RuntimeError(f"patchelf {' '.join(args[:2])}: {result.stderr.strip()}")
    return result.stdout.strip()


def package_manifest(resolved: dict) -> dict:
    return {
        name: {"name": Path(metadata["Filename"]).name,
               "version": metadata["Version"],
               "sha256": metadata["SHA256"]}
        for name, metadata in (("proot", resolved["proot"]),
                               ("libtalloc", resolved["libtalloc"]),
                               ("libandroid-shmem", resolved["libandroid-shmem"]))
    }


def verify_output(output: Path, abi: str) -> bool:
    manifest_path = output / "proot-build.json"
    if not (output.is_dir() and manifest_path.is_file()) or output.is_symlink():
        return False
    try:
        manifest = json.loads(manifest_path.read_text())
        resolved = resolve_packages(abi)
        return (
            manifest.get("abi") == abi
            and manifest.get("packages") == package_manifest(resolved)
            and set(manifest["files"]) == {out for _, out in NATIVE.values()}
            and all((output / filename).is_file()
                    and not (output / filename).is_symlink()
                    and sha256((output / filename).read_bytes()) == digest
                    for filename, digest in manifest["files"].items())
        )
    except (OSError, ValueError, KeyError, TypeError, RuntimeError):
        return False


def prepare(abi: str, output: Path, cache: Path, patchelf: str = "patchelf") -> dict:
    arch = ARCHES[abi]
    resolved = resolve_packages(abi)
    downloaded = {
        name: download_package(resolved["repository"], metadata["Filename"], metadata["SHA256"], cache, abi, name)
        for name, metadata in (("proot", resolved["proot"]),
                               ("libtalloc", resolved["libtalloc"]),
                               ("libandroid-shmem", resolved["libandroid-shmem"]))
    }
    parent = output.parent
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".proot-new-", dir=parent) as temp:
        staging = Path(temp)
        names = {"proot": "proot", "loader": "proot", "talloc": "libtalloc", "shmem": "libandroid-shmem"}
        for label, (source_member, destination) in NATIVE.items():
            contents = read_member(downloaded[names[label]], source_member)
            check_elf(contents, label, arch["machine"], abi)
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
        run_patchelf("--remove-rpath", str(shmem), exe=patchelf)

        needed = run_patchelf("--print-needed", str(main), exe=patchelf).splitlines()
        if "libtalloc.so" not in needed or "libtalloc.so.2" in needed:
            raise ValueError("PRoot talloc dependency rewrite failed")
        if "libandroid-shmem.so" not in needed:
            raise ValueError("PRoot lacks required Android shared-memory dependency")

        info = {
            "source": "live Termux package index",
            "abi": abi,
            "packages": package_manifest(resolved),
            "files": {path.name: sha256(path.read_bytes()) for path in sorted(staging.glob("*.so"))},
            "needed": needed,
        }
        (staging / "proot-build.json").write_text(json.dumps(info, indent=2, sort_keys=True) + "\n")
        if output.is_symlink():
            raise ValueError("Refusing symlink output: {output}")
        if output.exists():
            if not output.is_dir():
                raise ValueError("Refusing non-directory output: {output}")
            shutil.rmtree(output)
        output.mkdir(parents=True)
        for path in staging.iterdir():
            shutil.copy2(path, output / path.name)
        print(f"Prepared PRoot {resolved['proot']['Version']} for {arch['label']}: {output}")
        return info


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", choices=[*ARCHES, "all"], default="all")
    parser.add_argument("--output-root", type=Path, default=Path("app/build/generated/proot-libs"))
    parser.add_argument("--output", type=Path, default=None,
                        help="single-ABI output directory (overrides --output-root/<abi>)")
    parser.add_argument("--cache", type=Path, default=Path("app/build/proot-downloads"))
    parser.add_argument("--patchelf", default="patchelf")
    args = parser.parse_args()
    abis = list(ARCHES) if args.abi == "all" else [args.abi]
    if args.output is not None and len(abis) != 1:
        parser.error("--output requires a single --abi")
    targets = {abi: (args.output or (args.output_root / abi)) for abi in abis}
    for abi, output in targets.items():
        if verify_output(output, abi):
            print(f"Verified existing PRoot for {abi}")
            continue
        try:
            prepare(abi, output, cache=args.cache, patchelf=args.patchelf)
        except Exception as exc:
            print(f"PRoot preparation failed, APK build must STOP: {exc}", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
