//! Screen state: cell grid, scrollback ring, cursor, modes, styles, and the
//! implementation of every supported control function (`Perform`).

use crate::parser::{Params, Perform};
use crate::width::char_width;
use std::collections::{HashMap, VecDeque};
use std::time::{Duration, Instant};

/// Marker stored in the cell to the right of a double-width character.
pub const CONT: u32 = 0x7FFF_FFFF;
/// Flag in `Cell::ch`: low bits index the grapheme-cluster table.
pub const CLUSTER_BIT: u32 = 0x8000_0000;
pub const BLANK: u32 = 0x20;
pub const HEADER_INTS: usize = 16;

const MAX_DIM: usize = 2000;
const MAX_CLUSTERS: usize = 60_000;
const MAX_LINKS: usize = 60_000;
const MAX_STYLES: usize = 50_000;
const MAX_EVENTS: usize = 256;
const MAX_RESPONSE: usize = 1 << 16;
const SYNC_TIMEOUT: Duration = Duration::from_millis(150);

pub mod attr {
    pub const BOLD: u16 = 1;
    pub const DIM: u16 = 2;
    pub const ITALIC: u16 = 4;
    pub const UNDERLINE: u16 = 8;
    pub const BLINK: u16 = 16;
    pub const INVERSE: u16 = 32;
    pub const HIDDEN: u16 = 64;
    pub const STRIKE: u16 = 128;
}

/// 0 = default, 0x01_0000_II = palette index, 0x02_RRGGBB = true color.
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug, Default)]
pub struct Color(pub u32);

impl Color {
    pub const DEFAULT: Color = Color(0);
    pub fn indexed(i: u8) -> Color {
        Color(0x0100_0000 | i as u32)
    }
    pub fn rgb(r: u8, g: u8, b: u8) -> Color {
        Color(0x0200_0000 | (r as u32) << 16 | (g as u32) << 8 | b as u32)
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug, Default)]
pub struct Style {
    pub fg: Color,
    pub bg: Color,
    pub attrs: u16,
    pub link: u16,
}

#[derive(Clone, Copy, Debug)]
pub struct Cell {
    pub ch: u32,
    pub style: u32,
}

const BL: Cell = Cell { ch: BLANK, style: 0 };

