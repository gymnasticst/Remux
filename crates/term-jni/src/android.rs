//! JNI entry points: `io.rustterm.core.Native`.
//!
//! Every function takes the opaque handle returned by `create`; `destroy`
//! frees it. The handle is a `Box<Mutex<Engine>>` so the app may call from
//! several threads (the UI thread renders, a reader thread pumps).

use crate::Engine;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use std::sync::Mutex;

type Handle = *mut Mutex<Engine>;

unsafe fn engine<'a>(handle: jlong) -> Option<&'a Mutex<Engine>> {
    (handle as Handle).as_ref()
}

fn to_byte_array<'a>(env: &mut JNIEnv<'a>, bytes: &[u8]) -> JByteArray<'a> {
    env.byte_array_from_slice(bytes).unwrap_or(JByteArray::default())
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_create(
    _env: JNIEnv,
    _class: JClass,
    rows: jint,
    cols: jint,
) -> jlong {
    let engine = Mutex::new(Engine::new(rows.max(1) as u16, cols.max(1) as u16));
    Box::into_raw(Box::new(engine)) as jlong
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_start(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data_dir: JString,
    sdcard: JString,
    use_proot: jboolean,
) -> jint {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return -1;
    };
    let (Ok(dir), Ok(sd)) = (env.get_string(&data_dir), env.get_string(&sdcard)) else {
        return -1;
    };
    let dir: String = dir.into();
    let sd: String = sd.into();
    let setup = crate::ProotSetup {
        use_proot: use_proot != 0,
        sdcard: std::path::PathBuf::from(sd),
    };
    match engine.lock().unwrap().start(dir, setup) {
        Ok(()) => 0,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_mode(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    #[cfg(unix)]
    {
        match (unsafe { engine(handle) }) {
            Some(engine) => engine.lock().unwrap().launch_mode() as jint,
            None => -1,
        }
    }
    #[cfg(not(unix))]
    {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_setupStorage(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data_dir: JString,
    sdcard: JString,
) -> jint {
    if unsafe { engine(handle) }.is_none() {
        return -1;
    }
    let (Ok(dir), Ok(sd)) = (env.get_string(&data_dir), env.get_string(&sdcard)) else {
        return -1;
    };
    let dir: String = dir.into();
    let sd: String = sd.into();
    let rootfs = term_session::rootfs_path(std::path::Path::new(&dir));
    match Engine::setup_storage(&rootfs, std::path::Path::new(&sd)) {
        Ok(count) => count as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_write(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data: JByteArray,
) -> jint {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return -1;
    };
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return -1;
    };
    match engine.lock().unwrap().write(&bytes) {
        Ok(()) => bytes.len() as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_pump(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    timeout_ms: jint,
) -> jint {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return -1;
    };
    engine.lock().unwrap().pump(timeout_ms) as jint
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_resize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    rows: jint,
    cols: jint,
) -> jint {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return -1;
    };
    match engine.lock().unwrap().resize(rows.max(1) as u16, cols.max(1) as u16) {
        Ok(()) => 0,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_frame<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass,
    handle: jlong,
    scroll_back: jint,
) -> JByteArray<'a> {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return JByteArray::default();
    };
    let frame = engine.lock().unwrap().frame(scroll_back.max(0) as usize);
    to_byte_array(&mut env, &frame)
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_title<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass,
    handle: jlong,
) -> jni::sys::jstring {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return std::ptr::null_mut();
    };
    let title = engine.lock().unwrap().title();
    env.new_string(title).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_history(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return 0;
    };
    engine.lock().unwrap().history() as jint
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_exitCode(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    let Some(engine) = (unsafe { engine(handle) }) else {
        return -1;
    };
    engine.lock().unwrap().exit_code()
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_destroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(unsafe { Box::from_raw(handle as Handle) });
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_installRootfs(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data_dir: JString,
    archive: JString,
    sha256: JString,
) -> jint {
    if unsafe { engine(handle) }.is_none() {
        return -1;
    }
    let (Ok(dir), Ok(archive), Ok(sha)) = (
        env.get_string(&data_dir),
        env.get_string(&archive),
        env.get_string(&sha256),
    ) else {
        return -1;
    };
    let dir: String = dir.into();
    let archive: String = archive.into();
    let sha: String = sha.into();
    match Engine::install_rootfs(std::path::Path::new(&dir), std::path::Path::new(&archive), &sha) {
        Ok(count) => count as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_imageUrl<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass,
    abi: JString,
) -> jni::sys::jstring {
    let Ok(abi) = env.get_string(&abi) else {
        return std::ptr::null_mut();
    };
    let abi: String = abi.into();
    match Engine::image_url(&abi) {
        Some((url, sha)) => env
            .new_string(format!("{url}|{sha}"))
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_provision<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass,
    handle: jlong,
    data_dir: JString,
) -> jni::sys::jstring {
    if unsafe { engine(handle) }.is_none() {
        return std::ptr::null_mut();
    }
    let Ok(dir) = env.get_string(&data_dir) else {
        return std::ptr::null_mut();
    };
    let dir: String = dir.into();
    #[cfg(unix)]
    {
        match Engine::provision(std::path::Path::new(&dir)) {
            Ok(result) => env
                .new_string(format!("{}\n{}", result.exit_code, result.log_tail))
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(_) => std::ptr::null_mut(),
        }
    }
    #[cfg(not(unix))]
    {
        let _ = dir;
        std::ptr::null_mut()
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_installDeb(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    deb_path: JString,
    dest: JString,
) -> jint {
    if unsafe { engine(handle) }.is_none() {
        return -1;
    }
    let (Ok(deb_path), Ok(dest)) = (env.get_string(&deb_path), env.get_string(&dest)) else {
        return -1;
    };
    let deb_path: String = deb_path.into();
    let dest: String = dest.into();
    let Ok(bytes) = std::fs::read(&deb_path) else {
        return -1;
    };
    match Engine::install_deb(&bytes, std::path::Path::new(&dest)) {
        Ok(count) => count as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_rustterm_core_Native_isReady(
    mut env: JNIEnv,
    _class: JClass,
    _handle: jlong,
    data_dir: JString,
) -> jboolean {
    let Ok(dir) = env.get_string(&data_dir) else {
        return 0;
    };
    let dir: String = dir.into();
    u8::from(Engine::readiness(std::path::Path::new(&dir)).ready())
}

