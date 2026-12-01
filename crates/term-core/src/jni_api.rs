//! JNI bindings for `io.rustterm.terminal.Native`.
//!
//! Design: no callbacks into the JVM. The Kotlin side runs one reader thread per session that
//! calls `nativePump` (blocking read -> parse -> answer terminal queries); the UI thread pulls
//! a snapshot into a direct ByteBuffer whenever it wants to draw.

use crate::pty::Pty;
use crate::screen::Event;
use crate::Terminal;
use jni::objects::{JByteArray, JByteBuffer, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jintArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, MutexGuard};

struct Session {
    term: Mutex<Terminal>,
    pty: Pty,
}

impl Session {
    fn lock(&self) -> MutexGuard<'_, Terminal> {
        self.term.lock().unwrap_or_else(|e| e.into_inner())
    }
}

fn guard<T>(default: T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

/// # Safety
/// `h` must be 0 or a pointer returned by `nativeOpen` that has not been freed.
unsafe fn sess<'a>(h: jlong) -> Option<&'a Session> {
    if h == 0 {
        None
    } else {
        Some(&*(h as *const Session))
    }
}

fn string_array(env: &mut JNIEnv, arr: &JObjectArray) -> Vec<String> {
    let n = env.get_array_length(arr).unwrap_or(0);
    let mut out = Vec::with_capacity(n as usize);
    for i in 0..n {
        if let Ok(o) = env.get_object_array_element(arr, i) {
            let js = JString::from(o);
            let text: Option<String> = env.get_string(&js).ok().map(|s| s.into());
            if let Some(text) = text {
                out.push(text);
            }
        }
    }
    out
}

fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeOpen<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    cmd: JString<'l>,
    args: JObjectArray<'l>,
    envs: JObjectArray<'l>,
    cwd: JString<'l>,
    cols: jint,
    rows: jint,
    scrollback_bytes: jint,
) -> jlong {
    let cmd: String = match env.get_string(&cmd) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    let cwd: String = env.get_string(&cwd).map(|s| s.into()).unwrap_or_default();
    let args = string_array(&mut env, &args);
    let envs = string_array(&mut env, &envs);
    guard(0, || {
        let (c, r) = (cols.clamp(1, 1000) as u16, rows.clamp(1, 1000) as u16);
        match Pty::spawn(&cmd, &args, &envs, &cwd, c, r) {
            Ok(pty) => {
                let term = Terminal::new(c as usize, r as usize, scrollback_bytes.max(0) as usize);
                Box::into_raw(Box::new(Session { term: Mutex::new(term), pty })) as jlong
            }
            Err(_) => 0,
        }
    })
}

/// Blocking: read child output, parse it, answer terminal queries. Returns bytes read, or -1 at end of session.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativePump<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) -> jint {
    guard(-1, || {
        let Some(s) = (unsafe { sess(h) }) else { return -1 };
        let mut buf = [0u8; 32768];
        match s.pty.read(&mut buf) {
            Ok(0) | Err(_) => -1,
            Ok(n) => {
                let resp = {
                    let mut t = s.lock();
                    t.feed(&buf[..n]);
                    t.take_responses()
                };
                if !resp.is_empty() {
                    let _ = s.pty.write_all(&resp);
                }
                n as jint
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeWrite<'l>(env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, data: JByteArray<'l>) {
    let Ok(bytes) = env.convert_byte_array(&data) else { return };
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            let _ = s.pty.write_all(&bytes);
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeResize<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, cols: jint, rows: jint) {
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            let (c, r) = (cols.clamp(1, 1000), rows.clamp(1, 1000));
            s.lock().resize(c as usize, r as usize);
            s.pty.resize(c as u16, r as u16);
        }
    })
}