#[derive(Clone, Debug)]
pub struct Row {
    pub cells: Vec<Cell>,
    pub wrapped: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Charset {
    Ascii,
    Graphics,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Event {
    Title(String),
    Bell,
    Clipboard(String),
    Cwd(String),
    Prompt(u8),
    /// OSC 133;D: the foreground command finished with this exit status.
    CommandDone(i32),
    /// Private OSC 7701: a command from a program in the shell to the host app (e.g. `setup-storage`).
    Command(String),
}

#[derive(Clone, Debug)]
pub struct Modes {
    pub autowrap: bool,
    pub origin: bool,
    pub insert: bool,
    pub newline: bool,
    pub cursor_visible: bool,
    pub app_cursor: bool,
    pub app_keypad: bool,
    pub bracketed_paste: bool,
    /// 0 off, 1 X10, 2 normal(1000), 3 button-motion(1002), 4 any-motion(1003)
    pub mouse: u8,
    pub mouse_sgr: bool,
    pub focus_events: bool,
    pub sync_output: bool,
    pub grapheme: bool,
    pub reverse: bool,
}

impl Default for Modes {
    fn default() -> Self {
        Modes {
            autowrap: true,
            origin: false,
            insert: false,
            newline: false,
            cursor_visible: true,
            app_cursor: false,
            app_keypad: false,
            bracketed_paste: false,
            mouse: 0,
            mouse_sgr: false,
            focus_events: false,
            sync_output: false,
            grapheme: false,
            reverse: false,
        }
    }
}

#[derive(Clone)]
struct Saved {
    cx: usize,
    cy: usize,
    wrap_pending: bool,
    cur: Style,
    origin: bool,
    charsets: [Charset; 2],
    gl: usize,
}

pub struct Screen {
    cols: usize,
    rows: usize,
    grids: [Vec<Row>; 2],
    active: usize,
    scrollback: VecDeque<Row>,
    sb_bytes: usize,
    sb_max: usize,
    view_offset: usize,
    cx: usize,
    cy: usize,
    wrap_pending: bool,
    top: usize,
    bottom: usize,
    cur: Style,
    cur_id: u32,
    styles: Vec<Style>,
    style_map: HashMap<Style, u32>,
    tabs: Vec<bool>,
    saved: Option<Saved>,
    charsets: [Charset; 2],
    gl: usize,
    pub modes: Modes,
    clusters: Vec<String>,
    links: Vec<String>,
    link_map: HashMap<String, u16>,
    events: Vec<Event>,
    responses: Vec<u8>,
    last_char: u32,
    last_zwj: bool,
    cursor_shape: u8,
    sync_since: Option<Instant>,
    row_dirty: Vec<bool>,
    changed: bool,
}

const GRAPHICS: [char; 31] = [
    '◆', '▒', '␉', '␌', '␍', '␊', '°', '±', '␤', '␋', '┘', '┐', '┌', '└', '┼', '⎺', '⎻', '─',
    '⎼', '⎽', '├', '┤', '┴', '┬', '│', '≤', '≥', 'π', '≠', '£', '·',
];

fn blank_row(cols: usize, cell: Cell) -> Row {
    Row { cells: vec![cell; cols], wrapped: false }
}

impl Screen {
    pub fn new(cols: usize, rows: usize, scrollback_bytes: usize) -> Screen {
        let cols = cols.clamp(1, MAX_DIM);
        let rows = rows.clamp(1, MAX_DIM);
        let mut style_map = HashMap::new();
        style_map.insert(Style::default(), 0);
        let mut s = Screen {
            cols,
            rows,
            grids: [
                vec![blank_row(cols, BL); rows],
                vec![blank_row(cols, BL); rows],
            ],
            active: 0,
            scrollback: VecDeque::new(),
            sb_bytes: scrollback_bytes,
            sb_max: 0,
            view_offset: 0,
            cx: 0,
            cy: 0,
            wrap_pending: false,
            top: 0,
            bottom: rows - 1,
            cur: Style::default(),
            cur_id: 0,
            styles: vec![Style::default()],
            style_map,
            tabs: Vec::new(),
            saved: None,
            charsets: [Charset::Ascii; 2],
            gl: 0,
            modes: Modes::default(),
            clusters: Vec::new(),
            links: Vec::new(),
            link_map: HashMap::new(),
            events: Vec::new(),
            responses: Vec::new(),
            last_char: 0,
            last_zwj: false,
            cursor_shape: 0,
            sync_since: None,
            row_dirty: vec![true; rows],
            changed: true,
        };
        s.reset_tabs();
        s.recompute_sb_max();
        s
    }

    // ----- accessors -------------------------------------------------------

    pub fn cols(&self) -> usize {
        self.cols
    }
    pub fn rows(&self) -> usize {
        self.rows
    }
    pub fn cursor(&self) -> (usize, usize) {
        (self.cx, self.cy)
    }
    pub fn is_alt(&self) -> bool {
        self.active == 1
    }
    pub fn scrollback_len(&self) -> usize {
        self.scrollback.len()
    }
    pub fn view_offset(&self) -> usize {
        self.view_offset
    }
    pub fn take_changed(&mut self) -> bool {
        std::mem::replace(&mut self.changed, false)
    }
    pub fn take_responses(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.responses)
    }
    pub fn take_events(&mut self) -> Vec<Event> {
        std::mem::take(&mut self.events)
    }
    pub fn cluster_text(&self, idx: usize) -> &str {
        self.clusters.get(idx).map(|s| s.as_str()).unwrap_or("")
    }
    pub fn link_uri(&self, id: usize) -> &str {
        if id == 0 {
            ""
        } else {
            self.links.get(id - 1).map(|s| s.as_str()).unwrap_or("")
        }
    }
    pub fn sync_active(&self) -> bool {
        match self.sync_since {
            Some(t) if self.modes.sync_output => t.elapsed() < SYNC_TIMEOUT,
            _ => false,
        }
    }

    /// Text of one row of the *active* grid (trailing blanks trimmed). Used by tests and selection.
    pub fn row_text(&self, y: usize) -> String {
        let mut out = String::new();
        if let Some(row) = self.grids[self.active].get(y) {
            for c in &row.cells {
                if c.ch == CONT {
                    continue;
                }
                if c.ch & CLUSTER_BIT != 0 {
                    out.push_str(self.cluster_text((c.ch & !CLUSTER_BIT) as usize));
                } else {
                    out.push(char::from_u32(c.ch).unwrap_or(' '));
                }
            }
        }
        out.trim_end().to_string()
    }

    pub fn cell_at(&self, x: usize, y: usize) -> Option<(Cell, Style)> {
        let c = *self.grids[self.active].get(y)?.cells.get(x)?;
        Some((c, self.styles[c.style as usize]))
    }

    // ----- internal helpers ------------------------------------------------

    fn touch(&mut self, y: usize) {
        if y < self.row_dirty.len() {
            self.row_dirty[y] = true;
        }
        self.changed = true;
    }
    fn touch_all(&mut self) {
        for d in self.row_dirty.iter_mut() {
            *d = true;
        }
        self.changed = true;
    }

    fn recompute_sb_max(&mut self) {
        self.sb_max = self.sb_bytes / (self.cols * 8 + 32);
        while self.scrollback.len() > self.sb_max {
            self.scrollback.pop_front();
        }
    }

    fn reset_tabs(&mut self) {
        self.tabs = (0..self.cols).map(|x| x % 8 == 0).collect();
    }

    fn intern(&mut self, s: Style) -> u32 {
        if let Some(&i) = self.style_map.get(&s) {
            return i;
        }
        if self.styles.len() >= MAX_STYLES {
            self.gc_styles();
            if let Some(&i) = self.style_map.get(&s) {
                return i;
            }
        }
        self.styles.push(s);
        let id = (self.styles.len() - 1) as u32;
        self.style_map.insert(s, id);
        id
    }

    fn gc_styles(&mut self) {
        fn remap(old: &[Style], ns: &mut Vec<Style>, nm: &mut HashMap<Style, u32>, id: &mut u32) {
            let s = old[*id as usize];
            *id = *nm.entry(s).or_insert_with(|| {
                ns.push(s);
                (ns.len() - 1) as u32
            });
        }
        let old = std::mem::take(&mut self.styles);
        let mut ns = vec![Style::default()];
        let mut nm = HashMap::new();
        nm.insert(Style::default(), 0u32);
        for g in self.grids.iter_mut() {
            for r in g.iter_mut() {
                for c in r.cells.iter_mut() {
                    remap(&old, &mut ns, &mut nm, &mut c.style);
                }
            }
        }
        for r in self.scrollback.iter_mut() {
            for c in r.cells.iter_mut() {
                remap(&old, &mut ns, &mut nm, &mut c.style);
            }
        }
        remap(&old, &mut ns, &mut nm, &mut self.cur_id);
        self.styles = ns;
        self.style_map = nm;
    }

    fn refresh_pen(&mut self) {
        self.cur_id = self.intern(self.cur);
    }

    fn erase_cell(&mut self) -> Cell {
        let s = Style { bg: self.cur.bg, ..Style::default() };
        Cell { ch: BLANK, style: self.intern(s) }
    }

    fn new_blank_row(&mut self) -> Row {
        let c = self.erase_cell();
        blank_row(self.cols, c)
    }

    fn cell_wide(&self, ch: u32) -> bool {
        if ch == CONT {
            return false;
        }
        if ch & CLUSTER_BIT != 0 {
            return self
                .clusters
                .get((ch & !CLUSTER_BIT) as usize)
                .and_then(|s| s.chars().next())
                .map(|c| char_width(c) == 2)
                .unwrap_or(false);
        }
        char::from_u32(ch).map(|c| char_width(c) == 2).unwrap_or(false)
    }

    /// Make sure every wide-character lead has its CONT partner and vice versa.
    fn repair_row(&mut self, y: usize) {
        let cols = self.cols;
        let a = self.active;
        for x in 0..cols {
            let ch = self.grids[a][y].cells[x].ch;
            if ch == CONT {
                let ok = x > 0 && {
                    let p = self.grids[a][y].cells[x - 1].ch;
                    p != CONT && self.cell_wide(p)
                };
                if !ok {
                    self.grids[a][y].cells[x] = BL;
                }
            } else if self.cell_wide(ch) {
                let ok = x + 1 < cols && self.grids[a][y].cells[x + 1].ch == CONT;
                if !ok {
                    self.grids[a][y].cells[x] = BL;
                }
            }
        }
    }

    fn clear_span(&mut self, y: usize, x: usize, w: usize) {
        let cols = self.cols;
        let row = &mut self.grids[self.active][y].cells;
        if row[x].ch == CONT && x > 0 {
            row[x - 1] = BL;
        }
        let end = x + w - 1;
        if end + 1 < cols && row[end + 1].ch == CONT {
            row[end + 1] = BL;
        }
    }

    fn push_event(&mut self, e: Event) {
        if self.events.len() >= MAX_EVENTS {
            self.events.remove(0);
        }
        self.events.push(e);
    }

    fn respond(&mut self, bytes: &[u8]) {
        if self.responses.len() + bytes.len() <= MAX_RESPONSE {
            self.responses.extend_from_slice(bytes);
        }
    }

    // ----- printing --------------------------------------------------------

    fn map_charset(&self, c: char) -> char {
        if self.charsets[self.gl] == Charset::Graphics && ('`'..='~').contains(&c) {
            GRAPHICS[(c as u32 - 0x60) as usize]
        } else {
            c
        }
    }

    fn attach_combining(&mut self, c: char) {
        let y = self.cy;
        let a = self.active;
        let mut x = if self.wrap_pending {
            self.cx
        } else if self.cx > 0 {
            self.cx - 1
        } else {
            return;
        };
        if self.grids[a][y].cells[x].ch == CONT && x > 0 {
            x -= 1;
        }
        let ch = self.grids[a][y].cells[x].ch;
        if ch & CLUSTER_BIT != 0 {
            let idx = (ch & !CLUSTER_BIT) as usize;
            if let Some(s) = self.clusters.get_mut(idx) {
                s.push(c);
            }
        } else if self.clusters.len() < MAX_CLUSTERS {
            let mut s = String::new();
            s.push(char::from_u32(ch).unwrap_or(' '));
            s.push(c);
            self.clusters.push(s);
            self.grids[a][y].cells[x].ch = CLUSTER_BIT | (self.clusters.len() - 1) as u32;
        }
        self.last_zwj = c == '\u{200D}';
        self.touch(y);
    }

    fn put_char(&mut self, c: char) {
        let c = self.map_charset(c);
        let w = char_width(c);
        if w == 0 {
            self.attach_combining(c);
            return;
        }
        if self.last_zwj && self.modes.grapheme {
            self.last_zwj = false;
            self.attach_combining(c);
            return;
        }
        self.last_zwj = false;
        self.last_char = c as u32;
        let cols = self.cols;
        if self.wrap_pending {
            if self.modes.autowrap {
                self.wrap_line();
            } else {
                self.wrap_pending = false;
            }
        }
        if w == 2 && self.cx + 1 >= cols {
            if self.modes.autowrap && cols >= 2 {
                let (y, x) = (self.cy, self.cx);
                self.clear_span(y, x, 1);
                self.grids[self.active][y].cells[x] = BL;
                self.wrap_line();
            } else {
                return;
            }
        }
        if self.modes.insert {
            self.insert_chars(w);
        }
        let (y, x) = (self.cy, self.cx);
        self.clear_span(y, x, w);
        let a = self.active;
        let id = self.cur_id;
        self.grids[a][y].cells[x] = Cell { ch: c as u32, style: id };
        if w == 2 {
            self.grids[a][y].cells[x + 1] = Cell { ch: CONT, style: id };
        }
        self.touch(y);
        self.cx += w;
        if self.cx >= cols {
            self.cx = cols - 1;
            self.wrap_pending = true;
        }
    }

    fn wrap_line(&mut self) {
        let (a, y) = (self.active, self.cy);
        self.grids[a][y].wrapped = true;
        self.cx = 0;
        self.wrap_pending = false;
        self.linefeed();
    }

    // ----- scrolling -------------------------------------------------------

    fn linefeed(&mut self) {
        self.wrap_pending = false;
        if self.cy == self.bottom {
            self.scroll_up(self.top, self.bottom, 1);
        } else if self.cy + 1 < self.rows {
            self.cy += 1;
        }
    }

    fn reverse_index(&mut self) {
        self.wrap_pending = false;
        if self.cy == self.top {
            self.scroll_down(self.top, self.bottom, 1);
        } else if self.cy > 0 {
            self.cy -= 1;
        }
    }

    fn scroll_up(&mut self, top: usize, bottom: usize, n: usize) {
        let n = n.min(bottom - top + 1);
        let to_sb = top == 0 && bottom == self.rows - 1 && self.active == 0;
        for _ in 0..n {
            let blank = self.new_blank_row();
            let a = self.active;
            let row = self.grids[a].remove(top);
            self.grids[a].insert(bottom, blank);
            if to_sb && self.sb_max > 0 {
                self.scrollback.push_back(row);
                if self.scrollback.len() > self.sb_max {
                    self.scrollback.pop_front();
                } else if self.view_offset > 0 {
                    self.view_offset += 1;
                }
            }
        }
        for y in top..=bottom {
            self.touch(y);
        }
    }

    fn scroll_down(&mut self, top: usize, bottom: usize, n: usize) {
        let n = n.min(bottom - top + 1);
        for _ in 0..n {
            let blank = self.new_blank_row();
            let a = self.active;
            self.grids[a].remove(bottom);
            self.grids[a].insert(top, blank);
        }
        for y in top..=bottom {
            self.touch(y);
        }
    }

    /// Scroll the viewport into history (positive = older). Returns true if it moved.
    pub fn scroll_view(&mut self, delta: isize) -> bool {
        if self.active == 1 {
            return false;
        }
        let max = self.scrollback.len() as isize;
        let new = (self.view_offset as isize + delta).clamp(0, max) as usize;
        let moved = new != self.view_offset;
        self.view_offset = new;
        if moved {
            self.touch_all();
        }
        moved
    }

    pub fn scroll_to_bottom(&mut self) {
        if self.view_offset != 0 {
            self.view_offset = 0;
            self.touch_all();
        }
    }

    // ----- search ----------------------------------------------------------

    /// Addressable lines: scrollback (oldest first) followed by the active grid.
    pub fn line_count(&self) -> usize {
        self.scrollback.len() + self.rows
    }

    fn line_row(&self, line: usize) -> Option<&Row> {
        let sb = self.scrollback.len();
        if line < sb {
            self.scrollback.get(line)
        } else {
            self.grids[self.active].get(line - sb)
        }
    }

    /// Case-insensitive search over scrollback and the active grid.
    /// Each hit is `(absolute line, first cell, cell count)`; stops after `limit`.
    pub fn search(&self, needle: &str, limit: usize) -> Vec<(usize, usize, usize)> {
        let needle: Vec<char> = needle.chars().flat_map(|c| c.to_lowercase()).collect();
        if needle.is_empty() || limit == 0 {
            return Vec::new();
        }
        let mut hits = Vec::new();
        'lines: for line in 0..self.line_count() {
            let Some(row) = self.line_row(line) else { continue };
            let mut chars: Vec<char> = Vec::with_capacity(row.cells.len());
            let mut cells: Vec<usize> = Vec::with_capacity(row.cells.len());
            for (i, cell) in row.cells.iter().enumerate() {
                if cell.ch == CONT {
                    continue;
                }
                let text = if cell.ch & CLUSTER_BIT != 0 {
                    self.clusters
                        .get((cell.ch & !CLUSTER_BIT) as usize)
                        .cloned()
                        .unwrap_or_default()
                } else {
                    char::from_u32(cell.ch).map(|c| c.to_string()).unwrap_or_default()
                };
                for lowered in text.chars().flat_map(|c| c.to_lowercase()) {
                    chars.push(lowered);
                    cells.push(i);
                }
            }
            if chars.len() < needle.len() {
                continue;
            }
            for start in 0..=chars.len() - needle.len() {
                if chars[start..start + needle.len()] == needle[..] {
                    let first = cells[start];
                    let last = cells[start + needle.len() - 1];
                    hits.push((line, first, last - first + 1));
                    if hits.len() >= limit {
                        break 'lines;
                    }
                }
            }
        }
        hits
    }

