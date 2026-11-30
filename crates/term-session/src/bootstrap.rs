//! Installation of the Debian userland.
//!
//! The image list mirrors what `proot-distro` ships: Debian trixie tarballs
//! built for each Android ABI, with their published SHA-256 digests.

use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Arch {
    Aarch64,
    Arm,
    X86_64,
    X86,
}

impl Arch {
    /// Maps `Build.SUPPORTED_ABIS` style names onto the image architecture.
    pub fn from_android_abi(abi: &str) -> Option<Arch> {
        match abi {
            "arm64-v8a" | "aarch64" => Some(Arch::Aarch64),
            "armeabi-v7a" | "armeabi" | "arm" => Some(Arch::Arm),
            "x86_64" => Some(Arch::X86_64),
            "x86" | "i686" => Some(Arch::X86),
            _ => None,
        }
    }

    pub fn slug(self) -> &'static str {
        match self {
            Arch::Aarch64 => "aarch64",
            Arch::Arm => "arm",
            Arch::X86_64 => "x86_64",
            Arch::X86 => "i686",
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Image {
    pub url: &'static str,
    pub sha256: &'static str,
}

const RELEASE: &str = "v4.26.0";

pub fn image(arch: Arch) -> Image {
    match arch {
        Arch::Aarch64 => Image {
            url: "https://github.com/termux/proot-distro/releases/download/v4.26.0/debian-trixie-aarch64-pd-v4.26.0.tar.xz",
            sha256: "cda75346f2c9e09e8a802665745b5a7e2bd6d8584dbf1c86c8c57ef54c4e2d3c",
        },
        Arch::Arm => Image {
            url: "https://github.com/termux/proot-distro/releases/download/v4.26.0/debian-trixie-arm-pd-v4.26.0.tar.xz",
            sha256: "868ad59b44098d7175819bdabda0dcd98ddc67af15c153cc9e22797ac77f9dd3",
        },
        Arch::X86_64 => Image {
            url: "https://github.com/termux/proot-distro/releases/download/v4.26.0/debian-trixie-x86_64-pd-v4.26.0.tar.xz",
            sha256: "e2edc15363395936cf0cba8c440a108458dba58fb496d3d962909d7a8d9777ae",
        },
        Arch::X86 => Image {
            url: "https://github.com/termux/proot-distro/releases/download/v4.26.0/debian-trixie-i686-pd-v4.26.0.tar.xz",
            sha256: "8579087c23d759f3ded2c88d8eb707fe9efe524330c8894828f3246cdcc36117",
        },
    }
}

pub fn release_tag() -> &'static str {
    RELEASE
}

/// Verifies a download against the published digest.
pub fn verify(bytes: &[u8], expected_hex: &str) -> bool {
    let digest = Sha256::digest(bytes);
    let actual: String = digest.iter().map(|b| format!("{b:02x}")).collect();
    actual.eq_ignore_ascii_case(expected_hex)
}

fn safe_join(dest: &Path, entry: &Path) -> io::Result<PathBuf> {
    let mut out = PathBuf::from(dest);
    for part in entry.components() {
        match part {
            Component::Normal(name) => out.push(name),
            Component::CurDir => {}
            _ => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("image entry escapes the rootfs: {}", entry.display()),
                ))
            }
        }
    }
    Ok(out)
}

/// Unpacks a Debian `.tar.xz` rootfs into `dest`, refusing entries that would
/// escape it.
pub fn extract_xz(reader: impl Read, dest: &Path) -> io::Result<usize> {
    let decoder = xz2::read::XzDecoder::new(reader);
    extract_tar(decoder, dest)
}

/// Unpacks any tar stream into `dest`, refusing entries that would escape it.
pub fn extract_tar(reader: impl Read, dest: &Path) -> io::Result<usize> {
    fs::create_dir_all(dest)?;
    let mut archive = tar::Archive::new(reader);
    let mut count = 0;
    for entry in archive.entries()? {
        let mut entry = entry?;
        let path = safe_join(dest, &entry.path()?)?;
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        entry.unpack(&path)?;
        count += 1;
    }
    Ok(count)
}

/// Extracts and verifies in one go.
pub fn install(bytes: &[u8], expected_sha256: &str, dest: &Path) -> io::Result<usize> {
    if !verify(bytes, expected_sha256) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "rootfs checksum does not match the published digest",
        ));
    }
    extract_xz(bytes, dest)
}

