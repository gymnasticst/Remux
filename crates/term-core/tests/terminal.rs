use term_core::key::*;
use term_core::screen::{attr, Color, Event, CLUSTER_BIT, CONT};
use term_core::Terminal;

fn term(cols: usize, rows: usize) -> Terminal {
    Terminal::new(cols, rows, 1 << 20)
}
fn feed(t: &mut Terminal, s: &str) {
    t.feed(s.as_bytes());
}
fn rows(t: &Terminal) -> Vec<String> {
    (0..t.screen.rows()).map(|y| t.screen.row_text(y)).collect()
}

#[test]
fn plain_text_and_newlines() {
    let mut t = term(20, 4);
    feed(&mut t, "hello\r\nworld");
    assert_eq!(rows(&t), ["hello", "world", "", ""]);
    assert_eq!(t.screen.cursor(), (5, 1));
}

#[test]
fn autowrap_and_pending_wrap() {
    let mut t = term(5, 3);
    feed(&mut t, "abcde");
    assert_eq!(t.screen.cursor(), (4, 0), "pending wrap keeps cursor on last column");
    feed(&mut t, "f");
    assert_eq!(rows(&t), ["abcde", "f", ""]);
}

#[test]
fn scrolls_into_scrollback() {
    let mut t = term(10, 3);
    for i in 0..6 {
        feed(&mut t, &format!("line{}\r\n", i));
    }
    assert!(t.screen.scrollback_len() >= 4);
    assert_eq!(rows(&t), ["line4", "line5", ""]);
}

#[test]
fn cursor_movement_and_erase() {
    let mut t = term(10, 5);
    feed(&mut t, "\x1b[3;4HX\x1b[1;1HY");
    assert_eq!(t.screen.row_text(2), "   X");
    assert_eq!(t.screen.row_text(0), "Y");
    feed(&mut t, "\x1b[3;1Habcdef\x1b[3;3H\x1b[K");
    assert_eq!(t.screen.row_text(2), "ab");
    feed(&mut t, "\x1b[2J");
    assert!(rows(&t).iter().all(|r| r.is_empty()));
}

#[test]
fn sgr_colors_and_attrs() {
    let mut t = term(10, 2);
    feed(&mut t, "\x1b[1;31mA\x1b[0mB\x1b[38;2;10;20;30mC\x1b[48;5;200mD\x1b[38:2::1:2:3mE");
    let (_, a) = t.screen.cell_at(0, 0).unwrap();
    assert_eq!(a.fg, Color::indexed(1));
    assert_ne!(a.attrs & attr::BOLD, 0);
    let (_, b) = t.screen.cell_at(1, 0).unwrap();
    assert_eq!((b.fg, b.attrs), (Color::DEFAULT, 0));
    let (_, c) = t.screen.cell_at(2, 0).unwrap();
    assert_eq!(c.fg, Color::rgb(10, 20, 30));
    let (_, d) = t.screen.cell_at(3, 0).unwrap();
    assert_eq!(d.bg, Color::indexed(200));
    let (_, e) = t.screen.cell_at(4, 0).unwrap();
    assert_eq!(e.fg, Color::rgb(1, 2, 3), "colon form with empty colorspace id");
}

#[test]
fn scroll_region_and_insert_delete_lines() {
    let mut t = term(6, 5);
    feed(&mut t, "1\r\n2\r\n3\r\n4\r\n5");
    feed(&mut t, "\x1b[2;4r\x1b[4;1H\n");
    assert_eq!(rows(&t), ["1", "3", "4", "", "5"]);
    feed(&mut t, "\x1b[2;1H\x1b[L");
    assert_eq!(rows(&t), ["1", "", "3", "4", "5"]);
    feed(&mut t, "\x1b[M");
    assert_eq!(rows(&t), ["1", "3", "4", "", "5"]);
}

#[test]
fn wide_chars_take_two_cells() {
    let mut t = term(6, 2);
    feed(&mut t, "a漢b");
    assert_eq!(t.screen.cell_at(2, 0).unwrap().0.ch, CONT);
    assert_eq!(t.screen.cursor(), (4, 0));
    assert_eq!(t.screen.row_text(0), "a漢b");
    // overwriting the right half blanks the left half
    feed(&mut t, "\x1b[1;3Hx");
    assert_eq!(t.screen.row_text(0), "a xb");
}

