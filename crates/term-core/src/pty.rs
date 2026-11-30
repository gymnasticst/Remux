//! Pseudo-terminal + child process (Linux/Android). No allocation happens in the child
//! between `fork` and `execve`; everything is prepared beforehand.

use std::ffi::CString;
use std::io;
use std::os::raw::{c_char, c_int};

pub struct Pty {
    master: c_int,
    pid: libc::pid_t,
}

fn cstr(s: &str) -> io::Result<CString> {
    CString::new(s).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "NUL in string"))
}

impl Pty {
    /// Start `argv[0]` (resolved by the caller, absolute path) with `args` as argv and `env` as "K=V" strings.
    pub fn spawn(program: &str, args: &[String], env: &[String], cwd: &str, cols: u16, rows: u16) -> io::Result<Pty> {
        let c_prog = cstr(program)?;
        let c_args: Vec<CString> = args.iter().map(|s| cstr(s)).collect::<io::Result<_>>()?;
        let c_env: Vec<CString> = env.iter().map(|s| cstr(s)).collect::<io::Result<_>>()?;
        let c_cwd = cstr(cwd)?;
        let mut argv: Vec<*const c_char> = c_args.iter().map(|c| c.as_ptr()).collect();
        argv.push(std::ptr::null());
        let mut envp: Vec<*const c_char> = c_env.iter().map(|c| c.as_ptr()).collect();
        envp.push(std::ptr::null());

        unsafe {
            let master = libc::open(b"/dev/ptmx\0".as_ptr() as *const c_char, libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC);
            if master < 0 {
                return Err(io::Error::last_os_error());
            }
            let fail = |master: c_int| -> io::Error {
                let e = io::Error::last_os_error();
                libc::close(master);
                e
            };
            if libc::grantpt(master) != 0 || libc::unlockpt(master) != 0 {
                return Err(fail(master));
            }
            let mut name = [0 as c_char; 128];
            if libc::ptsname_r(master, name.as_mut_ptr(), name.len()) != 0 {
                return Err(fail(master));
            }
            let ws = libc::winsize { ws_row: rows, ws_col: cols, ws_xpixel: 0, ws_ypixel: 0 };
            libc::ioctl(master, libc::TIOCSWINSZ as _, &ws);
            let mut tio: libc::termios = std::mem::zeroed();
            if libc::tcgetattr(master, &mut tio) == 0 {
                tio.c_iflag |= libc::IUTF8;
                libc::tcsetattr(master, libc::TCSANOW, &tio);
            }

            let pid = libc::fork();
            if pid < 0 {
                return Err(fail(master));
            }
            if pid == 0 {
                // Child: only async-signal-safe calls from here on.
                libc::setsid();
                let slave = libc::open(name.as_ptr(), libc::O_RDWR);
                if slave < 0 {
                    libc::_exit(126);
                }
                libc::ioctl(slave, libc::TIOCSCTTY as _, 0);
                libc::dup2(slave, 0);
                libc::dup2(slave, 1);
                libc::dup2(slave, 2);
                if slave > 2 {
                    libc::close(slave);
                }
                for fd in 3..256 {
                    libc::close(fd);
                }
                let mut set: libc::sigset_t = std::mem::zeroed();
                libc::sigemptyset(&mut set);
                libc::sigprocmask(libc::SIG_SETMASK, &set, std::ptr::null_mut());
                for sig in 1..32 {
                    if sig != libc::SIGKILL && sig != libc::SIGSTOP {
                        libc::signal(sig, libc::SIG_DFL);
                    }
                }
                if libc::chdir(c_cwd.as_ptr()) != 0 {
                    // keep going in the inherited directory
                }
                libc::execve(c_prog.as_ptr(), argv.as_ptr(), envp.as_ptr());
                let msg = b"exec failed\r\n";
                libc::write(2, msg.as_ptr() as *const _, msg.len());
                libc::_exit(127);
            }
            Ok(Pty { master, pid })
        }
    }

    pub fn pid(&self) -> i32 {
        self.pid as i32
    }

    /// Blocking read. Returns Ok(0) at end of session (child closed the slave / EIO).
    pub fn read(&self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let n = unsafe { libc::read(self.master, buf.as_mut_ptr() as *mut _, buf.len()) };
            if n >= 0 {
                return Ok(n as usize);
            }
            let e = io::Error::last_os_error();
            match e.raw_os_error() {
                Some(libc::EINTR) => continue,
                Some(libc::EIO) => return Ok(0),
                _ => return Err(e),
            }
        }
    }

    pub fn write_all(&self, mut data: &[u8]) -> io::Result<()> {
        while !data.is_empty() {
            let n = unsafe { libc::write(self.master, data.as_ptr() as *const _, data.len()) };
            if n < 0 {
                let e = io::Error::last_os_error();
                if e.raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                return Err(e);
            }
            data = &data[n as usize..];
        }
        Ok(())
    }

    pub fn resize(&self, cols: u16, rows: u16) {
        let ws = libc::winsize { ws_row: rows, ws_col: cols, ws_xpixel: 0, ws_ypixel: 0 };
        unsafe {
            libc::ioctl(self.master, libc::TIOCSWINSZ as _, &ws);
        }
    }

    /// Send a signal to the child's process group.
    pub fn signal(&self, sig: i32) {
        unsafe {
            libc::kill(-self.pid, sig);
        }
    }

    /// Wait for the child to exit; returns its exit code (128+signal if killed).
    pub fn wait(&self) -> i32 {
        let mut status: c_int = 0;
        loop {
            let r = unsafe { libc::waitpid(self.pid, &mut status, 0) };
            if r < 0 {
                if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                return -1;
            }
            break;
        }
        if libc::WIFEXITED(status) {
            libc::WEXITSTATUS(status)
        } else if libc::WIFSIGNALED(status) {
            128 + libc::WTERMSIG(status)
        } else {
            -1
        }
    }
}

impl Drop for Pty {
    fn drop(&mut self) {
        unsafe {
            libc::close(self.master);
        }
    }
}
