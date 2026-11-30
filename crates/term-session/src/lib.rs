//! Everything needed to run a Debian userland on Android: the PRoot command
//! line, the rootfs installer and a pty-backed session.

pub mod args;
pub mod bootstrap;
pub mod deb;
pub mod provision;
pub mod storage;
#[cfg(unix)]
pub mod session;

pub use args::{rootfs_path, proot_path, LaunchMode, LaunchOptions};
pub use bootstrap::{Arch, Image};
#[cfg(unix)]
pub use session::{exit_code, Session};

/// One-call setup check used by the app's first screen.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Readiness {
    pub rootfs_installed: bool,
    pub proot_present: bool,
}

impl Readiness {
    pub fn ready(&self) -> bool {
        self.rootfs_installed && self.proot_present
    }
}

pub fn readiness(data_dir: &std::path::Path) -> Readiness {
    let rootfs = rootfs_path(data_dir);
    Readiness {
        rootfs_installed: bootstrap::is_installed(&rootfs),
        proot_present: proot_path(data_dir).exists(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn readiness_requires_both_parts() {
        let dir = std::env::temp_dir().join(format!("rustterm-ready-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        assert_eq!(
            readiness(&dir),
            Readiness { rootfs_installed: false, proot_present: false }
        );
        std::fs::create_dir_all(dir.join("bin")).unwrap();
        std::fs::write(dir.join("bin/proot"), b"").unwrap();
        std::fs::create_dir_all(dir.join("debian/bin")).unwrap();
        std::fs::write(dir.join("debian/bin/bash"), b"").unwrap();
        std::fs::create_dir_all(dir.join("debian/usr/bin")).unwrap();
        std::fs::write(dir.join("debian/usr/bin/dpkg"), b"").unwrap();
        assert!(readiness(&dir).ready());
        std::fs::remove_dir_all(&dir).ok();
    }
}