    /// Scrolls so `line` is at the top of the viewport and returns its viewport row.
    pub fn scroll_to_line(&mut self, line: usize) -> usize {
        let sb = self.scrollback.len();
        if line >= sb {
            self.view_offset = 0;
            (line - sb).min(self.rows.saturating_sub(1))
        } else {
            self.view_offset = sb - line;
            self.touch_all();
            0
        }
    }

    // ----- erase / insert / delete -----------------------------------------

    fn erase_range(&mut self, y: usize, x0: usize, x1: usize) {
        let e = self.erase_cell();
        let a = self.active;
        let x1 = x1.min(self.cols);
        if x0 >= x1 {
            return;
        }
        for x in x0..x1 {
            self.grids[a][y].cells[x] = e;
        }
        if x1 == self.cols {
            self.grids[a][y].wrapped = false;
        }
        self.repair_row(y);
        self.touch(y);
    }

    fn erase_rows(&mut self, y0: usize, y1: usize) {
        for y in y0..y1.min(self.rows) {
            let cols = self.cols;
            self.erase_range(y, 0, cols);
        }
    }

    fn insert_chars(&mut self, n: usize) {
        let (y, cx, cols) = (self.cy, self.cx, self.cols);
        let n = n.min(cols - cx);
        let e = self.erase_cell();
        let row = &mut self.grids[self.active][y].cells;
        for i in (cx + n..cols).rev() {
            row[i] = row[i - n];
        }
        for c in row.iter_mut().skip(cx).take(n) {
            *c = e;
        }
        self.repair_row(y);
        self.touch(y);
    }

