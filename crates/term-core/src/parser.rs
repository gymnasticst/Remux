//! VT/ANSI escape-sequence parser (Paul Williams' DEC-compatible state machine).
//! Accepts input in arbitrary chunks; UTF-8 sequences may be split across calls.

pub const MAX_PARAMS: usize = 32;
const MAX_OSC: usize = 1 << 20;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum State {
    Ground,
    Escape,
    EscapeInter,
    CsiEntry,
    CsiParam,
    CsiInter,
    CsiIgnore,
    Osc,
    StringIgnore,
}

/// CSI parameters. `sub[i]` marks a colon-separated sub-parameter of the previous value.
#[derive(Clone)]
pub struct Params {
    pub v: [u32; MAX_PARAMS],
    pub sub: [bool; MAX_PARAMS],
    pub len: usize,
}

impl Params {
    pub fn new() -> Self {
        Params { v: [0; MAX_PARAMS], sub: [false; MAX_PARAMS], len: 0 }
    }
    fn clear(&mut self) {
        self.len = 0;
    }
    fn digit(&mut self, d: u8) {
        if self.len == 0 {
            self.len = 1;
            self.v[0] = 0;
            self.sub[0] = false;
        }
        let i = self.len - 1;
        self.v[i] = (self.v[i] * 10 + (d - b'0') as u32).min(0xFFFF);
    }
    fn separator(&mut self, sub: bool) {
        if self.len == 0 {
            self.len = 1;
            self.v[0] = 0;
            self.sub[0] = false;
        }
        if self.len < MAX_PARAMS {
            self.v[self.len] = 0;
            self.sub[self.len] = sub;
            self.len += 1;
        }
    }
    /// n-th top-level parameter; 0 or missing yields `default`.
    pub fn nth(&self, n: usize, default: u32) -> u32 {
        match self.nth_raw(n) {
            Some(0) | None => default,
            Some(x) => x,
        }
    }
    /// n-th top-level parameter, with 0 preserved.
    pub fn nth_raw(&self, n: usize) -> Option<u32> {
        let mut k = 0;
        for i in 0..self.len {
            if self.sub[i] {
                continue;
            }
            if k == n {
                return Some(self.v[i]);
            }
            k += 1;
        }
        None
    }
    pub fn top_count(&self) -> usize {
        (0..self.len).filter(|&i| !self.sub[i]).count()
    }
}

impl Default for Params {
    fn default() -> Self {
        Self::new()
    }
}

/// Receiver of parsed terminal actions.
pub trait Perform {
    fn print(&mut self, c: char);
    fn execute(&mut self, byte: u8);
    fn csi(&mut self, params: &Params, inter: &[u8], private: u8, fin: u8);
    fn esc(&mut self, inter: &[u8], fin: u8);
    fn osc(&mut self, data: &[u8]);
}

pub struct Parser {
    state: State,
    params: Params,
    inter: [u8; 2],
    inter_len: usize,
    private: u8,
    osc: Vec<u8>,
    u_cp: u32,
    u_need: u8,
    u_min: u32,
}

impl Default for Parser {
    fn default() -> Self {
        Self::new()
    }
}

#[inline]
fn is_c0_exec(b: u8) -> bool {
    matches!(b, 0x00..=0x17 | 0x19 | 0x1C..=0x1F)
}

impl Parser {
    pub fn new() -> Self {
        Parser {
            state: State::Ground,
            params: Params::new(),
            inter: [0; 2],
            inter_len: 0,
            private: 0,
            osc: Vec::new(),
            u_cp: 0,
            u_need: 0,
            u_min: 0,
        }
    }

    pub fn advance_slice<P: Perform>(&mut self, p: &mut P, data: &[u8]) {
        for &b in data {
            self.advance(p, b);
        }
    }

    fn reset_seq(&mut self) {
        self.params.clear();
        self.inter_len = 0;
        self.private = 0;
    }

    fn collect(&mut self, b: u8) {
        if self.inter_len < 2 {
            self.inter[self.inter_len] = b;
            self.inter_len += 1;
        }
    }

