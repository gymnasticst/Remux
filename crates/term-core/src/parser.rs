//! A compact VT100/xterm escape-sequence parser.
//!
//! It emits [`Event`]s and owns no screen state, which keeps it easy to test
//! and lets the terminal decide what each sequence means.

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event {
    Print(char),
    Execute(u8),
    Csi { params: Params, private: Option<u8>, final_byte: u8 },
    Esc(char),
    Osc(String),
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Params {
    values: Vec<u32>,
}

impl Params {
    pub fn get(&self, index: usize) -> Option<u32> {
        self.values.get(index).copied()
    }

    /// Parameter with a default for omitted or zero values.
    pub fn or(&self, index: usize, default: u32) -> u32 {
        match self.get(index) {
            Some(0) | None => default,
            Some(v) => v,
        }
    }

    /// `0` and omitted both mean `default`, but an explicit `0` is meaningful
    /// for SGR, so it is exposed as-is.
    pub fn raw(&self, index: usize) -> Option<u32> {
        self.get(index)
    }

    pub fn len(&self) -> usize {
        self.values.len()
    }

    pub fn is_empty(&self) -> bool {
        self.values.is_empty()
    }

    fn push(&mut self, value: u32) {
        if self.values.len() < 32 {
            self.values.push(value);
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
enum State {
    #[default]
    Ground,
    Escape,
    Csi,
    Osc,
}

#[derive(Debug, Default)]
pub struct Parser {
    state: State,
    params: Params,
    private: Option<u8>,
    intermediates: [u8; 2],
    n_intermediates: usize,
    osc: String,
    utf8: Vec<u8>,
    utf8_need: usize,
    digits_open: bool,
    skip_next: bool,
}

impl Parser {
    pub fn new() -> Self {
        Self::default()
    }

    /// Parses `bytes`, pushing every event into `out`.
    pub fn parse(&mut self, bytes: &[u8], out: &mut Vec<Event>) {
        for &byte in bytes {
            self.byte(byte, out);
        }
    }

    fn byte(&mut self, byte: u8, out: &mut Vec<Event>) {
        if self.utf8_need > 0 {
            self.utf8.push(byte);
            if self.utf8.len() == self.utf8_need {
                self.utf8_need = 0;
                match std::str::from_utf8(&self.utf8) {
                    Ok(text) => out.extend(text.chars().map(Event::Print)),
                    Err(_) => out.push(Event::Print('\u{fffd}')),
                }
                self.utf8.clear();
            }
            return;
        }
        if byte >= 0x80 {
            let need = match byte {
                0xc2..=0xdf => 2,
                0xe0..=0xef => 3,
                0xf0..=0xf4 => 4,
                _ => {
                    out.push(Event::Print('\u{fffd}'));
                    return;
                }
            };
            self.utf8.clear();
            self.utf8.push(byte);
            self.utf8_need = need;
            return;
        }

        if self.skip_next {
            self.skip_next = false;
            return;
        }

        match self.state {
            State::Ground => match byte {
                0x1b => self.state = State::Escape,
                0x00..=0x1f => {
                    if byte != 0x1b {
                        out.push(Event::Execute(byte));
                    }
                }
                0x7f => {}
                b => out.push(Event::Print(b as char)),
            },
            State::Escape => self.escape(byte, out),
            State::Csi => self.csi(byte, out),
            State::Osc => match byte {
                0x07 => {
                    out.push(Event::Osc(std::mem::take(&mut self.osc)));
                    self.state = State::Ground;
                }
                0x1b => {
                    // ESC \ terminates, ESC anything else aborts the string.
                    out.push(Event::Osc(std::mem::take(&mut self.osc)));
                    self.state = State::Escape;
                }
                b if b >= 0x20 => {
                    if self.osc.len() < 512 {
                        self.osc.push(b as char);
                    }
                }
                _ => {}
            },
        }
    }

    fn escape(&mut self, byte: u8, out: &mut Vec<Event>) {
        self.state = State::Ground;
        match byte {
            b'[' => {
                self.params = Params::default();
                self.private = None;
                self.n_intermediates = 0;
                self.state = State::Csi;
            }
            b']' => {
                self.osc.clear();
                self.state = State::Osc;
            }
            // DCS / SOS / PM / APC: swallow until ST (handled by OSC state).
            b'P' | b'^' | b'_' => {
                self.osc.clear();
                self.state = State::Osc;
            }
            b'(' | b')' | b'*' | b'+' | b'-' | b'.' | b'/' | b'#' | b'%' | b' ' | b'&' => {
                // Two-byte designators: the selector itself is ignored.
                self.skip_next = true;
            }
            b => out.push(Event::Esc(b as char)),
        }
    }

    fn csi(&mut self, byte: u8, out: &mut Vec<Event>) {
        match byte {
            b'0'..=b'9' => {
                let last = self.params.values.last_mut();
                match last {
                    Some(value) if self.digits_open => *value = value.saturating_mul(10).saturating_add((byte - b'0') as u32),
                    _ => {
                        self.params.push((byte - b'0') as u32);
                        self.digits_open = true;
                    }
                }
            }
            b';' | b':' => {
                if !self.digits_open {
                    self.params.push(0);
                }
                self.digits_open = false;
                if byte == b':' {
                    self.params.push(0);
                }
            }
            b'?' | b'>' | b'<' | b'=' if self.params.values.is_empty() && self.n_intermediates == 0 => {
                self.private = Some(byte);
            }
            0x20..=0x2f => {
                if self.n_intermediates < self.intermediates.len() {
                    self.intermediates[self.n_intermediates] = byte;
                    self.n_intermediates += 1;
                }
                self.digits_open = false;
            }
            0x40..=0x7e => {
                if !self.digits_open && !self.params.values.is_empty() {
                    // Trailing `;` means one more empty parameter.
                    self.params.push(0);
                }
                out.push(Event::Csi {
                    params: std::mem::take(&mut self.params),
                    private: self.private.take(),
                    final_byte: byte,
                });
                self.state = State::Ground;
                self.digits_open = false;
            }
            // Abort a malformed sequence.
            0x00..=0x1f => {
                self.state = State::Ground;
                self.digits_open = false;
            }
            _ => {}
        }
    }
}