    fn delete_chars(&mut self, n: usize) {
        let (y, cx, cols) = (self.cy, self.cx, self.cols);
        let n = n.min(cols - cx);
        let e = self.erase_cell();
        let row = &mut self.grids[self.active][y].cells;
        for i in cx..cols - n {
            row[i] = row[i + n];
        }
        for c in row.iter_mut().skip(cols - n) {
            *c = e;
        }
        self.repair_row(y);
        self.touch(y);
    }

    fn insert_lines(&mut self, n: usize) {
        if self.cy < self.top || self.cy > self.bottom {
            return;
        }
        self.scroll_down(self.cy, self.bottom, n);
        self.cx = 0;
        self.wrap_pending = false;
    }

    fn delete_lines(&mut self, n: usize) {
        if self.cy < self.top || self.cy > self.bottom {
            return;
        }
        let n = n.min(self.bottom - self.cy + 1);
        for _ in 0..n {
            let blank = self.new_blank_row();
            let a = self.active;
            self.grids[a].remove(self.cy);
            self.grids[a].insert(self.bottom, blank);
        }
        for y in self.cy..=self.bottom {
            self.touch(y);
        }
        self.cx = 0;
        self.wrap_pending = false;
    }

    // ----- cursor ----------------------------------------------------------

    fn row_limits(&self) -> (usize, usize) {
        if self.modes.origin {
            (self.top, self.bottom)
        } else {
            (0, self.rows - 1)
        }
    }

    fn move_to(&mut self, row: usize, col: usize) {
        let (lo, hi) = self.row_limits();
        self.cy = (lo + row.saturating_sub(1)).min(hi);
        self.cx = col.saturating_sub(1).min(self.cols - 1);
        self.wrap_pending = false;
    }

    fn tab_forward(&mut self, n: usize) {
        for _ in 0..n {
            let mut x = self.cx + 1;
            while x < self.cols - 1 && !self.tabs[x] {
                x += 1;
            }
            self.cx = x.min(self.cols - 1);
        }
        self.wrap_pending = false;
    }

    fn tab_back(&mut self, n: usize) {
        for _ in 0..n {
            let mut x = self.cx.saturating_sub(1);
            while x > 0 && !self.tabs[x] {
                x -= 1;
            }
            self.cx = x;
        }
        self.wrap_pending = false;
    }

    fn save_cursor(&mut self) {
        self.saved = Some(Saved {
            cx: self.cx,
            cy: self.cy,
            wrap_pending: self.wrap_pending,
            cur: self.cur,
            origin: self.modes.origin,
            charsets: self.charsets,
            gl: self.gl,
        });
    }

    fn restore_cursor(&mut self) {
        if let Some(s) = self.saved.clone() {
            self.cx = s.cx.min(self.cols - 1);
            self.cy = s.cy.min(self.rows - 1);
            self.wrap_pending = s.wrap_pending;
            self.cur = s.cur;
            self.modes.origin = s.origin;
            self.charsets = s.charsets;
            self.gl = s.gl;
            self.refresh_pen();
        } else {
            self.cx = 0;
            self.cy = 0;
            self.wrap_pending = false;
        }
    }

    fn switch_alt(&mut self, on: bool, save: bool) {
        if on == (self.active == 1) {
            return;
        }
        if on {
            if save {
                self.save_cursor();
            }
            self.active = 1;
            self.view_offset = 0;
            let e = self.erase_cell();
            self.grids[1] = vec![blank_row(self.cols, e); self.rows];
        } else {
            self.active = 0;
            if save {
                self.restore_cursor();
            }
        }
        self.top = 0;
        self.bottom = self.rows - 1;
        self.wrap_pending = false;
        self.touch_all();
    }

    // ----- resize ----------------------------------------------------------

    pub fn resize(&mut self, cols: usize, rows: usize) {
        let cols = cols.clamp(1, MAX_DIM);
        let rows = rows.clamp(1, MAX_DIM);
        if cols == self.cols && rows == self.rows {
            return;
        }
        // Rows.
        if rows < self.rows {
            let mut remove = self.rows - rows;
            // Primary: drop blank lines below the cursor first, then push top lines to scrollback.
            if self.active == 0 {
                while remove > 0 && self.grids[0].len() > self.cy + 1 {
                    self.grids[0].pop();
                    remove -= 1;
                }
                while remove > 0 {
                    let row = self.grids[0].remove(0);
                    if self.sb_max > 0 {
                        self.scrollback.push_back(row);
                    }
                    self.cy = self.cy.saturating_sub(1);
                    remove -= 1;
                }
                while self.scrollback.len() > self.sb_max {
                    self.scrollback.pop_front();
                }
                self.grids[1].truncate(rows);
            } else {
                self.grids[1].truncate(rows);
                self.grids[0].truncate(rows);
            }
        } else if rows > self.rows {
            let add = rows - self.rows;
            if self.active == 0 {
                let mut pulled = 0;
                while pulled < add {
                    match self.scrollback.pop_back() {
                        Some(r) => {
                            self.grids[0].insert(0, r);
                            pulled += 1;
                        }
                        None => break,
                    }
                }
                self.cy += pulled;
                for _ in pulled..add {
                    self.grids[0].push(blank_row(self.cols, BL));
                }
                for _ in 0..add {
                    self.grids[1].push(blank_row(self.cols, BL));
                }
            } else {
                for _ in 0..add {
                    self.grids[0].push(blank_row(self.cols, BL));
                    self.grids[1].push(blank_row(self.cols, BL));
                }
            }
        }
        self.rows = rows;
        // Columns.
        for g in self.grids.iter_mut() {
            for r in g.iter_mut() {
                r.cells.resize(cols, BL);
            }
        }
        self.cols = cols;
        for y in 0..self.rows {
            self.repair_row(y);
        }
        self.top = 0;
        self.bottom = rows - 1;
        self.cx = self.cx.min(cols - 1);
        self.cy = self.cy.min(rows - 1);
        self.wrap_pending = false;
        self.view_offset = 0;
        self.row_dirty = vec![true; rows];
        self.reset_tabs();
        self.recompute_sb_max();
        self.changed = true;
    }