/// Copies the viewport into `buf` (native byte order u32 words, see `Screen::snapshot`).
/// Returns the number of bytes required; nothing is written when the buffer is too small.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeSnapshot<'l>(
    env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    buf: JByteBuffer<'l>,
) -> jint {
    let (Ok(addr), Ok(cap)) = (env.get_direct_buffer_address(&buf), env.get_direct_buffer_capacity(&buf)) else {
        return -1;
    };
    guard(-1, || {
        let Some(s) = (unsafe { sess(h) }) else { return -1 };
        let mut t = s.lock();
        let need = t.screen.snapshot_len() * 4;
        if cap < need {
            return need as jint;
        }
        let words = t.snapshot_words();
        unsafe {
            std::ptr::copy_nonoverlapping(words.as_ptr() as *const u8, addr, need);
        }
        need as jint
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeScroll<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, delta: jint) -> jboolean {
    guard(JNI_FALSE, || match unsafe { sess(h) } {
        Some(s) if s.lock().screen.scroll_view(delta as isize) => JNI_TRUE,
        _ => JNI_FALSE,
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeScrollBottom<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) {
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            s.lock().screen.scroll_to_bottom();
        }
    })
}

/// Case-insensitive search over scrollback and the grid. Hits are encoded as
/// `line:col:len;line:col:len;…` (absolute line, first cell, cell count).
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeSearch<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    query: JString<'l>,
) -> jstring {
    let Ok(query) = env.get_string(&query) else { return std::ptr::null_mut() };
    let query: String = query.into();
    guard(std::ptr::null_mut(), || {
        let Some(s) = (unsafe { sess(h) }) else { return jstr(&mut env, "") };
        let hits = s.lock().screen.search(&query, 500);
        let mut out = String::new();
        for (i, (line, col, len)) in hits.iter().enumerate() {
            if i > 0 {
                out.push(';');
            }
            out.push_str(&format!("{line}:{col}:{len}"));
        }
        jstr(&mut env, &out)
    })
}

/// Scrolls so the absolute `line` is at the top of the viewport; returns its row.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeScrollTo<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    line: jint,
) -> jint {
    guard(-1, || {
        let Some(s) = (unsafe { sess(h) }) else { return -1 };
        s.lock().screen.scroll_to_line(line.max(0) as usize) as jint
    })
}

/// Number of lines kept in scrollback; the viewport offset is `len - line`.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeScrollbackLen<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
) -> jint {
    guard(0, || {
        let Some(s) = (unsafe { sess(h) }) else { return 0 };
        s.lock().screen.scrollback_len() as jint
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeKey<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    k: jint,
    ch: jint,
    mods: jint,
) {
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            let bytes = {
                let mut t = s.lock();
                t.screen.scroll_to_bottom();
                t.key_bytes(k, ch as u32, mods)
            };
            if !bytes.is_empty() {
                let _ = s.pty.write_all(&bytes);
            }
        }
    })
}