    fn ground<P: Perform>(&mut self, p: &mut P, b: u8) {
        if self.u_need > 0 {
            if b & 0xC0 == 0x80 {
                self.u_cp = (self.u_cp << 6) | (b as u32 & 0x3F);
                self.u_need -= 1;
                if self.u_need == 0 {
                    let cp = self.u_cp;
                    match char::from_u32(cp) {
                        Some(c) if cp >= self.u_min => p.print(c),
                        _ => p.print('\u{FFFD}'),
                    }
                }
                return;
            }
            // Broken sequence: emit replacement and reprocess this byte.
            self.u_need = 0;
            p.print('\u{FFFD}');
        }
        match b {
            0x1B => {
                self.reset_seq();
                self.state = State::Escape;
            }
            0x00..=0x1F => p.execute(b),
            0x20..=0x7E => p.print(b as char),
            0x7F => {}
            0xC2..=0xDF => {
                self.u_cp = (b & 0x1F) as u32;
                self.u_need = 1;
                self.u_min = 0x80;
            }
            0xE0..=0xEF => {
                self.u_cp = (b & 0x0F) as u32;
                self.u_need = 2;
                self.u_min = 0x800;
            }
            0xF0..=0xF4 => {
                self.u_cp = (b & 0x07) as u32;
                self.u_need = 3;
                self.u_min = 0x10000;
            }
            _ => p.print('\u{FFFD}'),
        }
    }

    fn dispatch_csi<P: Perform>(&mut self, p: &mut P, fin: u8) {
        p.csi(&self.params, &self.inter[..self.inter_len], self.private, fin);
        self.state = State::Ground;
    }

    pub fn advance<P: Perform>(&mut self, p: &mut P, b: u8) {
        if self.state == State::Ground {
            return self.ground(p, b);
        }
        match b {
            0x18 | 0x1A => {
                self.reset_seq();
                self.state = State::Ground;
                return;
            }
            0x1B => {
                if self.state == State::Osc {
                    p.osc(&self.osc);
                }
                self.reset_seq();
                self.state = State::Escape;
                return;
            }
            _ => {}
        }
        match self.state {
            State::Ground => unreachable!(),
            State::Escape => match b {
                _ if is_c0_exec(b) => p.execute(b),
                0x20..=0x2F => {
                    self.collect(b);
                    self.state = State::EscapeInter;
                }
                b'[' => {
                    self.reset_seq();
                    self.state = State::CsiEntry;
                }
                b']' => {
                    self.osc.clear();
                    self.state = State::Osc;
                }
                b'P' | b'X' | b'^' | b'_' => self.state = State::StringIgnore,
                0x30..=0x7E => {
                    p.esc(&self.inter[..self.inter_len], b);
                    self.state = State::Ground;
                }
                _ => {}
            },
            State::EscapeInter => match b {
                _ if is_c0_exec(b) => p.execute(b),
                0x20..=0x2F => self.collect(b),
                0x30..=0x7E => {
                    p.esc(&self.inter[..self.inter_len], b);
                    self.state = State::Ground;
                }
                _ => {}
            },
            State::CsiEntry | State::CsiParam => match b {
                _ if is_c0_exec(b) => p.execute(b),
                0x20..=0x2F => {
                    self.collect(b);
                    self.state = State::CsiInter;
                }
                0x30..=0x39 => {
                    self.params.digit(b);
                    self.state = State::CsiParam;
                }
                0x3A => {
                    self.params.separator(true);
                    self.state = State::CsiParam;
                }
                0x3B => {
                    self.params.separator(false);
                    self.state = State::CsiParam;
                }
                0x3C..=0x3F => {
                    if self.state == State::CsiEntry {
                        self.private = b;
                        self.state = State::CsiParam;
                    } else {
                        self.state = State::CsiIgnore;
                    }
                }
                0x40..=0x7E => self.dispatch_csi(p, b),
                _ => {}
            },
            State::CsiInter => match b {
                _ if is_c0_exec(b) => p.execute(b),
                0x20..=0x2F => self.collect(b),
                0x30..=0x3F => self.state = State::CsiIgnore,
                0x40..=0x7E => self.dispatch_csi(p, b),
                _ => {}
            },
            State::CsiIgnore => match b {
                _ if is_c0_exec(b) => p.execute(b),
                0x40..=0x7E => self.state = State::Ground,
                _ => {}
            },
            State::Osc => match b {
                0x07 => {
                    p.osc(&self.osc);
                    self.state = State::Ground;
                }
                0x00..=0x1F => {}
                _ => {
                    if self.osc.len() < MAX_OSC {
                        self.osc.push(b);
                    }
                }
            },
            State::StringIgnore => {}
        }
    }
}