    fn full_reset(&mut self) {
        self.active = 0;
        self.cur = Style::default();
        self.cur_id = 0;
        self.modes = Modes::default();
        self.charsets = [Charset::Ascii; 2];
        self.gl = 0;
        self.top = 0;
        self.bottom = self.rows - 1;
        self.saved = None;
        self.cursor_shape = 0;
        self.sync_since = None;
        self.view_offset = 0;
        self.reset_tabs();
        for g in 0..2 {
            self.grids[g] = vec![blank_row(self.cols, BL); self.rows];
        }
        self.cx = 0;
        self.cy = 0;
        self.wrap_pending = false;
        self.touch_all();
    }

    fn soft_reset(&mut self) {
        self.cur = Style::default();
        self.cur_id = 0;
        let (grapheme, mouse, sgr, bp) =
            (self.modes.grapheme, self.modes.mouse, self.modes.mouse_sgr, self.modes.bracketed_paste);
        self.modes = Modes::default();
        self.modes.grapheme = grapheme;
        self.modes.mouse = mouse;
        self.modes.mouse_sgr = sgr;
        self.modes.bracketed_paste = bp;
        self.charsets = [Charset::Ascii; 2];
        self.gl = 0;
        self.top = 0;
        self.bottom = self.rows - 1;
        self.saved = None;
        self.wrap_pending = false;
    }

    // ----- SGR -------------------------------------------------------------

    fn parse_extended_color(p: &Params, i: usize) -> (Option<Color>, usize) {
        // Colon form: 38:2::r:g:b / 38:2:r:g:b / 38:5:n
        if i + 1 < p.len && p.sub[i + 1] {
            let mut j = i + 1;
            let mut s: [u32; 8] = [0; 8];
            let mut n = 0;
            while j < p.len && p.sub[j] && n < 8 {
                s[n] = p.v[j];
                n += 1;
                j += 1;
            }
            let color = match (s[0], n) {
                (5, k) if k >= 2 => Some(Color::indexed(s[1].min(255) as u8)),
                (2, k) if k >= 5 => Some(Color::rgb(s[2].min(255) as u8, s[3].min(255) as u8, s[4].min(255) as u8)),
                (2, 4) => Some(Color::rgb(s[1].min(255) as u8, s[2].min(255) as u8, s[3].min(255) as u8)),
                _ => None,
            };
            return (color, j - i - 1);
        }
        // Semicolon form.
        if i + 1 < p.len {
            match p.v[i + 1] {
                5 if i + 2 < p.len => return (Some(Color::indexed(p.v[i + 2].min(255) as u8)), 2),
                2 if i + 4 < p.len => {
                    return (
                        Some(Color::rgb(
                            p.v[i + 2].min(255) as u8,
                            p.v[i + 3].min(255) as u8,
                            p.v[i + 4].min(255) as u8,
                        )),
                        4,
                    )
                }
                _ => {}
            }
        }
        (None, p.len.saturating_sub(i + 1))
    }

    fn sgr(&mut self, p: &Params) {
        if p.len == 0 {
            self.cur = Style { link: self.cur.link, ..Style::default() };
            self.refresh_pen();
            return;
        }
        let mut i = 0;
        while i < p.len {
            let v = p.v[i];
            let mut skip = 0;
            match v {
                0 => self.cur = Style { link: self.cur.link, ..Style::default() },
                1 => self.cur.attrs |= attr::BOLD,
                2 => self.cur.attrs |= attr::DIM,
                3 => self.cur.attrs |= attr::ITALIC,
                4 => {
                    if i + 1 < p.len && p.sub[i + 1] {
                        if p.v[i + 1] == 0 {
                            self.cur.attrs &= !attr::UNDERLINE;
                        } else {
                            self.cur.attrs |= attr::UNDERLINE;
                        }
                        skip = 1;
                    } else {
                        self.cur.attrs |= attr::UNDERLINE;
                    }
                }
                5 | 6 => self.cur.attrs |= attr::BLINK,
                7 => self.cur.attrs |= attr::INVERSE,
                8 => self.cur.attrs |= attr::HIDDEN,
                9 => self.cur.attrs |= attr::STRIKE,
                21 => self.cur.attrs |= attr::UNDERLINE,
                22 => self.cur.attrs &= !(attr::BOLD | attr::DIM),
                23 => self.cur.attrs &= !attr::ITALIC,
                24 => self.cur.attrs &= !attr::UNDERLINE,
                25 => self.cur.attrs &= !attr::BLINK,
                27 => self.cur.attrs &= !attr::INVERSE,
                28 => self.cur.attrs &= !attr::HIDDEN,
                29 => self.cur.attrs &= !attr::STRIKE,
                30..=37 => self.cur.fg = Color::indexed((v - 30) as u8),
                38 => {
                    let (c, n) = Self::parse_extended_color(p, i);
                    if let Some(c) = c {
                        self.cur.fg = c;
                    }
                    skip = n;
                }
                39 => self.cur.fg = Color::DEFAULT,
                40..=47 => self.cur.bg = Color::indexed((v - 40) as u8),
                48 => {
                    let (c, n) = Self::parse_extended_color(p, i);
                    if let Some(c) = c {
                        self.cur.bg = c;
                    }
                    skip = n;
                }
                49 => self.cur.bg = Color::DEFAULT,
                58 => {
                    let (_, n) = Self::parse_extended_color(p, i);
                    skip = n;
                }
                90..=97 => self.cur.fg = Color::indexed((v - 90 + 8) as u8),
                100..=107 => self.cur.bg = Color::indexed((v - 100 + 8) as u8),
                _ => {
                    // Unknown parameter: swallow its sub-parameters.
                    while i + 1 + skip < p.len && p.sub[i + 1 + skip] {
                        skip += 1;
                    }
                }
            }
            i += 1 + skip;
        }
        self.refresh_pen();
    }

    // ----- modes -----------------------------------------------------------

