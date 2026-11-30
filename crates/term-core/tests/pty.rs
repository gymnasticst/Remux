use term_core::pty::Pty;
use term_core::Terminal;

fn run(cmd: &str, cols: u16, rows: u16) -> (Terminal, i32) {
    let args = vec!["/bin/sh".to_string(), "-c".to_string(), cmd.to_string()];
    let env = vec!["TERM=xterm-256color".to_string(), "PATH=/usr/bin:/bin".to_string()];
    let pty = Pty::spawn("/bin/sh", &args, &env, "/", cols, rows).expect("spawn");
    let mut t = Terminal::new(cols as usize, rows as usize, 1 << 20);
    let mut buf = [0u8; 4096];
    loop {
        match pty.read(&mut buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                t.feed(&buf[..n]);
                let resp = t.take_responses();
                if !resp.is_empty() {
                    let _ = pty.write_all(&resp);
                }
            }
        }
    }
    let code = pty.wait();
    (t, code)
}

#[test]
fn echo_and_exit_code() {
    let (t, code) = run("echo hi; exit 3", 40, 10);
    assert_eq!(code, 3);
    assert_eq!(t.screen.row_text(0), "hi");
}

#[test]
fn window_size_is_applied() {
    let (t, code) = run("stty size", 53, 17);
    assert_eq!(code, 0);
    assert_eq!(t.screen.row_text(0), "17 53");
}

#[test]
fn colors_and_utf8_through_a_real_pty() {
    let (t, _) = run("printf '\\033[31mred\\033[0m \\321\\217\\n'", 40, 5);
    assert_eq!(t.screen.row_text(0), "red я");
}

#[test]
fn input_roundtrip_and_resize() {
    let args = vec!["/bin/sh".to_string()];
    let env = vec!["PATH=/usr/bin:/bin".to_string(), "PS1=$ ".to_string()];
    let pty = Pty::spawn("/bin/sh", &args, &env, "/", 30, 10).unwrap();
    pty.write_all(b"echo $((6*7))\r").unwrap();
    pty.resize(44, 12);
    pty.write_all(b"stty size; exit\r").unwrap();
    let mut t = Terminal::new(30, 10, 1 << 16);
    let mut buf = [0u8; 4096];
    while let Ok(n) = pty.read(&mut buf) {
        if n == 0 {
            break;
        }
        t.feed(&buf[..n]);
    }
    let all: Vec<String> = (0..10).map(|y| t.screen.row_text(y)).collect();
    let joined = all.join("\n");
    assert!(joined.contains("42"), "{}", joined);
    assert!(joined.contains("12 44"), "{}", joined);
    pty.wait();
}

#[test]
fn throughput_smoke() {
    let start = std::time::Instant::now();
    let (t, code) = run("yes 'the quick brown fox jumps over the lazy dog 0123456789' | head -c 20000000", 120, 40);
    let secs = start.elapsed().as_secs_f64();
    assert_eq!(code, 0);
    assert!(t.screen.scrollback_len() > 0);
    eprintln!("20 MB through PTY + parser in {:.2}s ({:.0} MB/s, debug build)", secs, 20.0 / secs);
}
