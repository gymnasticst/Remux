//! Colours used by terminal cells.
//!
//! A colour is packed into a `u32` so it can cross the JNI boundary without a
//! separate allocation per cell:
//!
//! * `0x0000_0000` ..= `0x00ff_ffff` — 24-bit RGB
//! * `0x0100_0000 | n` — palette index `n` (0..=255), resolved by the client theme
//! * `0xffff_ffff` — "use the theme default"

pub const DEFAULT: u32 = 0xffff_ffff;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Color {
    Default,
    Indexed(u8),
    Rgb(u8, u8, u8),
}

impl Color {
    pub fn packed(self) -> u32 {
        match self {
            Color::Default => DEFAULT,
            Color::Indexed(i) => 0x0100_0000 | i as u32,
            Color::Rgb(r, g, b) => ((r as u32) << 16) | ((g as u32) << 8) | b as u32,
        }
    }
}

/// The 256-colour xterm palette, blended with a dark theme background.
pub fn ansi256(index: u8) -> (u8, u8, u8) {
    const BASE: [(u8, u8, u8); 16] = [
        (0x1c, 0x1c, 0x1c),
        (0xcc, 0x55, 0x55),
        (0x4e, 0x9a, 0x4e),
        (0xcc, 0xcc, 0x55),
        (0x55, 0x88, 0xcc),
        (0xaa, 0x66, 0xbb),
        (0x55, 0xbb, 0xcc),
        (0xcc, 0xcc, 0xcc),
        (0x66, 0x66, 0x66),
        (0xff, 0x88, 0x88),
        (0x88, 0xff, 0x88),
        (0xff, 0xff, 0x88),
        (0x88, 0xbb, 0xff),
        (0xdd, 0x99, 0xff),
        (0x88, 0xdd, 0xff),
        (0xff, 0xff, 0xff),
    ];
    match index {
        0..=15 => BASE[index as usize],
        16..=231 => {
            let i = index - 16;
            let steps = [0u8, 0x5f, 0x87, 0xaf, 0xd7, 0xff];
            (steps[(i / 36) as usize], steps[((i / 6) % 6) as usize], steps[(i % 6) as usize])
        }
        _ => {
            let v = 8 + (index - 232) * 10;
            (v, v, v)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packing_is_unambiguous() {
        assert_eq!(Color::Indexed(3).packed(), 0x0100_0003);
        assert_eq!(Color::Rgb(0x12, 0x34, 0x56).packed(), 0x123456);
        assert_eq!(Color::Default.packed(), DEFAULT);
    }

    #[test]
    fn palette_edges() {
        assert_eq!(ansi256(0), (0x1c, 0x1c, 0x1c));
        assert_eq!(ansi256(231), (0xff, 0xff, 0xff));
        assert_eq!(ansi256(232), (8, 8, 8));
        assert_eq!(ansi256(255), (238, 238, 238));
    }
}
