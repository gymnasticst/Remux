//! Bridge between the Android app and the Rust core.
//!
//! [`Engine`] is plain Rust (and unit-tested on the host); the `Java_*`
//! functions below are the thin JNI layer the Kotlin app calls.

use std::path::PathBuf;
use term_core::Terminal;
#[cfg(unix)]
use term_session::{LaunchMode, LaunchOptions, Session};

pub mod android;

pub struct Engine {
    term: Terminal,
    #[cfg(unix)]
    session: Option<Session>,
    #[cfg(unix)]
    data_dir: PathBuf,
    #[cfg(unix)]
    mode: LaunchMode,
    eof: bool,
    #[cfg(unix)]
    exit: Option<i32>,
}

impl Engine {
    pub fn new(rows: u16, cols: u16) -> Self {
        Engine {
            term: Terminal::new(rows as usize, cols as usize),
            #[cfg(unix)]
            session: None,
            #[cfg(unix)]
            data_dir: PathBuf::new(),
            #[cfg(unix)]
            mode: LaunchMode::Native,
            eof: false,
            #[cfg(unix)]
            exit: None,
        }
    }

    pub fn terminal(&self) -> &Terminal {
        &self.term
    }

    pub fn terminal_mut(&mut self) -> &mut Terminal {
        &mut self.term
    }

    pub fn eof(&self) -> bool {
        self.eof
    }

    /// Feeds bytes that did not come from the shell (tests, replay).
    pub fn feed(&mut self, bytes: &[u8]) {
        self.term.feed(bytes);
    }

    /// Starts the shell: Debian under PRoot when `proot` is present, Android's
    /// own shell otherwise.
    #[cfg(unix)]
    pub fn start(&mut self, data_dir: impl Into<PathBuf>, proot: ProotSetup) -> Result<(), String> {
        use term_session::{proot_path, rootfs_path};

        let data_dir = data_dir.into();
        let rootfs = rootfs_path(&data_dir);
        let proot_bin = proot_path(&data_dir);
        let (mode, mut options) = if proot.use_proot && term_session::bootstrap::is_installed(&rootfs) && proot_bin.exists() {
            (LaunchMode::Proot, LaunchOptions::proot(rootfs.clone(), proot_bin))
        } else {
            (LaunchMode::Native, LaunchOptions::native())
        };
        if mode == LaunchMode::Proot {
            let libs = data_dir.join("proot-env").join("usr/lib");
            let tmp = data_dir.join("tmp");
            let _ = std::fs::create_dir_all(&tmp);
            options.extra_env.push(("LD_LIBRARY_PATH".into(), libs.to_string_lossy().into_owned()));
            options.extra_env.push(("PROOT_TMP_DIR".into(), tmp.to_string_lossy().into_owned()));
            if !proot.sdcard.as_os_str().is_empty() {
                let sdcard: &std::path::Path = &proot.sdcard;
                // Best effort: a missing /storage mount must not kill the shell.
                let _ = term_session::storage::setup(&rootfs, sdcard);
                options.extra_binds = term_session::storage::default_binds(sdcard)
                    .into_iter()
                    .map(|b| (b.android, b.debian))
                    .collect();
            }
        }
        let rows = self.term.rows() as u16;
        let cols = self.term.cols() as u16;
        let session = Session::spawn(&options, rows, cols).map_err(|e| e.to_string())?;
        self.session = Some(session);
        self.data_dir = data_dir;
        self.mode = mode;
        self.eof = false;
        Ok(())
    }

    #[cfg(unix)]
    pub fn mode(&self) -> LaunchMode {
        self.mode
    }

    /// Reads whatever the shell produced, up to `timeout_ms`, and feeds it to
    /// the emulator. Returns the number of bytes consumed.
    pub fn pump(&mut self, timeout_ms: i32) -> usize {
        #[cfg(unix)]
        {
            let Some(session) = self.session.as_mut() else {
                return 0;
            };
            let mut buf = [0u8; 8192];
            let mut total = 0;
            while let Ok(Some(n)) = session.read_timeout(&mut buf, if total == 0 { timeout_ms } else { 0 }) {
                self.term.feed(&buf[..n]);
                total += n;
                if self.term.bell_count() > 0 {
                    self.term.take_replies();
                }
            }
            if total == 0 {
                if let Ok(Some(status)) = session.try_wait() {
                    self.exit = Some(term_session::exit_code(status));
                    self.eof = true;
                }
            }
            total
        }
        #[cfg(not(unix))]
        {
            let _ = timeout_ms;
            0
        }
    }

    #[cfg(unix)]
    pub fn write(&mut self, data: &[u8]) -> Result<(), String> {
        match self.session.as_mut() {
            Some(session) => session.write(data).map_err(|e| e.to_string()),
            None => Err("session is not running".into()),
        }
    }

    #[cfg(not(unix))]
    pub fn write(&mut self, _data: &[u8]) -> Result<(), String> {
        Err("unsupported platform".into())
    }

