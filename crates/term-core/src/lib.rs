//! Terminal emulator core: a cell grid with scrollback, SGR styles, cursor
//! movement and the alternate screen.
//!
//! The crate has no I/O and no platform code. Feed it bytes from a pty, read
//! the frame back, and render it however you like (the Android app draws it on
//! a Compose canvas, the tests inspect the grid directly).

pub mod color;
pub mod parser;

use std::collections::VecDeque;

pub use color::{Color, DEFAULT};
use parser::{Event, Params, Parser};

pub const ATTR_BOLD: u8 = 1 << 0;
pub const ATTR_DIM: u8 = 1 << 1;
pub const ATTR_ITALIC: u8 = 1 << 2;
pub const ATTR_UNDERLINE: u8 = 1 << 3;
pub const ATTR_BLINK: u8 = 1 << 4;
pub const ATTR_REVERSE: u8 = 1 << 5;
pub const ATTR_STRIKE: u8 = 1 << 6;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cell {
    pub ch: char,
    pub fg: u32,
    pub bg: u32,
    pub attrs: u8,
}

impl Default for Cell {
    fn default() -> Self {
        Cell { ch: ' ', fg: DEFAULT, bg: DEFAULT, attrs: 0 }
    }
}

impl Cell {
    fn blank_with(fg: u32, bg: u32, attrs: u8) -> Self {
        Cell { ch: ' ', fg, bg, attrs }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Row {
    pub cells: Vec<Cell>,
}

impl Row {
    fn blank(cols: usize) -> Self {
        Row { cells: vec![Cell::default(); cols] }
    }

    pub fn text(&self) -> String {
        self.cells.iter().map(|c| c.ch).collect::<String>().trim_end().to_string()
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Cursor {
    pub row: usize,
    pub col: usize,
    pub visible: bool,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct SavedCursor {
    row: usize,
    col: usize,
    fg: u32,
    bg: u32,
    attrs: u8,
}

#[derive(Clone, Debug)]
struct Grid {
    rows: usize,
    cols: usize,
    lines: Vec<Row>,
    cursor: Cursor,
    wrap_pending: bool,
}

impl Grid {
    fn new(rows: usize, cols: usize) -> Self {
        Grid {
            rows,
            cols,
            lines: (0..rows).map(|_| Row::blank(cols)).collect(),
            cursor: Cursor { row: 0, col: 0, visible: true },
            wrap_pending: false,
        }
    }

    fn cell_mut(&mut self, row: usize, col: usize) -> &mut Cell {
        &mut self.lines[row].cells[col]
    }

    fn erase_row(&mut self, row: usize, from: usize, to: usize, style: Cell) {
        let to = to.min(self.cols);
        for col in from..to {
            self.lines[row].cells[col] = Cell::blank_with(style.fg, style.bg, style.attrs);
        }
    }

    fn resize(&mut self, rows: usize, cols: usize) {
        self.lines.truncate(rows);
        while self.lines.len() < rows {
            self.lines.push(Row::blank(cols));
        }
        for line in &mut self.lines {
            line.cells.resize(cols, Cell::default());
        }
        self.rows = rows;
        self.cols = cols;
        self.cursor.row = self.cursor.row.min(rows - 1);
        self.cursor.col = self.cursor.col.min(cols - 1);
        self.wrap_pending = false;
    }
}

pub struct Terminal {
    grid: Grid,
    alt: Grid,
    alt_active: bool,
    saved: SavedCursor,
    style: Cell,
    scrollback: VecDeque<Row>,
    scrollback_limit: usize,
    scroll_top: usize,
    scroll_bottom: usize,
    parser: Parser,
    replies: Vec<u8>,
    title: String,
    bell: u32,
}

impl Terminal {
    pub fn new(rows: usize, cols: usize) -> Self {
        let rows = rows.max(1);
        let cols = cols.max(1);
        Terminal {
            grid: Grid::new(rows, cols),
            alt: Grid::new(rows, cols),
            alt_active: false,
            saved: SavedCursor::default(),
            style: Cell::default(),
            scrollback: VecDeque::new(),
            scrollback_limit: 5_000,
            scroll_top: 0,
            scroll_bottom: rows - 1,
            parser: Parser::new(),
            replies: Vec::new(),
            title: String::new(),
            bell: 0,
        }
    }

    pub fn rows(&self) -> usize {
        self.grid.rows
    }

    pub fn cols(&self) -> usize {
        self.grid.cols
    }

    pub fn cursor(&self) -> Cursor {
        self.grid.cursor
    }

    pub fn title(&self) -> &str {
        &self.title
    }

    pub fn scrollback_len(&self) -> usize {
        self.scrollback.len()
    }

    pub fn alt_screen(&self) -> bool {
        self.alt_active
    }

    /// Number of BEL characters seen so far (the UI turns this into a buzz).
    pub fn bell_count(&self) -> u32 {
        self.bell
    }

    pub fn screen(&self) -> &[Row] {
        &self.grid.lines
    }

    pub fn set_scrollback_limit(&mut self, limit: usize) {
        self.scrollback_limit = limit;
        while self.scrollback.len() > limit {
            self.scrollback.pop_front();
        }
    }

    /// Bytes the terminal wants to send back to the shell (DSR, DA answers).
    pub fn take_replies(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.replies)
    }

    pub fn feed(&mut self, bytes: &[u8]) {
        let mut events = Vec::with_capacity(64);
        self.parser.parse(bytes, &mut events);
        for event in events {
            self.handle(event);
        }
    }

    pub fn resize(&mut self, rows: usize, cols: usize) {
        let rows = rows.max(1);
        let cols = cols.max(1);
        self.grid.resize(rows, cols);
        self.alt.resize(rows, cols);
        self.scroll_top = 0;
        self.scroll_bottom = rows - 1;
    }

    fn handle(&mut self, event: Event) {
        match event {
            Event::Print(ch) => self.print(ch),
            Event::Execute(byte) => self.execute(byte),
            Event::Esc(ch) => self.esc(ch),
            Event::Csi { params, private, final_byte } => self.csi(&params, private, final_byte),
            Event::Osc(text) => {
                if let Some(rest) = text.strip_prefix("0;").or_else(|| text.strip_prefix("2;")) {
                    self.title = rest.to_string();
                }
            }
        }
    }

    fn print(&mut self, ch: char) {
        if ch.is_control() {
            return;
        }
        if self.grid.wrap_pending {
            self.grid.wrap_pending = false;
            self.grid.cursor.col = 0;
            self.linefeed();
        }
        let (row, col) = (self.grid.cursor.row, self.grid.cursor.col);
        let cell = Cell { ch, fg: self.style.fg, bg: self.style.bg, attrs: self.style.attrs };
        *self.grid.cell_mut(row, col) = cell;
        if col + 1 >= self.grid.cols {
            self.grid.cursor.col = self.grid.cols - 1;
            self.grid.wrap_pending = true;
        } else {
            self.grid.cursor.col = col + 1;
        }
    }

    fn execute(&mut self, byte: u8) {
        match byte {
            b'\r' => {
                self.grid.cursor.col = 0;
                self.grid.wrap_pending = false;
            }
            b'\n' | 0x0b | 0x0c => self.linefeed(),
            b'\t' => {
                let next = (self.grid.cursor.col / 8 + 1) * 8;
                self.grid.cursor.col = next.min(self.grid.cols - 1);
            }
            0x08 => {
                if self.grid.cursor.col > 0 {
                    self.grid.cursor.col -= 1;
                }
                self.grid.wrap_pending = false;
            }
            0x07 => self.bell += 1,
            _ => {}
        }
    }

    fn linefeed(&mut self) {
        self.grid.wrap_pending = false;
        if self.grid.cursor.row == self.scroll_bottom {
            self.scroll_up(1);
        } else if self.grid.cursor.row + 1 < self.grid.rows {
            self.grid.cursor.row += 1;
        }
    }

    /// Scrolls the region up by `n`, pushing the top line into scrollback when
    /// the region starts at the top of the screen.
    fn scroll_up(&mut self, n: usize) {
        let top = self.scroll_top;
        let bottom = self.scroll_bottom.min(self.grid.rows - 1);
        let n = n.min(bottom - top + 1);
        for _ in 0..n {
            let removed = self.grid.lines.remove(top);
            if top == 0 && !self.alt_active {
                self.scrollback.push_back(Row { cells: removed.cells.clone() });
                while self.scrollback.len() > self.scrollback_limit {
                    self.scrollback.pop_front();
                }
            }
            let blank = Row::blank(self.grid.cols);
            self.grid.lines.insert(bottom, blank);
        }
    }

    fn scroll_down(&mut self, n: usize) {
        let top = self.scroll_top;
        let bottom = self.scroll_bottom.min(self.grid.rows - 1);
        let n = n.min(bottom - top + 1);
        for _ in 0..n {
            self.grid.lines.remove(bottom);
            self.grid.lines.insert(top, Row::blank(self.grid.cols));
        }
    }

    fn esc(&mut self, ch: char) {
        match ch {
            '7' => self.save_cursor(),
            '8' => self.restore_cursor(),
            'D' => self.linefeed(),
            'M' => {
                if self.grid.cursor.row == self.scroll_top {
                    self.scroll_down(1);
                } else if self.grid.cursor.row > 0 {
                    self.grid.cursor.row -= 1;
                }
            }
            'E' => {
                self.grid.cursor.col = 0;
                self.linefeed();
            }
            'c' => self.reset(),
            _ => {}
        }
    }

    fn save_cursor(&mut self) {
        let c = self.grid.cursor;
        self.saved = SavedCursor { row: c.row, col: c.col, fg: self.style.fg, bg: self.style.bg, attrs: self.style.attrs };
    }

    fn restore_cursor(&mut self) {
        self.grid.cursor.row = self.saved.row.min(self.grid.rows - 1);
        self.grid.cursor.col = self.saved.col.min(self.grid.cols - 1);
        self.style.fg = self.saved.fg;
        self.style.bg = self.saved.bg;
        self.style.attrs = self.saved.attrs;
        self.grid.wrap_pending = false;
    }

    fn reset(&mut self) {
        let (rows, cols) = (self.grid.rows, self.grid.cols);
        *self = Terminal::new(rows, cols);
    }

    fn csi(&mut self, p: &Params, private: Option<u8>, final_byte: u8) {
        let rows = self.grid.rows;
        let cols = self.grid.cols;
        match (private, final_byte) {
            (Some(b'?'), b'h') | (Some(b'?'), b'l') => {
                let enable = final_byte == b'h';
                for i in 0..p.len() {
                    match p.get(i) {
                        Some(25) => self.grid.cursor.visible = enable,
                        Some(1049) | Some(47) | Some(1047) => {
                            if enable && !self.alt_active {
                                self.save_cursor();
                                std::mem::swap(&mut self.grid, &mut self.alt);
                                self.grid.cursor.row = 0;
                                self.grid.cursor.col = 0;
                                self.grid.wrap_pending = false;
                                self.alt_active = true;
                            } else if !enable && self.alt_active {
                                std::mem::swap(&mut self.grid, &mut self.alt);
                                self.alt_active = false;
                                self.restore_cursor();
                            }
                        }
                        _ => {}
                    }
                }
            }
            (Some(b'?'), b'n') if p.get(0) == Some(6) => {
                let (row, col) = (self.grid.cursor.row + 1, self.grid.cursor.col + 1);
                self.replies.extend_from_slice(format!("\x1b[?{row};{col}R").as_bytes());
            }
            (None, b'n') if p.get(0) == Some(6) => {
                let (row, col) = (self.grid.cursor.row + 1, self.grid.cursor.col + 1);
                self.replies.extend_from_slice(format!("\x1b[{row};{col}R").as_bytes());
            }
            (None, b'n') if p.get(0) == Some(5) => {
                self.replies.extend_from_slice(b"\x1b[0n");
            }
            (None, b'c') if p.get(0) != Some(5) => {
                self.replies.extend_from_slice(b"\x1b[?6c");
            }
            (None, b'm') => self.sgr(p),
            (None, b'A') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.row = self.grid.cursor.row.saturating_sub(n);
            }
            (None, b'B') | (None, b'e') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.row = (self.grid.cursor.row + n).min(rows - 1);
            }
            (None, b'C') | (None, b'a') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.col = (self.grid.cursor.col + n).min(cols - 1);
            }
            (None, b'D') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.col = self.grid.cursor.col.saturating_sub(n);
            }
            (None, b'E') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.row = (self.grid.cursor.row + n).min(rows - 1);
                self.grid.cursor.col = 0;
            }
            (None, b'F') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.row = self.grid.cursor.row.saturating_sub(n);
                self.grid.cursor.col = 0;
            }
            (None, b'G') | (None, b'`') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.col = (n - 1).min(cols - 1);
            }
            (None, b'd') => {
                let n = p.or(0, 1) as usize;
                self.grid.cursor.row = (n - 1).min(rows - 1);
            }
            (None, b'H') | (None, b'f') => {
                let row = p.or(0, 1) as usize;
                let col = p.or(1, 1) as usize;
                self.grid.cursor.row = (row - 1).min(rows - 1);
                self.grid.cursor.col = (col - 1).min(cols - 1);
            }
            (None, b'J') => {
                let mode = p.get(0).unwrap_or(0);
                let (row, col) = (self.grid.cursor.row, self.grid.cursor.col);
                match mode {
                    0 => {
                        self.grid.erase_row(row, col, cols, self.style);
                        for r in row + 1..rows {
                            self.grid.erase_row(r, 0, cols, self.style);
                        }
                    }
                    1 => {
                        for r in 0..row {
                            self.grid.erase_row(r, 0, cols, self.style);
                        }
                        self.grid.erase_row(row, 0, col + 1, self.style);
                    }
                    _ => {
                        for r in 0..rows {
                            self.grid.erase_row(r, 0, cols, self.style);
                        }
                    }
                }
            }
            (None, b'K') => {
                let mode = p.get(0).unwrap_or(0);
                let (row, col) = (self.grid.cursor.row, self.grid.cursor.col);
                match mode {
                    0 => self.grid.erase_row(row, col, cols, self.style),
                    1 => self.grid.erase_row(row, 0, col + 1, self.style),
                    _ => self.grid.erase_row(row, 0, cols, self.style),
                }
            }
            (None, b'L') => {
                let n = p.or(0, 1) as usize;
                if self.grid.cursor.row <= self.scroll_bottom {
                    self.scroll_down_in_region(n);
                }
            }
            (None, b'M') => {
                let n = p.or(0, 1) as usize;
                self.scroll_up_in_region(n);
            }
            (None, b'P') => {
                let n = p.or(0, 1).min(cols as u32) as usize;
                let row = self.grid.cursor.row;
                let col = self.grid.cursor.col;
                for _ in 0..n {
                    self.grid.lines[row].cells.remove(col);
                    self.grid.lines[row].cells.push(Cell::default());
                }
            }
            (None, b'@') => {
                let n = p.or(0, 1).min(cols as u32) as usize;
                let row = self.grid.cursor.row;
                let col = self.grid.cursor.col;
                for _ in 0..n {
                    self.grid.lines[row].cells.insert(col, Cell::default());
                    self.grid.lines[row].cells.truncate(cols);
                }
            }
            (None, b'X') => {
                let n = p.or(0, 1) as usize;
                let (row, col) = (self.grid.cursor.row, self.grid.cursor.col);
                self.grid.erase_row(row, col, (col + n).min(cols), self.style);
            }
            (None, b'r') => {
                let top = p.or(0, 1) as usize - 1;
                let bottom = p.or(1, rows as u32) as usize - 1;
                if top < bottom && bottom < rows {
                    self.scroll_top = top;
                    self.scroll_bottom = bottom;
                    self.grid.cursor.row = top;
                    self.grid.cursor.col = 0;
                }
            }
            (None, b'S') => {
                let n = p.or(0, 1) as usize;
                self.scroll_up(n);
            }
            (None, b'T') => {
                let n = p.or(0, 1) as usize;
                self.scroll_down(n);
            }
            _ => {}
        }
    }

    fn scroll_up_in_region(&mut self, n: usize) {
        let top = self.scroll_top;
        let bottom = self.scroll_bottom;
        let n = n.min(bottom - top + 1);
        for _ in 0..n {
            self.grid.lines.remove(top);
            self.grid.lines.insert(bottom, Row::blank(self.grid.cols));
        }
    }

    fn scroll_down_in_region(&mut self, n: usize) {
        let top = self.scroll_top;
        let bottom = self.scroll_bottom;
        let n = n.min(bottom - top + 1);
        for _ in 0..n {
            self.grid.lines.remove(bottom);
            self.grid.lines.insert(top, Row::blank(self.grid.cols));
        }
    }

    fn sgr(&mut self, p: &Params) {
        if p.is_empty() {
            self.style.fg = DEFAULT;
            self.style.bg = DEFAULT;
            self.style.attrs = 0;
            return;
        }
        let mut i = 0;
        while i < p.len() {
            let code = p.get(i).unwrap_or(0);
            match code {
                0 => {
                    self.style.fg = DEFAULT;
                    self.style.bg = DEFAULT;
                    self.style.attrs = 0;
                }
                1 => self.style.attrs |= ATTR_BOLD,
                2 => self.style.attrs |= ATTR_DIM,
                3 => self.style.attrs |= ATTR_ITALIC,
                4 => self.style.attrs |= ATTR_UNDERLINE,
                5 | 6 => self.style.attrs |= ATTR_BLINK,
                7 => self.style.attrs |= ATTR_REVERSE,
                9 => self.style.attrs |= ATTR_STRIKE,
                22 => self.style.attrs &= !(ATTR_BOLD | ATTR_DIM),
                23 => self.style.attrs &= !ATTR_ITALIC,
                24 => self.style.attrs &= !ATTR_UNDERLINE,
                25 => self.style.attrs &= !ATTR_BLINK,
                27 => self.style.attrs &= !ATTR_REVERSE,
                29 => self.style.attrs &= !ATTR_STRIKE,
                30..=37 => self.style.fg = Color::Indexed((code - 30) as u8).packed(),
                39 => self.style.fg = DEFAULT,
                40..=47 => self.style.bg = Color::Indexed((code - 40) as u8).packed(),
                49 => self.style.bg = DEFAULT,
                90..=97 => self.style.fg = Color::Indexed((code - 90 + 8) as u8).packed(),
                100..=107 => self.style.bg = Color::Indexed((code - 100 + 8) as u8).packed(),
                38 | 48 => {
                    let (color, used) = parse_extended(p, i);
                    if code == 38 {
                        self.style.fg = color;
                    } else {
                        self.style.bg = color;
                    }
                    i += used;
                }
                _ => {}
            }
            i += 1;
        }
    }

    /// Serialises the visible screen for a renderer.
    ///
    /// Layout (little endian): `u16 rows, u16 cols, u16 cursor_row,
    /// u16 cursor_col, u8 cursor_visible`, then `rows * cols` cells of
    /// `u32 ch, u32 fg, u32 bg, u8 attrs`.
    pub fn encode_viewport(&self, scroll_back: usize, out: &mut Vec<u8>) {
        self.encode(scroll_back, false, out);
    }

    /// Same as [`encode_viewport`], but the history lines are prepended.
    pub fn encode_with_history(&self, out: &mut Vec<u8>) {
        self.encode(0, true, out);
    }

    fn encode(&self, scroll_back: usize, with_history: bool, out: &mut Vec<u8>) {
        out.clear();
        let history = if with_history { self.scrollback.len() } else { scroll_back.min(self.scrollback.len()) };
        let rows = self.grid.rows + history;
        let cols = self.grid.cols;
        out.extend_from_slice(&(rows as u16).to_le_bytes());
        out.extend_from_slice(&(cols as u16).to_le_bytes());
        let cursor = self.grid.cursor;
        out.extend_from_slice(&(cursor.row as u16).to_le_bytes());
        out.extend_from_slice(&(cursor.col as u16).to_le_bytes());
        out.push(u8::from(cursor.visible));
        for index in 0..rows {
            if index < history {
                let line = &self.scrollback[self.scrollback.len() - history + index];
                for cell in &line.cells {
                    push_cell(cell, out);
                }
            } else {
                for cell in &self.grid.lines[index - history].cells {
                    push_cell(cell, out);
                }
            }
        }
    }
}

fn push_cell(cell: &Cell, out: &mut Vec<u8>) {
    out.extend_from_slice(&(cell.ch as u32).to_le_bytes());
    out.extend_from_slice(&cell.fg.to_le_bytes());
    out.extend_from_slice(&cell.bg.to_le_bytes());
    out.push(cell.attrs);
}

fn parse_extended(p: &Params, i: usize) -> (u32, usize) {
    match p.get(i + 1) {
        Some(5) => {
            let index = p.get(i + 2).unwrap_or(0) as u8;
            (Color::Indexed(index).packed(), 2)
        }
        Some(2) => {
            let r = p.get(i + 2).unwrap_or(0) as u8;
            let g = p.get(i + 3).unwrap_or(0) as u8;
            let b = p.get(i + 4).unwrap_or(0) as u8;
            (Color::Rgb(r, g, b).packed(), 4)
        }
        _ => (DEFAULT, 0),
    }
}
