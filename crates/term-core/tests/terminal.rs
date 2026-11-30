use term_core::*;

fn line(term: &Terminal, row: usize) -> String {
    term.screen()[row].text()
}

#[test]
fn prints_plain_text() {
    let mut term = Terminal::new(4, 20);
    term.feed(b"hello");
    assert_eq!(line(&term, 0), "hello");
    assert_eq!(term.cursor().col, 5);
}

#[test]
fn newline_and_carriage_return() {
    let mut term = Terminal::new(4, 20);
    term.feed(b"one\r\ntwo");
    assert_eq!(line(&term, 0), "one");
    assert_eq!(line(&term, 1), "two");
}

#[test]
fn wraps_at_last_column() {
    let mut term = Terminal::new(3, 5);
    term.feed(b"abcdefg");
    assert_eq!(line(&term, 0), "abcde");
    assert_eq!(line(&term, 1), "fg");
}

#[test]
fn scrolling_pushes_into_scrollback() {
    let mut term = Terminal::new(3, 10);
    term.feed(b"a\r\nb\r\nc\r\nd");
    assert_eq!(line(&term, 0), "b");
    assert_eq!(line(&term, 2), "d");
    assert_eq!(term.scrollback_len(), 1);
}

#[test]
fn sgr_colours_and_attributes() {
    let mut term = Terminal::new(3, 20);
    term.feed(b"\x1b[1;31mred\x1b[0m flat");
    let cell = term.screen()[0].cells[0];
    assert_eq!(cell.ch, 'r');
    assert_eq!(cell.attrs & ATTR_BOLD, ATTR_BOLD);
    assert_eq!(cell.fg, Color::Indexed(1).packed());
    let plain = term.screen()[0].cells[4];
    assert_eq!(plain.fg, DEFAULT);
    assert_eq!(plain.attrs, 0);
}

#[test]
fn sgr_256_and_true_colour() {
    let mut term = Terminal::new(2, 10);
    term.feed(b"\x1b[38;5;196mA\x1b[48;2;10;20;30mB");
    let a = term.screen()[0].cells[0];
    assert_eq!(a.fg, Color::Indexed(196).packed());
    let b = term.screen()[0].cells[1];
    assert_eq!(b.bg, Color::Rgb(10, 20, 30).packed());
}

#[test]
fn cursor_moves_and_erases() {
    let mut term = Terminal::new(4, 10);
    term.feed(b"abcdef");
    term.feed(b"\x1b[1;3H");
    term.feed(b"\x1b[K");
    assert_eq!(line(&term, 0), "ab");
    term.feed(b"\x1b[2J");
    assert_eq!(line(&term, 0), "");
}

#[test]
fn clear_below_cursor_keeps_previous_lines() {
    let mut term = Terminal::new(4, 10);
    term.feed(b"top\r\nmid\r\nbot");
    term.feed(b"\x1b[2;2H\x1b[J");
    assert_eq!(line(&term, 0), "top");
    assert_eq!(line(&term, 1), "m");
    assert_eq!(line(&term, 2), "");
}

#[test]
fn alternate_screen_round_trip() {
    let mut term = Terminal::new(3, 10);
    term.feed(b"main");
    term.feed(b"\x1b[?1049h");
    assert!(term.alt_screen());
    assert_eq!(line(&term, 0), "");
    term.feed(b"alt");
    assert_eq!(line(&term, 0), "alt");
    term.feed(b"\x1b[?1049l");
    assert!(!term.alt_screen());
    assert_eq!(line(&term, 0), "main");
    assert_eq!(term.scrollback_len(), 0);
}

#[test]
fn scroll_region_keeps_outside_lines() {
    let mut term = Terminal::new(5, 10);
    term.feed(b"0\r\n1\r\n2\r\n3\r\n4");
    term.feed(b"\x1b[2;4r");
    term.feed(b"\x1b[4;1H\n");
    assert_eq!(line(&term, 0), "0");
    assert_eq!(line(&term, 1), "2");
    assert_eq!(line(&term, 2), "3");
    assert_eq!(line(&term, 3), "");
    assert_eq!(line(&term, 4), "4");
}