    fn set_private_mode(&mut self, n: u32, on: bool) {
        match n {
            1 => self.modes.app_cursor = on,
            5 => self.modes.reverse = on,
            6 => {
                self.modes.origin = on;
                self.move_to(1, 1);
            }
            7 => self.modes.autowrap = on,
            9 => self.modes.mouse = if on { 1 } else if self.modes.mouse == 1 { 0 } else { self.modes.mouse },
            25 => self.modes.cursor_visible = on,
            47 | 1047 => self.switch_alt(on, false),
            1048 => {
                if on {
                    self.save_cursor()
                } else {
                    self.restore_cursor()
                }
            }
            1049 => self.switch_alt(on, true),
            1000 | 1002 | 1003 => {
                let level = match n {
                    1000 => 2,
                    1002 => 3,
                    _ => 4,
                };
                if on {
                    self.modes.mouse = level;
                } else if self.modes.mouse == level {
                    self.modes.mouse = 0;
                }
            }
            1004 => self.modes.focus_events = on,
            1006 => self.modes.mouse_sgr = on,
            2004 => self.modes.bracketed_paste = on,
            2026 => {
                self.modes.sync_output = on;
                self.sync_since = if on { Some(Instant::now()) } else { None };
                if !on {
                    self.touch_all();
                }
            }
            2027 => self.modes.grapheme = on,
            _ => {}
        }
        self.changed = true;
    }

    fn private_mode_state(&self, n: u32) -> u8 {
        let b = |v: bool| if v { 1 } else { 2 };
        match n {
            1 => b(self.modes.app_cursor),
            5 => b(self.modes.reverse),
            6 => b(self.modes.origin),
            7 => b(self.modes.autowrap),
            25 => b(self.modes.cursor_visible),
            47 | 1047 | 1049 => b(self.active == 1),
            1000 => b(self.modes.mouse == 2),
            1002 => b(self.modes.mouse == 3),
            1003 => b(self.modes.mouse == 4),
            1004 => b(self.modes.focus_events),
            1006 => b(self.modes.mouse_sgr),
            2004 => b(self.modes.bracketed_paste),
            2026 => b(self.modes.sync_output),
            2027 => b(self.modes.grapheme),
            _ => 0,
        }
    }

    // ----- OSC -------------------------------------------------------------

    fn set_link(&mut self, uri: &str) {
        if uri.is_empty() {
            self.cur.link = 0;
        } else if let Some(&id) = self.link_map.get(uri) {
            self.cur.link = id;
        } else if self.links.len() < MAX_LINKS {
            self.links.push(uri.to_string());
            let id = self.links.len() as u16;
            self.link_map.insert(uri.to_string(), id);
            self.cur.link = id;
        }
        self.refresh_pen();
    }

    // ----- snapshot --------------------------------------------------------

    pub fn snapshot_len(&self) -> usize {
        HEADER_INTS + self.rows + self.cols * self.rows * 4
    }

    /// Fill `out` (length >= `snapshot_len`) with the viewport.
    /// Layout (u32): header[16], per-row flags[rows], cells[rows*cols*4] = ch, fg, bg, attrs|link<<16.
    /// Header: 0 version, 1 cols, 2 rows, 3 cursor x, 4 cursor y, 5 flags, 6 mouse mode,
    /// 7 view offset, 8 scrollback len, 9 cursor shape.
    /// Flags: 1 cursor visible, 2 app cursor, 4 alt screen, 8 bracketed paste, 16 sync active,
    /// 32 mouse sgr, 64 reverse video, 128 focus events.
    pub fn snapshot(&mut self, out: &mut [u32]) -> bool {
        let need = self.snapshot_len();
        if out.len() < need {
            return false;
        }
        let (cols, rows) = (self.cols, self.rows);
        let sync = self.sync_active();
        let mut flags = 0u32;
        if self.modes.cursor_visible && self.view_offset == 0 {
            flags |= 1;
        }
        if self.modes.app_cursor {
            flags |= 2;
        }
        if self.active == 1 {
            flags |= 4;
        }
        if self.modes.bracketed_paste {
            flags |= 8;
        }
        if sync {
            flags |= 16;
        }
        if self.modes.mouse_sgr {
            flags |= 32;
        }
        if self.modes.reverse {
            flags |= 64;
        }
        if self.modes.focus_events {
            flags |= 128;
        }
        out[..HEADER_INTS].fill(0);
        out[0] = 1;
        out[1] = cols as u32;
        out[2] = rows as u32;
        out[3] = self.cx as u32;
        out[4] = self.cy as u32;
        out[5] = flags;
        out[6] = self.modes.mouse as u32;
        out[7] = self.view_offset as u32;
        out[8] = self.scrollback.len() as u32;
        out[9] = self.cursor_shape as u32;
        let sb = &self.scrollback;
        let grid = &self.grids[self.active];
        let styles = &self.styles;
        let sb_len = sb.len();
        let base_line = sb_len - self.view_offset.min(sb_len);
        for r in 0..rows {
            let line = base_line + r;
            let row: &Row = if line < sb_len { &sb[line] } else { &grid[line - sb_len] };
            let dirty = self.view_offset > 0 || self.row_dirty[r];
            out[HEADER_INTS + r] = (dirty as u32) | ((row.wrapped as u32) << 1);
            let mut o = HEADER_INTS + rows + r * cols * 4;
            for x in 0..cols {
                match row.cells.get(x) {
                    Some(c) => {
                        let s = styles[c.style as usize];
                        out[o] = c.ch;
                        out[o + 1] = s.fg.0;
                        out[o + 2] = s.bg.0;
                        out[o + 3] = s.attrs as u32 | ((s.link as u32) << 16);
                    }
                    None => {
                        out[o] = BLANK;
                        out[o + 1] = 0;
                        out[o + 2] = 0;
                        out[o + 3] = 0;
                    }
                }
                o += 4;
            }
        }
        for d in self.row_dirty.iter_mut() {
            *d = false;
        }
        true
    }
}

impl Perform for Screen {
    fn print(&mut self, c: char) {
        self.put_char(c);
    }

    fn execute(&mut self, b: u8) {
        match b {
            0x07 => self.push_event(Event::Bell),
            0x08 => {
                self.cx = self.cx.saturating_sub(1);
                self.wrap_pending = false;
            }
            0x09 => self.tab_forward(1),
            0x0A | 0x0B | 0x0C => {
                self.linefeed();
                if self.modes.newline {
                    self.cx = 0;
                }
            }
            0x0D => {
                self.cx = 0;
                self.wrap_pending = false;
            }
            0x0E => self.gl = 1,
            0x0F => self.gl = 0,
            _ => {}
        }
    }

    fn esc(&mut self, inter: &[u8], fin: u8) {
        match (inter, fin) {
            ([], b'7') => self.save_cursor(),
            ([], b'8') => self.restore_cursor(),
            ([], b'D') => self.linefeed(),
            ([], b'E') => {
                self.cx = 0;
                self.linefeed();
            }
            ([], b'M') => self.reverse_index(),
            ([], b'H') => {
                let x = self.cx;
                self.tabs[x] = true;
            }
            ([], b'c') => self.full_reset(),
            ([], b'=') => self.modes.app_keypad = true,
            ([], b'>') => self.modes.app_keypad = false,
            ([b'('], f) => self.charsets[0] = if f == b'0' { Charset::Graphics } else { Charset::Ascii },
            ([b')'], f) => self.charsets[1] = if f == b'0' { Charset::Graphics } else { Charset::Ascii },
            ([b'#'], b'8') => {
                let e = Cell { ch: 'E' as u32, style: 0 };
                let a = self.active;
                for y in 0..self.rows {
                    for x in 0..self.cols {
                        self.grids[a][y].cells[x] = e;
                    }
                }
                self.touch_all();
            }
            _ => {}
        }
    }