/// Returns true if the event was reported to the application (mouse tracking is on).
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeMouse<'l>(
    _env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    button: jint,
    action: jint,
    x: jint,
    y: jint,
    mods: jint,
) -> jboolean {
    guard(JNI_FALSE, || {
        let Some(s) = (unsafe { sess(h) }) else { return JNI_FALSE };
        let bytes = s.lock().mouse_bytes(button, action, x.max(0) as usize, y.max(0) as usize, mods);
        match bytes {
            Some(b) => {
                let _ = s.pty.write_all(&b);
                JNI_TRUE
            }
            None => JNI_FALSE,
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativePaste<'l>(mut env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, text: JString<'l>) {
    let Ok(text) = env.get_string(&text) else { return };
    let text: String = text.into();
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            let bytes = {
                let mut t = s.lock();
                t.screen.scroll_to_bottom();
                t.paste_bytes(&text)
            };
            let _ = s.pty.write_all(&bytes);
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeFocus<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, focused: jboolean) {
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            let b = s.lock().focus_bytes(focused != JNI_FALSE);
            if let Some(b) = b {
                let _ = s.pty.write_all(&b);
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeSyncActive<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) -> jboolean {
    guard(JNI_FALSE, || match unsafe { sess(h) } {
        Some(s) if s.lock().screen.sync_active() => JNI_TRUE,
        _ => JNI_FALSE,
    })
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeCluster<'l>(mut env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, idx: jint) -> jstring {
    let text = guard(String::new(), || match unsafe { sess(h) } {
        Some(s) => s.lock().screen.cluster_text(idx.max(0) as usize).to_string(),
        None => String::new(),
    });
    jstr(&mut env, &text)
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeLink<'l>(mut env: JNIEnv<'l>, _this: JObject<'l>, h: jlong, id: jint) -> jstring {
    let text = guard(String::new(), || match unsafe { sess(h) } {
        Some(s) => s.lock().screen.link_uri(id.max(0) as usize).to_string(),
        None => String::new(),
    });
    jstr(&mut env, &text)
}


/// Text between two viewport cells (inclusive). `block` selects a rectangle.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeSelectionText<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    x0: jint,
    y0: jint,
    x1: jint,
    y1: jint,
    block: jboolean,
) -> jstring {
    let text = guard(String::new(), || match unsafe { sess(h) } {
        Some(s) => {
            let t = s.lock();
            let p = |v: jint| v.max(0) as usize;
            t.screen.selection_text((p(x0), p(y0)), (p(x1), p(y1)), block != JNI_FALSE)
        }
        None => String::new(),
    });
    jstr(&mut env, &text)
}

fn int_pair(env: &mut JNIEnv, a: i32, b: i32) -> jintArray {
    match env.new_int_array(2) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &[a, b]);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// `[firstCol, lastCol]` of the word under the cell.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeWordBounds<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    x: jint,
    y: jint,
) -> jintArray {
    let (a, b) = guard((x, x), || match unsafe { sess(h) } {
        Some(s) => {
            let (a, b) = s.lock().screen.word_bounds(x.max(0) as usize, y.max(0) as usize);
            (a as i32, b as i32)
        }
        None => (x, x),
    });
    int_pair(&mut env, a, b)
}

/// `[firstRow, lastRow]` of the logical (soft-wrapped) line containing the row.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeLineBounds<'l>(
    mut env: JNIEnv<'l>,
    _this: JObject<'l>,
    h: jlong,
    y: jint,
) -> jintArray {
    let (a, b) = guard((y, y), || match unsafe { sess(h) } {
        Some(s) => {
            let (a, b) = s.lock().screen.line_bounds(y.max(0) as usize);
            (a as i32, b as i32)
        }
        None => (y, y),
    });
    int_pair(&mut env, a, b)
}

/// Pending host events, one per record separated by U+001E, kind and payload separated by U+001F.
/// Kinds: T title, B bell, C clipboard (base64), D cwd (OSC 7 URI), P prompt mark, X app command (OSC 7701).
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeEvents<'l>(mut env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) -> jstring {
    let text = guard(String::new(), || match unsafe { sess(h) } {
        Some(s) => {
            let events = s.lock().screen.take_events();
            let mut out = String::new();
            for (i, e) in events.iter().enumerate() {
                if i > 0 {
                    out.push('\u{1e}');
                }
                match e {
                    Event::Title(t) => out.push_str(&format!("T\u{1f}{}", t)),
                    Event::Bell => out.push_str("B\u{1f}"),
                    Event::Clipboard(c) => out.push_str(&format!("C\u{1f}{}", c)),
                    Event::Cwd(c) => out.push_str(&format!("D\u{1f}{}", c)),
                    Event::Prompt(k) => out.push_str(&format!("P\u{1f}{}", *k as char)),
                    Event::CommandDone(code) => out.push_str(&format!("F\u{1f}{}", code)),
                    Event::Command(c) => out.push_str(&format!("X\u{1f}{}", c)),
                }
            }
            out
        }
        None => String::new(),
    });
    jstr(&mut env, &text)
}

/// Blocks until the child exits. Call once, after `nativePump` returned -1.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeWait<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) -> jint {
    guard(-1, || match unsafe { sess(h) } {
        Some(s) => s.pty.wait(),
        None => -1,
    })
}

/// Send SIGHUP to the child's process group (unblocks `nativePump`).
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeHangup<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) {
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            s.pty.signal(libc::SIGHUP);
            s.pty.signal(libc::SIGCONT);
        }
    })
}

/// Send SIGKILL to the child's process group.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeKill<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) {
    guard((), || {
        if let Some(s) = unsafe { sess(h) } {
            s.pty.signal(libc::SIGKILL);
        }
    })
}

/// Release the session. Only call after the reader thread has ended.
#[no_mangle]
pub extern "system" fn Java_io_rustterm_terminal_Native_nativeFree<'l>(_env: JNIEnv<'l>, _this: JObject<'l>, h: jlong) {
    guard((), || {
        if h != 0 {
            unsafe { drop(Box::from_raw(h as *mut Session)) };
        }
    })
}