#[test]
fn wide_char_wraps_when_it_does_not_fit() {
    let mut t = term(4, 3);
    feed(&mut t, "abc漢");
    assert_eq!(t.screen.row_text(0), "abc");
    assert_eq!(t.screen.row_text(1), "漢");
}

#[test]
fn combining_marks_attach_to_previous_cell() {
    let mut t = term(8, 2);
    feed(&mut t, "e\u{301}x");
    let ch = t.screen.cell_at(0, 0).unwrap().0.ch;
    assert_ne!(ch & CLUSTER_BIT, 0);
    assert_eq!(t.screen.row_text(0), "e\u{301}x");
    assert_eq!(t.screen.cursor(), (2, 0));
}

#[test]
fn zwj_sequence_joins_only_with_mode_2027() {
    let family = "👨\u{200D}👩";
    let mut t = term(10, 2);
    feed(&mut t, family);
    assert_eq!(t.screen.cursor().0, 4, "without 2027 the second emoji gets its own cells");
    let mut t = term(10, 2);
    feed(&mut t, "\x1b[?2027h");
    feed(&mut t, family);
    assert_eq!(t.screen.cursor().0, 2, "with 2027 the sequence is one wide cluster");
}

#[test]
fn utf8_split_across_feeds_and_invalid_bytes() {
    let mut t = term(10, 2);
    let bytes = "я漢".as_bytes();
    t.feed(&bytes[..1]);
    t.feed(&bytes[1..3]);
    t.feed(&bytes[3..]);
    assert_eq!(t.screen.row_text(0), "я漢");
    t.feed(&[b'a', 0xFF, b'b', 0xC3, b'c']);
    let r = t.screen.row_text(0);
    assert!(r.ends_with("a\u{FFFD}b\u{FFFD}c"), "got {:?}", r);
}

#[test]
fn alt_screen_saves_and_restores() {
    let mut t = term(10, 3);
    feed(&mut t, "main\x1b[?1049h");
    assert!(t.screen.is_alt());
    assert!(rows(&t).iter().all(|r| r.is_empty()));
    feed(&mut t, "vim");
    feed(&mut t, "\x1b[?1049l");
    assert!(!t.screen.is_alt());
    assert_eq!(t.screen.row_text(0), "main");
    assert_eq!(t.screen.cursor(), (4, 0));
}

#[test]
fn queries_produce_responses() {
    let mut t = term(80, 24);
    feed(&mut t, "\x1b[c\x1b[5n\x1b[3;7H\x1b[6n\x1b[?2026$p\x1b[?2004$p");
    let r = String::from_utf8(t.take_responses()).unwrap();
    assert!(r.contains("\x1b[?62;22c"));
    assert!(r.contains("\x1b[0n"));
    assert!(r.contains("\x1b[3;7R"));
    assert!(r.contains("\x1b[?2026;2$y"));
    assert!(r.contains("\x1b[?2004;2$y"));
}

#[test]
fn osc_title_link_clipboard_both_terminators() {
    let mut t = term(20, 2);
    feed(&mut t, "\x1b]0;hello\x07\x1b]2;world\x1b\\");
    feed(&mut t, "\x1b]8;;https://x.test\x1b\\link\x1b]8;;\x1b\\ plain");
    feed(&mut t, "\x1b]52;c;aGk=\x07\x1b]52;c;?\x07");
    let ev = t.screen.take_events();
    assert_eq!(ev[0], Event::Title("hello".into()));
    assert_eq!(ev[1], Event::Title("world".into()));
    assert!(ev.contains(&Event::Clipboard("aGk=".into())));
    assert_eq!(ev.iter().filter(|e| matches!(e, Event::Clipboard(_))).count(), 1, "queries are ignored");
    let (_, s) = t.screen.cell_at(0, 0).unwrap();
    assert_ne!(s.link, 0);
    assert_eq!(t.screen.link_uri(s.link as usize), "https://x.test");
    let (_, s2) = t.screen.cell_at(6, 0).unwrap();
    assert_eq!(s2.link, 0);
}

#[test]
fn dec_line_drawing() {
    let mut t = term(10, 2);
    feed(&mut t, "\x1b(0lqk\x1b(Bq");
    assert_eq!(t.screen.row_text(0), "┌─┐q");
}

#[test]
fn tabs_and_backspace() {
    let mut t = term(20, 2);
    feed(&mut t, "a\tb\x08\x08c");
    assert_eq!(t.screen.row_text(0), "a      cb");
}