    #[cfg(unix)]
    pub fn resize(&mut self, rows: u16, cols: u16) -> Result<(), String> {
        self.term.resize(rows as usize, cols as usize);
        if let Some(session) = self.session.as_mut() {
            session.resize(rows, cols).map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    #[cfg(not(unix))]
    pub fn resize(&mut self, rows: u16, cols: u16) -> Result<(), String> {
        self.term.resize(rows as usize, cols as usize);
        Ok(())
    }

    /// Serialised screen for the renderer, with `scroll_back` history lines.
    pub fn frame(&self, scroll_back: usize) -> Vec<u8> {
        let mut out = Vec::new();
        self.term.encode_viewport(scroll_back.min(self.term.scrollback_len()), &mut out);
        out
    }

    pub fn title(&self) -> String {
        self.term.title().to_string()
    }

    pub fn history(&self) -> usize {
        self.term.scrollback_len()
    }

    pub fn exit_code(&self) -> i32 {
        #[cfg(unix)]
        {
            self.exit.unwrap_or(-1)
        }
        #[cfg(not(unix))]
        {
            -1
        }
    }

    #[cfg(unix)]
    pub fn stop(&mut self) {
        if let Some(mut session) = self.session.take() {
            let _ = session.kill();
        }
        self.eof = true;
    }

    /// Verifies and unpacks a downloaded Debian image into `<data>/debian`.
    pub fn install_rootfs(data_dir: &std::path::Path, archive: &std::path::Path, sha256: &str) -> Result<usize, String> {
        let bytes = std::fs::read(archive).map_err(|e| e.to_string())?;
        let dest = term_session::rootfs_path(data_dir);
        let count = term_session::bootstrap::install(&bytes, sha256, &dest).map_err(|e| e.to_string())?;
        term_session::bootstrap::prepare(&dest).map_err(|e| e.to_string())?;
        Ok(count)
    }

    pub fn readiness(data_dir: &std::path::Path) -> term_session::Readiness {
        term_session::readiness(data_dir)
    }

    /// Unpacks a Termux `.deb` (PRoot and its libraries) into `dest`.
    pub fn install_deb(bytes: &[u8], dest: &std::path::Path) -> Result<usize, String> {
        term_session::deb::extract_deb(bytes, dest).map_err(|e| e.to_string())
    }

    /// Installs base packages and Node.js 24 inside the Debian rootfs.
    #[cfg(unix)]
    pub fn provision(data_dir: &std::path::Path) -> Result<term_session::provision::ProvisionResult, String> {
        term_session::provision::run(
            &term_session::rootfs_path(data_dir),
            &term_session::proot_path(data_dir),
            data_dir,
        )
    }

    /// Binds Android shared storage into the Debian rootfs, the equivalent of
    /// `termux-setup-storage`.
    pub fn setup_storage(rootfs: &std::path::Path, sdcard: &std::path::Path) -> Result<usize, String> {
        term_session::storage::setup(rootfs, sdcard).map_err(|e| e.to_string())
    }

    /// 1 when the last `start` used PRoot, 0 for the native shell.
    #[cfg(unix)]
    pub fn launch_mode(&self) -> u8 {
        match self.mode {
            LaunchMode::Proot => 1,
            LaunchMode::Native => 0,
        }
    }

    pub fn image_url(abi: &str) -> Option<(&'static str, &'static str)> {
        let arch = term_session::Arch::from_android_abi(abi)?;
        let image = term_session::bootstrap::image(arch);
        Some((image.url, image.sha256))
    }

    #[cfg(not(unix))]
    pub fn stop(&mut self) {
        self.eof = true;
    }
}

#[derive(Clone, Debug, Default)]
pub struct ProotSetup {
    pub use_proot: bool,
    /// Android shared storage root; empty disables the storage setup.
    pub sdcard: std::path::PathBuf,
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    #[test]
    fn engine_renders_fed_output() {
        let mut engine = Engine::new(4, 20);
        engine.feed(b"\x1b[32mok\x1b[0m");
        let frame = engine.frame(0);
        assert_eq!(frame.len(), 9 + 4 * 20 * 13);
        let rows = u16::from_le_bytes([frame[0], frame[1]]);
        assert_eq!(rows, 4);
        assert_eq!(engine.title(), "");
    }

    #[test]
    fn engine_runs_a_shell_and_pumps_output() {
        let mut engine = Engine::new(10, 40);
        let args = vec!["-c".to_string(), "printf 'engine-ok'".to_string()];
        let env = vec![("TERM".to_string(), "xterm-256color".to_string())];
        let session = Session::spawn_with(std::path::Path::new("/bin/sh"), &args, &env, "/tmp", 10, 40)
            .expect("spawn");
        engine.session = Some(session);
        for _ in 0..50 {
            engine.pump(100);
            if engine.terminal().screen()[0].text().contains("engine-ok") {
                break;
            }
        }
        assert_eq!(engine.terminal().screen()[0].text(), "engine-ok");
        assert_eq!(engine.write(b"x").is_ok(), true);
        engine.stop();
        assert!(engine.eof());
    }

    #[test]
    fn resize_updates_both_sides() {
        let mut engine = Engine::new(10, 40);
        engine.resize(24, 80).unwrap();
        assert_eq!((engine.terminal().rows(), engine.terminal().cols()), (24, 80));
    }
}
