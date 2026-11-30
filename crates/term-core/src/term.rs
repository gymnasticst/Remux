//! `Terminal` = parser + screen, plus input encoding bound to the current modes.

use crate::key;
use crate::parser::Parser;
use crate::screen::Screen;

pub struct Terminal {
    parser: Parser,
    pub screen: Screen,
    scratch: Vec<u32>,
}

impl Terminal {
    pub fn new(cols: usize, rows: usize, scrollback_bytes: usize) -> Terminal {
        Terminal { parser: Parser::new(), screen: Screen::new(cols, rows, scrollback_bytes), scratch: Vec::new() }
    }

    /// Feed output bytes produced by the child process.
    pub fn feed(&mut self, data: &[u8]) {
        self.parser.advance_slice(&mut self.screen, data);
    }

    pub fn resize(&mut self, cols: usize, rows: usize) {
        self.screen.resize(cols, rows);
    }

    pub fn take_responses(&mut self) -> Vec<u8> {
        self.screen.take_responses()
    }

    pub fn key_bytes(&self, k: i32, ch: u32, mods: i32) -> Vec<u8> {
        let mut out = Vec::with_capacity(8);
        key::encode_key(k, ch, mods, self.screen.modes.app_cursor, &mut out);
        out
    }

    pub fn mouse_bytes(&self, button: i32, action: i32, x: usize, y: usize, mods: i32) -> Option<Vec<u8>> {
        let mut out = Vec::with_capacity(16);
        let m = &self.screen.modes;
        if key::encode_mouse(m.mouse, m.mouse_sgr, button, action, x, y, mods, &mut out) {
            Some(out)
        } else {
            None
        }
    }

    pub fn paste_bytes(&self, text: &str) -> Vec<u8> {
        key::encode_paste(text, self.screen.modes.bracketed_paste)
    }

    pub fn focus_bytes(&self, focused: bool) -> Option<Vec<u8>> {
        if self.screen.modes.focus_events {
            Some(if focused { b"\x1b[I".to_vec() } else { b"\x1b[O".to_vec() })
        } else {
            None
        }
    }

    /// Fill and return the snapshot words for the current viewport.
    pub fn snapshot_words(&mut self) -> &[u32] {
        let n = self.screen.snapshot_len();
        let mut buf = std::mem::take(&mut self.scratch);
        buf.resize(n, 0);
        self.screen.snapshot(&mut buf);
        self.scratch = buf;
        &self.scratch
    }
}