#[test]
fn rep_repeats_last_char() {
    let mut t = term(10, 2);
    feed(&mut t, "x\x1b[4b");
    assert_eq!(t.screen.row_text(0), "xxxxx");
}

#[test]
fn insert_delete_erase_chars() {
    let mut t = term(10, 2);
    feed(&mut t, "abcdef\x1b[1;3H\x1b[2@");
    assert_eq!(t.screen.row_text(0), "ab  cdef");
    feed(&mut t, "\x1b[3P");
    assert_eq!(t.screen.row_text(0), "abdef");
    feed(&mut t, "\x1b[1;1H\x1b[2X");
    assert_eq!(t.screen.row_text(0), "  def");
}

#[test]
fn resize_keeps_content_and_cursor_valid() {
    let mut t = term(10, 5);
    for i in 0..8 {
        feed(&mut t, &format!("row{}\r\n", i));
    }
    t.resize(6, 3);
    assert_eq!((t.screen.cols(), t.screen.rows()), (6, 3));
    let (cx, cy) = t.screen.cursor();
    assert!(cx < 6 && cy < 3);
    t.resize(12, 8);
    let (cx, cy) = t.screen.cursor();
    assert!(cx < 12 && cy < 8);
    feed(&mut t, "ok");
}

#[test]
fn scroll_view_into_history_and_snapshot() {
    let mut t = term(8, 3);
    for i in 0..10 {
        feed(&mut t, &format!("L{}\r\n", i));
    }
    assert!(t.screen.scroll_view(2));
    let snap = t.snapshot_words().to_vec();
    assert_eq!(snap[0], 1);
    assert_eq!((snap[1], snap[2]), (8, 3));
    assert_eq!(snap[7], 2, "view offset reported");
    assert_eq!(snap[5] & 1, 0, "cursor hidden while scrolled back");
    let cells = 16 + 3;
    let first = char::from_u32(snap[cells]).unwrap();
    assert_eq!(first, 'L');
    t.screen.scroll_to_bottom();
    let snap = t.snapshot_words().to_vec();
    assert_eq!(snap[7], 0);
}

#[test]
fn synchronized_output_flag() {
    let mut t = term(8, 3);
    feed(&mut t, "\x1b[?2026h");
    assert!(t.screen.sync_active());
    let snap = t.snapshot_words().to_vec();
    assert_ne!(snap[5] & 16, 0);
    feed(&mut t, "\x1b[?2026l");
    assert!(!t.screen.sync_active());
}

#[test]
fn key_encoding() {
    let mut t = term(10, 3);
    assert_eq!(t.key_bytes(K_UP, 0, 0), b"\x1b[A");
    feed(&mut t, "\x1b[?1h");
    assert_eq!(t.key_bytes(K_UP, 0, 0), b"\x1bOA");
    assert_eq!(t.key_bytes(K_UP, 0, MOD_CTRL), b"\x1b[1;5A");
    assert_eq!(t.key_bytes(K_CHAR, 'c' as u32, MOD_CTRL), vec![3]);
    assert_eq!(t.key_bytes(K_CHAR, 'x' as u32, MOD_ALT), b"\x1bx");
    assert_eq!(t.key_bytes(K_CHAR, 'я' as u32, 0), "я".as_bytes());
    assert_eq!(t.key_bytes(K_ENTER, 0, 0), b"\r");
    assert_eq!(t.key_bytes(K_BACKSPACE, 0, 0), vec![0x7f]);
    assert_eq!(t.key_bytes(K_TAB, 0, MOD_SHIFT), b"\x1b[Z");
    assert_eq!(t.key_bytes(K_F1, 0, 0), b"\x1bOP");
    assert_eq!(t.key_bytes(K_F1 + 4, 0, 0), b"\x1b[15~");
    assert_eq!(t.key_bytes(K_F1 + 11, 0, MOD_SHIFT), b"\x1b[24;2~");
    assert_eq!(t.key_bytes(K_PGUP, 0, 0), b"\x1b[5~");
    assert_eq!(t.key_bytes(K_DEL, 0, 0), b"\x1b[3~");
}

