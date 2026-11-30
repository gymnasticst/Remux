//! Command line and environment for a Debian session launched through PRoot.

use std::path::{Path, PathBuf};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LaunchMode {
    /// Debian userland inside PRoot (the default).
    Proot,
    /// Android's own shell, no PRoot: always available, and the fallback when
    /// no rootfs has been installed yet.
    Native,
}

#[derive(Clone, Debug)]
pub struct LaunchOptions {
    pub mode: LaunchMode,
    pub rootfs: PathBuf,
    pub proot: PathBuf,
    pub cwd: String,
    pub term: String,
    pub extra_env: Vec<(String, String)>,
    /// Extra bind mounts as `(android path, path inside Debian)`, used for
    /// shared storage.
    pub extra_binds: Vec<(String, String)>,
}

impl LaunchOptions {
    pub fn proot(rootfs: impl Into<PathBuf>, proot: impl Into<PathBuf>) -> Self {
        LaunchOptions {
            mode: LaunchMode::Proot,
            rootfs: rootfs.into(),
            proot: proot.into(),
            cwd: "/root".into(),
            term: "xterm-256color".into(),
            extra_env: Vec::new(),
            extra_binds: Vec::new(),
        }
    }

    pub fn native() -> Self {
        LaunchOptions {
            mode: LaunchMode::Native,
            rootfs: PathBuf::new(),
            proot: PathBuf::new(),
            cwd: "/".into(),
            term: "xterm-256color".into(),
            extra_env: Vec::new(),
            extra_binds: Vec::new(),
        }
    }

    /// Arguments after the executable name.
    pub fn args(&self) -> Vec<String> {
        match self.mode {
            LaunchMode::Native => vec!["-l".into()],
            LaunchMode::Proot => self.args_for_command(&["/bin/bash", "-l"]),
        }
    }

    /// PRoot arguments followed by an arbitrary command, used for one-shot
    /// provisioning runs.
    pub fn args_for_command(&self, command: &[&str]) -> Vec<String> {
        match self.mode {
            LaunchMode::Native => command.iter().map(|part| (*part).to_string()).collect(),
            LaunchMode::Proot => self.proot_args(command),
        }
    }

    /// The program that gets spawned.
    pub fn program(&self) -> PathBuf {
        match self.mode {
            LaunchMode::Native => PathBuf::from("/system/bin/sh"),
            LaunchMode::Proot => self.proot.clone(),
        }
    }

    pub fn env(&self) -> Vec<(String, String)> {
        let mut env = match self.mode {
            LaunchMode::Native => vec![
                ("HOME".into(), "/data/local/tmp".into()),
                ("PATH".into(), "/system/bin:/system/xbin".into()),
                ("SHELL".into(), "/system/bin/sh".into()),
            ],
            LaunchMode::Proot => vec![
                ("HOME".into(), "/root".into()),
                ("PATH".into(), "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".into()),
                ("SHELL".into(), "/bin/bash".into()),
                ("LANG".into(), "C.UTF-8".into()),
                ("LC_ALL".into(), "C.UTF-8".into()),
                ("DEBIAN_FRONTEND".into(), "noninteractive".into()),
            ],
        };
        env.push(("TERM".into(), self.term.clone()));
        env.extend(self.extra_env.iter().cloned());
        env
    }

    fn proot_args(&self, command: &[&str]) -> Vec<String> {
        let rootfs = self.rootfs.to_string_lossy().into_owned();
        let shm = self.rootfs.join("tmp").to_string_lossy().into_owned();
        let mut args: Vec<String> = vec![
            "--kill-on-exit".into(),
            "--link2symlink".into(),
            "-0".into(),
            "-r".into(),
            rootfs.clone(),
            "-b".into(),
            "/dev".into(),
            "-b".into(),
            "/proc".into(),
            "-b".into(),
            "/sys".into(),
            "-b".into(),
            "/dev/urandom:/dev/random".into(),
            "-b".into(),
            "/proc/self/fd:/dev/fd".into(),
            "-b".into(),
            "/proc/self/fd/0:/dev/stdin".into(),
            "-b".into(),
            "/proc/self/fd/1:/dev/stdout".into(),
            "-b".into(),
            "/proc/self/fd/2:/dev/stderr".into(),
            "-b".into(),
            format!("{shm}:/dev/shm"),
            "-w".into(),
            self.cwd.clone(),
        ];
        for (android, debian) in &self.extra_binds {
            args.push("-b".into());
            args.push(format!("{android}:{debian}"));
        }
        for (key, value) in self.env() {
            args.push("-e".into());
            args.push(format!("{key}={value}"));
        }
        args.extend(command.iter().map(|part| (*part).to_string()));
        args
    }
}

/// Absolute path of the default rootfs for an app data directory.
pub fn rootfs_path(data_dir: &Path) -> PathBuf {
    data_dir.join("debian")
}

/// Absolute path of the bundled PRoot binary.
pub fn proot_path(data_dir: &Path) -> PathBuf {
    data_dir.join("bin").join("proot")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_launch_uses_android_shell() {
        let opts = LaunchOptions::native();
        assert_eq!(opts.program(), PathBuf::from("/system/bin/sh"));
        assert_eq!(opts.args(), vec!["-l".to_string()]);
        let env = opts.env();
        assert!(env.iter().any(|(k, v)| k == "TERM" && v == "xterm-256color"));
    }

    #[test]
    fn proot_arguments_bind_devices_and_rootfs() {
        let opts = LaunchOptions::proot("/data/app/debian", "/data/app/bin/proot");
        let args = opts.args();
        assert_eq!(args[0], "--kill-on-exit");
        assert!(args.contains(&"/data/app/debian".to_string()));
        assert!(args.windows(2).any(|w| w == ["-b", "/dev"]));
        assert!(args.contains(&"/data/app/debian/tmp:/dev/shm".to_string()));
        assert!(args.windows(2).any(|w| w == ["-w", "/root"]));
        assert_eq!(args[args.len() - 2..], ["/bin/bash".to_string(), "-l".to_string()]);
    }

    #[test]
    fn every_environment_entry_is_exported_into_proot() {
        let mut opts = LaunchOptions::proot("/r", "/p");
        opts.extra_env.push(("FOO".into(), "bar".into()));
        let args = opts.args();
        assert!(args.windows(2).any(|w| w == ["-e", "TERM=xterm-256color"]));
        assert!(args.windows(2).any(|w| w == ["-e", "FOO=bar"]));
    }

    #[test]
    fn extra_binds_become_bind_mounts() {
        let mut opts = LaunchOptions::proot("/r", "/p");
        opts.extra_binds.push(("/storage/emulated/0/Download".into(), "/sdcard/Download".into()));
        let args = opts.args();
        assert!(args.windows(2).any(|w| w == ["-b", "/storage/emulated/0/Download:/sdcard/Download"]));
    }

    #[test]
    fn paths_live_under_app_data() {
        let data = Path::new("/data/user/0/io.rustterm.app/files");
        assert_eq!(rootfs_path(data), data.join("debian"));
        assert_eq!(proot_path(data), data.join("bin/proot"));
    }
}
