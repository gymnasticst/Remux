//! term-core: a small, dependency-light terminal emulator core.
//!
//! * `parser`  – VT/ANSI state machine
//! * `screen`  – grid, scrollback, modes, control functions
//! * `key`     – keyboard/mouse/paste encoding
//! * `term`    – parser + screen + input encoding
//! * `pty`     – pseudo-terminal and child process (unix)
//! * `jni_api` – Android/JVM bindings (feature `jni-api`)

pub mod key;
pub mod parser;
pub mod screen;
pub mod term;
pub mod width;

#[cfg(unix)]
pub mod pty;

#[cfg(feature = "jni-api")]
mod jni_api;

pub use term::Terminal;