#[test]
fn mouse_encoding() {
    let mut t = term(100, 30);
    assert!(t.mouse_bytes(0, MOUSE_PRESS, 1, 1, 0).is_none(), "off by default");
    feed(&mut t, "\x1b[?1000h\x1b[?1006h");
    assert_eq!(t.mouse_bytes(0, MOUSE_PRESS, 9, 4, 0).unwrap(), b"\x1b[<0;10;5M");
    assert_eq!(t.mouse_bytes(0, MOUSE_RELEASE, 9, 4, 0).unwrap(), b"\x1b[<0;10;5m");
    assert_eq!(t.mouse_bytes(64, MOUSE_PRESS, 0, 0, MOD_CTRL).unwrap(), b"\x1b[<80;1;1M");
    assert!(t.mouse_bytes(3, MOUSE_MOVE, 0, 0, 0).is_none(), "no motion in 1000");
    feed(&mut t, "\x1b[?1003h");
    assert!(t.mouse_bytes(3, MOUSE_MOVE, 2, 2, 0).is_some());
    feed(&mut t, "\x1b[?1006l");
    assert_eq!(t.mouse_bytes(0, MOUSE_PRESS, 0, 0, 0).unwrap(), vec![0x1b, b'[', b'M', 32, 33, 33]);
}

#[test]
fn paste_encoding() {
    let mut t = term(10, 3);
    assert_eq!(t.paste_bytes("a\nb"), b"a\rb");
    feed(&mut t, "\x1b[?2004h");
    assert_eq!(t.paste_bytes("x\x1b[201~y"), b"\x1b[200~xy\x1b[201~");
}

#[test]
fn soak_random_bytes_never_panics_and_keeps_invariants() {
    // Deterministic LCG; biased towards escape-sequence building blocks.
    let mut seed: u64 = 0x1234_5678_9abc_def0;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        (seed >> 33) as u32
    };
    let alphabet: Vec<u8> = b"\x1b[]();:?0123456789;HJKmrhlABCDPMLSTX@\x07\x08\x09\n\r \xe6\xbc\xa2\xff\xc3\x80".to_vec();
    let mut t = term(23, 9);
    for round in 0..300 {
        let mut chunk = Vec::new();
        for _ in 0..(next() % 400) {
            if next() % 4 == 0 {
                chunk.push((next() & 0xff) as u8);
            } else {
                chunk.push(alphabet[(next() as usize) % alphabet.len()]);
            }
        }
        t.feed(&chunk);
        if round % 50 == 0 {
            t.resize(5 + (next() % 60) as usize, 2 + (next() % 30) as usize);
        }
        let (cx, cy) = t.screen.cursor();
        assert!(cx < t.screen.cols() && cy < t.screen.rows());
        let _ = t.snapshot_words().len();
        let _ = t.take_responses();
        let _ = t.screen.take_events();
    }
}

#[test]
fn style_table_gc_keeps_cells_correct() {
    let mut t = Terminal::new(80, 24, 1 << 16);
    // Create many unique truecolor styles to trigger garbage collection.
    for i in 0..60_000u32 {
        feed(&mut t, &format!("\x1b[38;2;{};{};{}mx", i % 256, (i / 256) % 256, (i / 65536) % 256));
        if i % 70 == 0 {
            feed(&mut t, "\r\n");
        }
    }
    feed(&mut t, "\x1b[0m\x1b[1;1H\x1b[38;2;7;8;9mZ");
    let (c, s) = t.screen.cell_at(0, 0).unwrap();
    assert_eq!(char::from_u32(c.ch), Some('Z'));
    assert_eq!(s.fg, Color::rgb(7, 8, 9));
}

#[test]
fn selection_text_linear_block_and_wrapped() {
    let mut t = term(10, 5);
    // Rows: "hello worl" (soft-wrapped) / "d" / "second" / "third"
    feed(&mut t, "hello world\r\nsecond   \r\nthird");
    assert_eq!(t.screen.selection_text((0, 0), (0, 1), false), "hello world");
    assert_eq!(t.screen.selection_text((6, 0), (2, 3), false), "world\nsecond\nthi");
    assert_eq!(
        t.screen.selection_text((2, 3), (6, 0), false),
        t.screen.selection_text((6, 0), (2, 3), false),
        "order of the endpoints does not matter"
    );
    assert_eq!(t.screen.selection_text((1, 0), (3, 3), true), "ell\n\neco\nhir");
}