#[test]
fn resize_keeps_text() {
    let mut term = Terminal::new(3, 10);
    term.feed(b"keep\r\nme");
    term.resize(5, 12);
    assert_eq!(line(&term, 0), "keep");
    assert_eq!(line(&term, 1), "me");
    assert_eq!(term.screen().len(), 5);
    assert_eq!(term.screen()[0].cells.len(), 12);
}

#[test]
fn cyrillic_input_is_decoded() {
    let mut term = Terminal::new(2, 20);
    term.feed("привет".as_bytes());
    assert_eq!(line(&term, 0), "привет");
}

#[test]
fn device_status_report_answers() {
    let mut term = Terminal::new(4, 20);
    term.feed(b"ab\x1b[6n");
    assert_eq!(term.take_replies(), b"\x1b[1;3R".to_vec());
    term.feed(b"\x1b[5n");
    assert_eq!(term.take_replies(), b"\x1b[0n".to_vec());
}

#[test]
fn osc_sets_title() {
    let mut term = Terminal::new(2, 10);
    term.feed(b"\x1b]0;debian\x07");
    assert_eq!(term.title(), "debian");
    term.feed(b"\x1b]2;second\x1b\\");
    assert_eq!(term.title(), "second");
}

#[test]
fn charset_designator_is_not_printed() {
    let mut term = Terminal::new(2, 10);
    term.feed(b"\x1b(Bok");
    assert_eq!(line(&term, 0), "ok");
}

#[test]
fn tabs_advance_to_stop() {
    let mut term = Terminal::new(2, 20);
    term.feed(b"a\tb");
    assert_eq!(term.screen()[0].cells[0].ch, 'a');
    assert_eq!(term.screen()[0].cells[8].ch, 'b');
}

#[test]
fn erase_and_insert_characters() {
    let mut term = Terminal::new(2, 10);
    term.feed(b"abcdef");
    term.feed(b"\x1b[1;2H\x1b[2P");
    assert_eq!(line(&term, 0), "adef");
    term.feed(b"\x1b[1;2H\x1b[2@");
    assert_eq!(line(&term, 0), "a  def");
}

#[test]
fn encoded_frame_has_expected_size() {
    let mut term = Terminal::new(3, 5);
    term.feed(b"hi");
    let mut out = Vec::new();
    term.encode_viewport(0, &mut out);
    assert_eq!(out.len(), 9 + 3 * 5 * 13);
    let rows = u16::from_le_bytes([out[0], out[1]]) as usize;
    let cols = u16::from_le_bytes([out[2], out[3]]) as usize;
    assert_eq!((rows, cols), (3, 5));
    let first = u32::from_le_bytes([out[9], out[10], out[11], out[12]]);
    assert_eq!(char::from_u32(first), Some('h'));
}

#[test]
fn history_encode_includes_scrollback() {
    let mut term = Terminal::new(2, 10);
    term.feed(b"one\r\ntwo\r\nthree");
    let mut out = Vec::new();
    term.encode_with_history(&mut out);
    let rows = u16::from_le_bytes([out[0], out[1]]) as usize;
    assert_eq!(rows, 3);
}

#[test]
fn bell_is_counted() {
    let mut term = Terminal::new(2, 10);
    term.feed(b"a\x07\x07");
    assert_eq!(term.bell_count(), 2);
}

#[test]
fn reset_clears_everything() {
    let mut term = Terminal::new(3, 10);
    term.feed(b"junk\x1b[1;31m\x1bcmore");
    assert_eq!(line(&term, 0), "more");
    assert_eq!(term.screen()[0].cells[4].fg, DEFAULT);
}
