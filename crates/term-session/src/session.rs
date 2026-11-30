//! A pty-backed shell session.
//!
//! On Android the child is `proot` (or `/system/bin/sh` for the native mode);
//! on the host it is any program, which keeps the whole thing testable without
//! an emulator.

use crate::args::LaunchOptions;
#[cfg(unix)]
use std::fs::File;
#[cfg(unix)]
use std::io::{self, Read, Write};
#[cfg(unix)]
use std::os::fd::{AsRawFd, FromRawFd, RawFd};
#[cfg(unix)]
use std::os::unix::process::{CommandExt, ExitStatusExt};
#[cfg(unix)]
use std::path::Path;
#[cfg(unix)]
use std::process::{Child, Command, ExitStatus, Stdio};

#[cfg(unix)]
pub struct Session {
    master: File,
    child: Child,
}

#[cfg(unix)]
impl Session {
    pub fn spawn(opts: &LaunchOptions, rows: u16, cols: u16) -> io::Result<Session> {
        let env = opts.env();
        Session::spawn_with(&opts.program(), &opts.args(), &env, opts.cwd.as_str(), rows, cols)
    }

    /// Spawns `program` attached to a fresh pty sized `rows` x `cols`.
    pub fn spawn_with(
        program: &Path,
        args: &[String],
        env: &[(String, String)],
        cwd: &str,
        rows: u16,
        cols: u16,
    ) -> io::Result<Session> {
        let (master, slave) = open_pty(rows, cols)?;
        let mut command = Command::new(program);
        command.args(args);
        command.env_clear();
        for (key, value) in env {
            command.env(key, value);
        }
        if Path::new(cwd).is_dir() {
            command.current_dir(cwd);
        }
        // std duplicates these into fds 0/1/2 in the child.
        command.stdin(unsafe { Stdio::from_raw_fd(dup(slave)?) });
        command.stdout(unsafe { Stdio::from_raw_fd(dup(slave)?) });
        command.stderr(unsafe { Stdio::from_raw_fd(dup(slave)?) });
        unsafe {
            command.pre_exec(|| {
                if libc::setsid() < 0 {
                    return Err(io::Error::last_os_error());
                }
                if libc::ioctl(0, libc::TIOCSCTTY as _, 0) < 0 {
                    return Err(io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let child = command.spawn()?;
        unsafe { libc::close(slave) };
        Ok(Session { master, child })
    }

    pub fn pid(&self) -> u32 {
        self.child.id()
    }

    /// Writes user input to the shell.
    pub fn write(&mut self, data: &[u8]) -> io::Result<()> {
        self.master.write_all(data)?;
        self.master.flush()
    }

    /// Waits up to `timeout_ms` for output. `Ok(None)` means "nothing yet".
    pub fn read_timeout(&mut self, buf: &mut [u8], timeout_ms: i32) -> io::Result<Option<usize>> {
        let fd = self.master.as_raw_fd();
        let mut pollfd = libc::pollfd { fd, events: libc::POLLIN, revents: 0 };
        let ready = unsafe { libc::poll(&mut pollfd, 1, timeout_ms) };
        if ready < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                return Ok(None);
            }
            return Err(err);
        }
        if ready == 0 {
            return Ok(None);
        }
        match self.master.read(buf) {
            Ok(0) => Ok(None),
            Ok(n) => Ok(Some(n)),
            Err(err) if err.kind() == io::ErrorKind::Interrupted => Ok(None),
            Err(err) => Err(err),
        }
    }

    pub fn resize(&mut self, rows: u16, cols: u16) -> io::Result<()> {
        let ws = libc::winsize { ws_row: rows, ws_col: cols, ws_xpixel: 0, ws_ypixel: 0 };
        let rc = unsafe { libc::ioctl(self.master.as_raw_fd(), libc::TIOCSWINSZ, &ws) };
        if rc != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    pub fn try_wait(&mut self) -> io::Result<Option<ExitStatus>> {
        self.child.try_wait()
    }

    pub fn wait(&mut self) -> io::Result<ExitStatus> {
        self.child.wait()
    }

    pub fn kill(&mut self) -> io::Result<()> {
        // The child is a session leader; its whole group goes down with it.
        unsafe {
            libc::kill(-(self.child.id() as i32), libc::SIGHUP);
        }
        let _ = self.child.kill();
        let _ = self.child.wait();
        Ok(())
    }
}

#[cfg(unix)]
impl Drop for Session {
    fn drop(&mut self) {
        let _ = self.kill();
    }
}

#[cfg(unix)]
fn dup(fd: RawFd) -> io::Result<RawFd> {
    let copy = unsafe { libc::dup(fd) };
    if copy < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(copy)
}

#[cfg(unix)]
fn open_pty(rows: u16, cols: u16) -> io::Result<(File, RawFd)> {
    let mut master: RawFd = -1;
    let mut slave: RawFd = -1;
    let ws = libc::winsize { ws_row: rows, ws_col: cols, ws_xpixel: 0, ws_ypixel: 0 };
    let rc = unsafe {
        libc::openpty(&mut master, &mut slave, std::ptr::null_mut(), std::ptr::null(), &ws)
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok((unsafe { File::from_raw_fd(master) }, slave))
}

/// Exit status as a shell-style code.
#[cfg(unix)]
pub fn exit_code(status: ExitStatus) -> i32 {
    status.code().unwrap_or_else(|| 128 + status.signal().unwrap_or(0))
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    fn read_until(session: &mut Session, needle: &str) -> String {
        let mut out = String::new();
        let mut buf = [0u8; 4096];
        for _ in 0..200 {
            match session.read_timeout(&mut buf, 100).unwrap() {
                Some(n) => out.push_str(&String::from_utf8_lossy(&buf[..n])),
                None => continue,
            }
            if out.contains(needle) {
                break;
            }
        }
        out
    }

    #[test]
    fn runs_a_command_and_captures_output() {
        let env = vec![("TERM".to_string(), "xterm-256color".to_string())];
        let args = vec!["-c".to_string(), "printf 'hello-pty'".to_string()];
        let mut session =
            Session::spawn_with(Path::new("/bin/sh"), &args, &env, "/tmp", 24, 80).unwrap();
        let out = read_until(&mut session, "hello-pty");
        assert!(out.contains("hello-pty"), "output was {out:?}");
        let status = session.wait().unwrap();
        assert_eq!(exit_code(status), 0);
    }

    #[test]
    fn input_reaches_the_shell() {
        let args = vec!["-c".to_string(), "read line; printf 'got:%s' \"$line\"".to_string()];
        let mut session = Session::spawn_with(Path::new("/bin/sh"), &args, &[], "/tmp", 24, 80).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(100));
        session.write(b"ping\n").unwrap();
        let out = read_until(&mut session, "got:ping");
        assert!(out.contains("got:ping"), "output was {out:?}");
    }

    #[test]
    fn resize_is_applied_to_the_pty() {
        let args = vec!["-c".to_string(), "sleep 2".to_string()];
        let mut session = Session::spawn_with(Path::new("/bin/sh"), &args, &[], "/tmp", 24, 80).unwrap();
        session.resize(40, 120).unwrap();
        let ws = unsafe { libc::winsize { ws_row: 0, ws_col: 0, ws_xpixel: 0, ws_ypixel: 0 } };
        let mut ws = ws;
        let rc = unsafe { libc::ioctl(session.master.as_raw_fd(), libc::TIOCGWINSZ, &mut ws) };
        assert_eq!(rc, 0);
        assert_eq!((ws.ws_row, ws.ws_col), (40, 120));
    }

    #[test]
    fn dropping_the_session_kills_the_child() {
        let args = vec!["-c".to_string(), "sleep 30".to_string()];
        let mut session = Session::spawn_with(Path::new("/bin/sh"), &args, &[], "/tmp", 24, 80).unwrap();
        let pid = session.pid();
        drop(session);
        let mut gone = false;
        for _ in 0..50 {
            std::thread::sleep(std::time::Duration::from_millis(100));
            if !Path::new(&format!("/proc/{pid}")).exists() {
                gone = true;
                break;
            }
            if let Ok(stat) = std::fs::read_to_string(format!("/proc/{pid}/stat")) {
                if stat.contains(") Z ") {
                    gone = true;
                    break;
                }
            }
        }
        assert!(gone, "child {pid} survived the session drop");
    }
}