    fn csi(&mut self, p: &Params, inter: &[u8], private: u8, fin: u8) {
        let n1 = |d: u32| p.nth(0, d) as usize;
        match (private, inter, fin) {
            (0, [], b'A') => {
                let lim = if self.cy >= self.top { self.top } else { 0 };
                self.cy = self.cy.saturating_sub(n1(1)).max(lim);
                self.wrap_pending = false;
            }
            (0, [], b'B') | (0, [], b'e') => {
                let lim = if self.cy <= self.bottom { self.bottom } else { self.rows - 1 };
                self.cy = (self.cy + n1(1)).min(lim);
                self.wrap_pending = false;
            }
            (0, [], b'C') | (0, [], b'a') => {
                self.cx = (self.cx + n1(1)).min(self.cols - 1);
                self.wrap_pending = false;
            }
            (0, [], b'D') => {
                self.cx = self.cx.saturating_sub(n1(1));
                self.wrap_pending = false;
            }
            (0, [], b'E') => {
                let lim = if self.cy <= self.bottom { self.bottom } else { self.rows - 1 };
                self.cy = (self.cy + n1(1)).min(lim);
                self.cx = 0;
                self.wrap_pending = false;
            }
            (0, [], b'F') => {
                let lim = if self.cy >= self.top { self.top } else { 0 };
                self.cy = self.cy.saturating_sub(n1(1)).max(lim);
                self.cx = 0;
                self.wrap_pending = false;
            }
            (0, [], b'G') | (0, [], b'`') => {
                self.cx = (n1(1) - 1).min(self.cols - 1);
                self.wrap_pending = false;
            }
            (0, [], b'H') | (0, [], b'f') => self.move_to(p.nth(0, 1) as usize, p.nth(1, 1) as usize),
            (0, [], b'd') => {
                let (lo, hi) = self.row_limits();
                self.cy = (lo + n1(1) - 1).min(hi);
                self.wrap_pending = false;
            }
            (0, [], b'I') => self.tab_forward(n1(1)),
            (0, [], b'Z') => self.tab_back(n1(1)),
            (0, [], b'J') => {
                let (cx, cy, rows, cols) = (self.cx, self.cy, self.rows, self.cols);
                match p.nth_raw(0).unwrap_or(0) {
                    0 => {
                        self.erase_range(cy, cx, cols);
                        self.erase_rows(cy + 1, rows);
                    }
                    1 => {
                        self.erase_rows(0, cy);
                        self.erase_range(cy, 0, cx + 1);
                    }
                    2 => self.erase_rows(0, rows),
                    3 => {
                        self.scrollback.clear();
                        self.view_offset = 0;
                        self.touch_all();
                    }
                    _ => {}
                }
                self.wrap_pending = false;
            }
            (0, [], b'K') => {
                let (cx, cy, cols) = (self.cx, self.cy, self.cols);
                match p.nth_raw(0).unwrap_or(0) {
                    0 => self.erase_range(cy, cx, cols),
                    1 => self.erase_range(cy, 0, cx + 1),
                    2 => self.erase_range(cy, 0, cols),
                    _ => {}
                }
            }
            (0, [], b'X') => {
                let (cx, cy) = (self.cx, self.cy);
                self.erase_range(cy, cx, cx + n1(1));
            }
            (0, [], b'@') => self.insert_chars(n1(1)),
            (0, [], b'P') => self.delete_chars(n1(1)),
            (0, [], b'L') => self.insert_lines(n1(1)),
            (0, [], b'M') => self.delete_lines(n1(1)),
            (0, [], b'S') => self.scroll_up(self.top, self.bottom, n1(1)),
            (0, [], b'T') => self.scroll_down(self.top, self.bottom, n1(1)),
            (0, [], b'b') => {
                if let Some(c) = char::from_u32(self.last_char) {
                    let n = n1(1).min(self.cols * self.rows);
                    for _ in 0..n {
                        self.put_char(c);
                    }
                }
            }
            (0, [], b'g') => match p.nth_raw(0).unwrap_or(0) {
                0 => {
                    let x = self.cx;
                    self.tabs[x] = false;
                }
                3 => self.tabs.iter_mut().for_each(|t| *t = false),
                _ => {}
            },
            (0, [], b'm') => self.sgr(p),
            (0, [], b'r') => {
                let top = p.nth(0, 1) as usize - 1;
                let bottom = (p.nth(1, self.rows as u32) as usize).min(self.rows) - 1;
                if top < bottom {
                    self.top = top;
                    self.bottom = bottom;
                    self.move_to(1, 1);
                }
            }
            (0, [], b's') => self.save_cursor(),
            (0, [], b'u') => self.restore_cursor(),
            (0, [], b'h') | (0, [], b'l') => {
                let on = fin == b'h';
                for i in 0..p.len {
                    if p.sub[i] {
                        continue;
                    }
                    match p.v[i] {
                        4 => self.modes.insert = on,
                        20 => self.modes.newline = on,
                        _ => {}
                    }
                }
            }
            (b'?', [], b'h') | (b'?', [], b'l') => {
                let on = fin == b'h';
                for i in 0..p.len {
                    if !p.sub[i] {
                        self.set_private_mode(p.v[i], on);
                    }
                }
            }
            (b'?', [b'$'], b'p') => {
                let n = p.nth_raw(0).unwrap_or(0);
                let st = self.private_mode_state(n);
                let r = format!("\x1b[?{};{}$y", n, st);
                self.respond(r.as_bytes());
            }
            (0, [b' '], b'q') => self.cursor_shape = p.nth_raw(0).unwrap_or(0).min(6) as u8,
            (0, [b'!'], b'p') => self.soft_reset(),
            (0, [], b'c') => self.respond(b"\x1b[?62;22c"),
            (b'>', [], b'c') => self.respond(b"\x1b[>1;10;0c"),
            (b'>', [], b'q') => self.respond(b"\x1bP>|rustterm(0.1)\x1b\\"),
            (0, [], b'n') => match p.nth_raw(0).unwrap_or(0) {
                5 => self.respond(b"\x1b[0n"),
                6 => {
                    let row = if self.modes.origin { self.cy.saturating_sub(self.top) } else { self.cy } + 1;
                    let r = format!("\x1b[{};{}R", row, self.cx + 1);
                    self.respond(r.as_bytes());
                }
                _ => {}
            },
            (0, [], b't') => {
                if p.nth_raw(0) == Some(18) {
                    let r = format!("\x1b[8;{};{}t", self.rows, self.cols);
                    self.respond(r.as_bytes());
                }
            }
            _ => {}
        }
    }

