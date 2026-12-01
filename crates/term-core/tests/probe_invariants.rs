use term_core::screen::{CLUSTER_BIT, CONT};
use term_core::width::char_width;
use term_core::Terminal;

fn first_char(t: &Terminal, ch: u32) -> Option<char> {
    if ch & CLUSTER_BIT != 0 {
        t.screen
            .cluster_text((ch & !CLUSTER_BIT) as usize)
            .chars()
            .next()
    } else {
        char::from_u32(ch)
    }
}

fn is_wide_lead(t: &Terminal, ch: u32) -> bool {
    if ch == CONT {
        return false;
    }
    first_char(t, ch).map(|c| char_width(c) == 2).unwrap_or(false)
}

fn check(t: &Terminal, tag: &str) {
    let (cols, rows) = (t.screen.cols(), t.screen.rows());
    for y in 0..rows {
        for x in 0..cols {
            let ch = t.screen.cell_at(x, y).unwrap().0.ch;
            if ch == CONT {
                assert!(
                    x > 0 && is_wide_lead(t, t.screen.cell_at(x - 1, y).unwrap().0.ch),
                    "{tag}: orphan continuation cell at ({x},{y})"
                );
            } else if is_wide_lead(t, ch) {
                assert!(
                    x + 1 < cols && t.screen.cell_at(x + 1, y).unwrap().0.ch == CONT,
                    "{tag}: wide character cut off at ({x},{y})"
                );
            }
        }
    }
    let (cx, cy) = t.screen.cursor();
    assert!(cx < cols && cy < rows, "{tag}: cursor {cx},{cy} outside {cols}x{rows}");
}

#[test]
fn grid_invariants_under_random_input() {
    let mut seed: u64 = 0x9e37_79b9_7f4a_7c15;
    let mut next = || {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        (seed >> 33) as u32
    };
    let seqs: Vec<&[u8]> = vec![
        b"\x1b[@", b"\x1b[2@", b"\x1b[P", b"\x1b[3P", b"\x1b[X", b"\x1b[3X",
        b"\x1b[K", b"\x1b[J", b"\x1b[2J", b"\x1b[4h", b"\x1b[4l", b"\x1b[?7h", b"\x1b[?7l",
        "\u{6f22}".as_bytes(), "\u{1f600}".as_bytes(), b"a", b"\r", b"\n", b"\t",
        b"\x1b[1;1H", b"\x1b[3;5H", b"\x1b[L", b"\x1b[M", b"\x1b[S", b"\x1b[T",
    ];
    for round in 0..200 {
        let mut t = Terminal::new(6 + (next() % 8) as usize, 2 + (next() % 5) as usize, 4096);
        for step in 0..80 {
            let pick = (next() as usize) % seqs.len();
            t.feed(seqs[pick]);
            check(&t, &format!("round {round} step {step} seq {pick}"));
            if next() % 17 == 0 {
                t.resize(3 + (next() % 10) as usize, 1 + (next() % 6) as usize);
                check(&t, &format!("round {round} step {step} resize"));
            }
        }
    }
}
