//! Keyboard and mouse input encoding (xterm-compatible).

pub const K_CHAR: i32 = 0;
pub const K_ENTER: i32 = 1;
pub const K_TAB: i32 = 2;
pub const K_BACKSPACE: i32 = 3;
pub const K_ESC: i32 = 4;
pub const K_UP: i32 = 5;
pub const K_DOWN: i32 = 6;
pub const K_RIGHT: i32 = 7;
pub const K_LEFT: i32 = 8;
pub const K_HOME: i32 = 9;
pub const K_END: i32 = 10;
pub const K_PGUP: i32 = 11;
pub const K_PGDN: i32 = 12;
pub const K_INS: i32 = 13;
pub const K_DEL: i32 = 14;
/// F1 = 20 ... F12 = 31
pub const K_F1: i32 = 20;

pub const MOD_SHIFT: i32 = 1;
pub const MOD_ALT: i32 = 2;
pub const MOD_CTRL: i32 = 4;

fn csi_mod(out: &mut Vec<u8>, num: u32, fin: u8, mods: i32) {
    if mods == 0 {
        out.extend_from_slice(format!("\x1b[{}{}", if num == 1 { String::new() } else { num.to_string() }, fin as char).as_bytes());
    } else {
        out.extend_from_slice(format!("\x1b[{};{}{}", num, 1 + mods, fin as char).as_bytes());
    }
}

/// Encode a key press. `ch` is the Unicode code point for `K_CHAR`.
pub fn encode_key(key: i32, ch: u32, mods: i32, app_cursor: bool, out: &mut Vec<u8>) {
    let m = mods & 7;
    let arrow = |out: &mut Vec<u8>, fin: u8| {
        if m == 0 && app_cursor {
            out.extend_from_slice(&[0x1b, b'O', fin]);
        } else {
            csi_mod(out, 1, fin, m);
        }
    };
    let tilde = |out: &mut Vec<u8>, n: u32| csi_mod(out, n, b'~', m);
    match key {
        K_CHAR => {
            let Some(c) = char::from_u32(ch) else { return };
            let mut buf = [0u8; 4];
            let mut bytes: Vec<u8> = Vec::new();
            if m & MOD_CTRL != 0 {
                let b = match c {
                    'a'..='z' => Some(c as u8 - b'a' + 1),
                    'A'..='Z' => Some(c as u8 - b'A' + 1),
                    '@' | ' ' | '2' => Some(0),
                    '[' | '3' => Some(27),
                    '\\' | '4' => Some(28),
                    ']' | '5' => Some(29),
                    '^' | '6' => Some(30),
                    '_' | '7' | '/' => Some(31),
                    '?' | '8' => Some(127),
                    _ => None,
                };
                match b {
                    Some(b) => bytes.push(b),
                    None => bytes.extend_from_slice(c.encode_utf8(&mut buf).as_bytes()),
                }
            } else {
                bytes.extend_from_slice(c.encode_utf8(&mut buf).as_bytes());
            }
            if m & MOD_ALT != 0 {
                out.push(0x1b);
            }
            out.extend_from_slice(&bytes);
        }
        K_ENTER => {
            if m & MOD_ALT != 0 {
                out.push(0x1b);
            }
            out.push(b'\r');
        }
        K_TAB => {
            if m & MOD_SHIFT != 0 {
                out.extend_from_slice(b"\x1b[Z");
            } else {
                if m & MOD_ALT != 0 {
                    out.push(0x1b);
                }
                out.push(b'\t');
            }
        }
        K_BACKSPACE => {
            if m & MOD_ALT != 0 {
                out.push(0x1b);
            }
            out.push(if m & MOD_CTRL != 0 { 0x08 } else { 0x7f });
        }
        K_ESC => out.push(0x1b),
        K_UP => arrow(out, b'A'),
        K_DOWN => arrow(out, b'B'),
        K_RIGHT => arrow(out, b'C'),
        K_LEFT => arrow(out, b'D'),
        K_HOME => arrow(out, b'H'),
        K_END => arrow(out, b'F'),
        K_PGUP => tilde(out, 5),
        K_PGDN => tilde(out, 6),
        K_INS => tilde(out, 2),
        K_DEL => tilde(out, 3),
        k if (K_F1..K_F1 + 12).contains(&k) => {
            let n = (k - K_F1) as usize;
            if n < 4 {
                let fin = b"PQRS"[n];
                if m == 0 {
                    out.extend_from_slice(&[0x1b, b'O', fin]);
                } else {
                    csi_mod(out, 1, fin, m);
                }
            } else {
                const CODES: [u32; 8] = [15, 17, 18, 19, 20, 21, 23, 24];
                tilde(out, CODES[n - 4]);
            }
        }
        _ => {}
    }
}

pub const MOUSE_PRESS: i32 = 0;
pub const MOUSE_RELEASE: i32 = 1;
pub const MOUSE_MOVE: i32 = 2;

/// Mouse buttons: 0 left, 1 middle, 2 right, 3 none (motion only), 64 wheel up, 65 wheel down.
/// Returns the report bytes, or None if the current mouse mode does not want this event.
pub fn encode_mouse(
    mode: u8,
    sgr: bool,
    button: i32,
    action: i32,
    x: usize,
    y: usize,
    mods: i32,
    out: &mut Vec<u8>,
) -> bool {
    if mode == 0 {
        return false;
    }
    let wheel = button >= 64;
    match action {
        MOUSE_RELEASE if mode == 1 || wheel => return false,
        MOUSE_MOVE if mode < 3 || (mode == 3 && button == 3) => return false,
        _ => {}
    }
    let mut b = button;
    if mods & MOD_SHIFT != 0 {
        b |= 4;
    }
    if mods & MOD_ALT != 0 {
        b |= 8;
    }
    if mods & MOD_CTRL != 0 {
        b |= 16;
    }
    if action == MOUSE_MOVE {
        b |= 32;
    }
    if sgr {
        let fin = if action == MOUSE_RELEASE { 'm' } else { 'M' };
        out.extend_from_slice(format!("\x1b[<{};{};{}{}", b, x + 1, y + 1, fin).as_bytes());
    } else {
        if x + 1 > 222 || y + 1 > 222 {
            return false;
        }
        let code = if action == MOUSE_RELEASE { 3 | (b & !3) } else { b };
        out.extend_from_slice(&[0x1b, b'[', b'M', (32 + code) as u8, (32 + x + 1) as u8, (32 + y + 1) as u8]);
    }
    true
}

/// Prepare pasted text. Bracketed paste strips embedded end markers; otherwise newlines become CR.
pub fn encode_paste(text: &str, bracketed: bool) -> Vec<u8> {
    if bracketed {
        let clean = text.replace("\x1b[201~", "").replace("\x1b[200~", "");
        let mut v = Vec::with_capacity(clean.len() + 12);
        v.extend_from_slice(b"\x1b[200~");
        v.extend_from_slice(clean.as_bytes());
        v.extend_from_slice(b"\x1b[201~");
        v
    } else {
        text.replace("\r\n", "\r").replace('\n', "\r").into_bytes()
    }
}