    fn osc(&mut self, data: &[u8]) {
        let s = String::from_utf8_lossy(data);
        let (num, rest) = match s.split_once(';') {
            Some((n, r)) => (n, r),
            None => (&*s, ""),
        };
        match num {
            "0" | "2" => {
                let t: String = rest.chars().filter(|c| !c.is_control()).take(256).collect();
                self.push_event(Event::Title(t));
            }
            "7" => self.push_event(Event::Cwd(rest.chars().take(2048).collect())),
            "8" => {
                // OSC 8 ; params ; URI
                let uri = rest.split_once(';').map(|(_, u)| u).unwrap_or("");
                let uri: String = uri.chars().take(2048).collect();
                self.set_link(&uri);
            }
            "52" => {
                // OSC 52 ; selection ; base64 — queries ("?") are never answered.
                if let Some((_, payload)) = rest.split_once(';') {
                    if payload != "?" && !payload.is_empty() {
                        self.push_event(Event::Clipboard(payload.to_string()));
                    }
                }
            }
            "7701" => {
                let cmd: String = rest.chars().filter(|c| !c.is_control()).take(2048).collect();
                if !cmd.is_empty() {
                    self.push_event(Event::Command(cmd));
                }
            }
            "133" => {
                let mut parts = rest.split(';');
                if let Some(k) = parts.next().and_then(|k| k.bytes().next()) {
                    if k == b'D' {
                        let code = parts
                            .next()
                            .and_then(|c| c.trim().parse::<i32>().ok())
                            .unwrap_or(0);
                        self.push_event(Event::CommandDone(code));
                    } else {
                        self.push_event(Event::Prompt(k));
                    }
                }
            }
            _ => {}
        }
    }
}

// ----- selection / text extraction (viewport coordinates) -----------------------------------------

impl Screen {
    fn view_row(&self, r: usize) -> Option<&Row> {
        if r >= self.rows {
            return None;
        }
        let sb_len = self.scrollback.len();
        let line = sb_len - self.view_offset.min(sb_len) + r;
        if line < sb_len {
            self.scrollback.get(line)
        } else {
            self.grids[self.active].get(line - sb_len)
        }
    }

    fn push_cell_text(&self, ch: u32, out: &mut String) {
        if ch == CONT {
            return;
        }
        if ch & CLUSTER_BIT != 0 {
            out.push_str(self.cluster_text((ch & !CLUSTER_BIT) as usize));
        } else {
            out.push(char::from_u32(ch).unwrap_or(' '));
        }
    }

    fn cell_ch(&self, row: &Row, x: usize) -> u32 {
        row.cells.get(x).map(|c| c.ch).unwrap_or(BLANK)
    }

    /// Text between two viewport cells `(col, row)` (inclusive). Rows that soft-wrapped are joined
    /// without a newline; trailing blanks are trimmed where the selection reaches the end of a row.
    /// With `block` the selection is a rectangle and every row becomes its own line.
    pub fn selection_text(&self, a: (usize, usize), b: (usize, usize), block: bool) -> String {
        if self.cols == 0 || self.rows == 0 {
            return String::new();
        }
        let clamp = |p: (usize, usize)| (p.0.min(self.cols - 1), p.1.min(self.rows - 1));
        let (mut a, mut b) = (clamp(a), clamp(b));
        let mut out = String::new();
        if block {
            let (c0, c1) = (a.0.min(b.0), a.0.max(b.0));
            let (r0, r1) = (a.1.min(b.1), a.1.max(b.1));
            for y in r0..=r1 {
                let Some(row) = self.view_row(y) else { continue };
                let mut line = String::new();
                for x in c0..=c1 {
                    self.push_cell_text(self.cell_ch(row, x), &mut line);
                }
                out.push_str(line.trim_end());
                if y != r1 {
                    out.push('\n');
                }
            }
            return out;
        }
        if (a.1, a.0) > (b.1, b.0) {
            std::mem::swap(&mut a, &mut b);
        }
        for y in a.1..=b.1 {
            let Some(row) = self.view_row(y) else { continue };
            let mut x0 = if y == a.1 { a.0 } else { 0 };
            let x1 = if y == b.1 { b.0 } else { self.cols - 1 };
            if x0 > 0 && self.cell_ch(row, x0) == CONT {
                x0 -= 1; // started on the right half of a wide character
            }
            let mut line = String::new();
            for x in x0..=x1 {
                self.push_cell_text(self.cell_ch(row, x), &mut line);
            }
            let wraps = row.wrapped && y != b.1 && x1 == self.cols - 1;
            if x1 == self.cols - 1 && !wraps {
                out.push_str(line.trim_end());
            } else {
                out.push_str(&line);
            }
            if y != b.1 && !wraps {
                out.push('\n');
            }
        }
        out
    }

    fn char_class(ch: u32) -> u8 {
        if ch == BLANK || ch == 0 {
            return 0;
        }
        match char::from_u32(ch & !CLUSTER_BIT) {
            Some(c) if " \t\"'`()[]{}<>|;,".contains(c) => 1,
            _ => 2,
        }
    }

    /// Inclusive column range of the "word" under `(col, row)`: a run of cells of the same class
    /// (blank / delimiter / word, where URLs and paths count as words).
    pub fn word_bounds(&self, col: usize, row: usize) -> (usize, usize) {
        let col = col.min(self.cols.saturating_sub(1));
        let Some(r) = self.view_row(row) else { return (col, col) };
        let mut c = col;
        if c > 0 && self.cell_ch(r, c) == CONT {
            c -= 1;
        }
        let class = Self::char_class(self.cell_ch(r, c));
        let mut x0 = c;
        while x0 > 0 {
            let ch = self.cell_ch(r, x0 - 1);
            let eff = if ch == CONT && x0 > 1 { self.cell_ch(r, x0 - 2) } else { ch };
            if Self::char_class(eff) != class {
                break;
            }
            x0 -= 1;
        }
        let mut x1 = c;
        while x1 + 1 < self.cols {
            let ch = self.cell_ch(r, x1 + 1);
            let eff = if ch == CONT { self.cell_ch(r, x1) } else { ch };
            if Self::char_class(eff) != class {
                break;
            }
            x1 += 1;
        }
        (x0, x1)
    }

    /// Viewport rows `(first, last)` of the logical line containing `row` (follows soft wraps).
    pub fn line_bounds(&self, row: usize) -> (usize, usize) {
        let row = row.min(self.rows.saturating_sub(1));
        let mut r0 = row;
        while r0 > 0 && self.view_row(r0 - 1).map(|r| r.wrapped).unwrap_or(false) {
            r0 -= 1;
        }
        let mut r1 = row;
        while r1 + 1 < self.rows && self.view_row(r1).map(|r| r.wrapped).unwrap_or(false) {
            r1 += 1;
        }
        (r0, r1)
    }
}