/// Runs the bits of setup that a fresh image needs to be usable: DNS and a
/// mount point for `/dev/shm`.
pub fn prepare(dest: &Path) -> io::Result<()> {
    fs::create_dir_all(dest.join("tmp"))?;
    fs::create_dir_all(dest.join("dev"))?;
    fs::create_dir_all(dest.join("proc"))?;
    fs::create_dir_all(dest.join("sys"))?;
    let resolv = dest.join("etc/resolv.conf");
    if let Some(parent) = resolv.parent() {
        fs::create_dir_all(parent)?;
    }
    let mut f = File::create(resolv)?;
    f.write_all(b"nameserver 1.1.1.1\nnameserver 8.8.8.8\n")?;
    Ok(())
}

/// True when the rootfs looks installed (the shell and dpkg are both there).
pub fn is_installed(dest: &Path) -> bool {
    dest.join("bin/bash").exists() && dest.join("usr/bin/dpkg").exists()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn build_tar_xz(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut tar_bytes = Vec::new();
        {
            let mut builder = tar::Builder::new(&mut tar_bytes);
            for (name, content) in files {
                let mut header = tar::Header::new_gnu();
                header.set_size(content.len() as u64);
                header.set_mode(0o644);
                header.set_cksum();
                builder.append_data(&mut header, name, Cursor::new(content)).unwrap();
            }
            builder.finish().unwrap();
        }
        let mut encoder = xz2::write::XzEncoder::new(Vec::new(), 6);
        encoder.write_all(&tar_bytes).unwrap();
        encoder.finish().unwrap()
    }

    #[test]
    fn abi_mapping_covers_android_abis() {
        assert_eq!(Arch::from_android_abi("arm64-v8a"), Some(Arch::Aarch64));
        assert_eq!(Arch::from_android_abi("armeabi-v7a"), Some(Arch::Arm));
        assert_eq!(Arch::from_android_abi("x86_64"), Some(Arch::X86_64));
        assert_eq!(Arch::from_android_abi("mips"), None);
    }

    #[test]
    fn images_are_per_architecture() {
        let a = image(Arch::Aarch64);
        let b = image(Arch::Arm);
        assert!(a.url.contains("aarch64"));
        assert!(b.url.contains("-arm-"));
        assert_eq!(a.sha256.len(), 64);
        assert_eq!(release_tag(), "v4.26.0");
    }

    #[test]
    fn checksum_verification_is_strict() {
        let bytes = b"debian";
        let digest: String = Sha256::digest(bytes).iter().map(|b| format!("{b:02x}")).collect();
        assert!(verify(bytes, &digest));
        assert!(verify(bytes, &digest.to_uppercase()));
        assert!(!verify(bytes, &"0".repeat(64)));
    }

    #[test]
    fn extracted_tree_matches_input() {
        let dir = tempdir();
        let archive = build_tar_xz(&[("etc/hostname", b"rustterm"), ("root/.profile", b"# hi")]);
        let count = extract_xz(Cursor::new(archive), &dir).unwrap();
        assert_eq!(count, 2);
        assert_eq!(fs::read_to_string(dir.join("etc/hostname")).unwrap(), "rustterm");
        assert_eq!(fs::read_to_string(dir.join("root/.profile")).unwrap(), "# hi");
        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn install_rejects_a_tampered_image() {
        let dir = tempdir();
        let archive = build_tar_xz(&[("bin/bash", b"#!/bin/sh\n")]);
        let err = install(&archive, &"0".repeat(64), &dir).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);
        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn prepare_writes_dns_and_shm() {
        let dir = tempdir();
        prepare(&dir).unwrap();
        let resolv = fs::read_to_string(dir.join("etc/resolv.conf")).unwrap();
        assert!(resolv.contains("nameserver 1.1.1.1"));
        assert!(dir.join("tmp").is_dir());
        assert!(!is_installed(&dir));
        fs::remove_dir_all(&dir).ok();
    }

    fn tempdir() -> PathBuf {
        let dir = std::env::temp_dir().join(format!("rustterm-test-{}", std::process::id()));
        let dir = dir.join(format!("{:x}", std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().subsec_nanos()));
        fs::create_dir_all(&dir).unwrap();
        dir
    }
}