#[test]
fn selection_text_trims_only_at_line_end_and_handles_wide() {
    let mut t = term(12, 3);
    feed(&mut t, "ab   \r\n漢字x");
    assert_eq!(t.screen.selection_text((0, 0), (11, 0), false), "ab");
    assert_eq!(t.screen.selection_text((0, 0), (3, 0), false), "ab  ");
    // starting on the right half of 漢 (col 1) still yields the whole character
    assert_eq!(t.screen.selection_text((1, 1), (3, 1), false), "漢字");
    assert_eq!(t.screen.selection_text((1, 1), (4, 1), false), "漢字x");
}

#[test]
fn word_and_line_bounds() {
    let mut t = term(40, 4);
    feed(&mut t, "run https://x.test/a?b=1 now (ok)");
    assert_eq!(t.screen.word_bounds(6, 0), (4, 23));
    assert_eq!(t.screen.word_bounds(0, 0), (0, 2));
    assert_eq!(t.screen.word_bounds(3, 0), (3, 3), "space run");
    assert_eq!(t.screen.word_bounds(29, 0), (29, 29), "single delimiter");
    let mut t = term(10, 4);
    feed(&mut t, "aaaaaaaaaabbbbbbbbbbcc\r\nnext");
    assert_eq!(t.screen.line_bounds(1), (0, 2));
    assert_eq!(t.screen.line_bounds(3), (3, 3));
    assert_eq!(t.screen.line_bounds(0), (0, 2));
}

#[test]
fn selection_follows_scrolled_view() {
    let mut t = term(8, 3);
    for i in 0..10 {
        feed(&mut t, &format!("L{}\r\n", i));
    }
    assert!(t.screen.scroll_view(3));
    let first = t.screen.selection_text((0, 0), (7, 0), false);
    assert!(first.starts_with('L') && first.len() == 2, "got {:?}", first);
    t.screen.scroll_to_bottom();
    let bottom = t.screen.selection_text((0, 0), (7, 0), false);
    assert_ne!(first, bottom);
}

#[test]
fn private_osc_7701_carries_commands_to_the_host() {
    let mut t = term(20, 2);
    feed(&mut t, "\x1b]7701;setup-storage\x07\x1b]7701;open-url;https://example.org/a?b=1\x1b\\\x1b]7701;\x07");
    let ev = t.screen.take_events();
    assert_eq!(ev, vec![Event::Command("setup-storage".into()), Event::Command("open-url;https://example.org/a?b=1".into())], "empty commands are dropped");
    feed(&mut t, "\x1b]7701;a\x01b\x07");
    assert_eq!(t.screen.take_events(), vec![Event::Command("ab".into())], "control characters are stripped");
}

#[test]
fn search_reports_cells_for_ascii_and_wide_text() {
    let mut t = term(20, 4);
    feed(&mut t, "alpha ERROR beta\r\n");
    assert_eq!(t.screen.search("error", 10), vec![(0, 6, 5)]);
    feed(&mut t, "日本 ERROR");
    assert_eq!(t.screen.search("ERROR", 10), vec![(0, 6, 5), (1, 5, 5)], "wide characters take two cells");
}

#[test]
fn search_reaches_scrollback_lines() {
    let mut t = term(12, 3);
    for i in 0..6 {
        feed(&mut t, &format!("line {i} ERROR\r\n"));
    }
    let hits = t.screen.search("error", 100);
    assert_eq!(hits.len(), 6);
    assert!(hits[0].0 < t.screen.scrollback_len(), "oldest hit lives in scrollback");
    assert_eq!((hits[0].1, hits[0].2), (7, 5));
}

#[test]
fn scroll_to_line_maps_absolute_lines_to_viewport_rows() {
    let mut t = term(10, 3);
    for i in 0..6 {
        feed(&mut t, &format!("line{i}\r\n"));
    }
    let sb = t.screen.scrollback_len();
    assert!(sb >= 4);
    assert_eq!(t.screen.scroll_to_line(sb - 3), 0);
    assert_eq!(t.screen.scroll_to_line(sb), 0);
    assert_eq!(t.screen.scroll_to_line(sb + 2), 2);
    t.screen.scroll_to_bottom();
    assert_eq!(t.screen.scroll_to_line(0), 0);
}

#[test]
fn osc_133_marks_and_exit_status_become_events() {
    let mut t = term(20, 4);
    feed(&mut t, "\x1b]133;A\x07\x1b]133;C\x07out\x1b]133;D;7\x07");
    assert_eq!(
        t.screen.take_events(),
        vec![Event::Prompt(b'A'), Event::Prompt(b'C'), Event::CommandDone(7)]
    );
}
