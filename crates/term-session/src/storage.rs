//! Shared-storage setup inside the Debian rootfs.
//!
//! `termux-setup-storage` binds the Android shared folders into `~/storage`;
//! this does the same: the directories are created and symlinked, and the
//! PRoot command line picks up the matching `-b` bind mounts.

use std::fs;
use std::io;
use std::path::Path;

/// Bind-mount declarations passed to PRoot: (android path, path inside Debian).
pub struct Bind {
    pub android: String,
    pub debian: String,
}

/// The standard Android shared directories, as `Environment.getExternalStorageDirectory()`.
pub fn default_binds(sdcard: &Path) -> Vec<Bind> {
    let sdcard = sdcard.to_string_lossy().into_owned();
    vec![
        Bind { android: sdcard.clone(), debian: "/sdcard".into() },
        Bind { android: format!("{sdcard}/DCIM"), debian: "/sdcard/DCIM".into() },
        Bind { android: format!("{sdcard}/Download"), debian: "/sdcard/Download".into() },
        Bind { android: format!("{sdcard}/Movies"), debian: "/sdcard/Movies".into() },
        Bind { android: format!("{sdcard}/Music"), debian: "/sdcard/Music".into() },
        Bind { android: format!("{sdcard}/Pictures"), debian: "/sdcard/Pictures".into() },
        Bind { android: format!("{sdcard}/Podcasts"), debian: "/sdcard/Podcasts".into() },
        Bind { android: format!("{sdcard}/Ringtones"), debian: "/sdcard/Ringtones".into() },
    ]
}

/// Creates the mount points inside the rootfs and symlinks them into
/// `/root/storage`, mirroring the layout Termux users expect.
pub fn setup(rootfs: &Path, sdcard: &Path) -> io::Result<usize> {
    let home = rootfs.join("root/storage");
    fs::create_dir_all(&home)?;
    let mut linked = 0;
    for bind in default_binds(sdcard) {
        // The bind target must exist for proot.
        let target = if bind.debian == "/sdcard" {
            rootfs.join("sdcard")
        } else {
            let sub = bind.debian.trim_start_matches("/sdcard/").to_string();
            let dir = rootfs.join("sdcard").join(&sub);
            fs::create_dir_all(&dir)?;
            dir
        };
        fs::create_dir_all(&target)?;

        // Flat link: `~/storage/Download -> /sdcard/Download`. Nested links
        // under a symlinked directory would leak `create_dir_all` calls
        // through the link, outside the rootfs.
        let file_name = bind.debian.rsplit('/').next().unwrap_or_default();
        let link = home.join(file_name);
        match fs::symlink_metadata(&link) {
            Ok(meta) if meta.file_type().is_symlink() => fs::remove_file(&link)?,
            Ok(_) => {}
            Err(_) => {}
        }
        #[cfg(unix)]
        std::os::unix::fs::symlink(&bind.debian, &link)?;
        linked += 1;
    }
    Ok(linked)
}

/// PRoot bind arguments for these mounts, appended to the command line.
pub fn bind_args(binds: &[Bind]) -> Vec<String> {
    let mut args = Vec::new();
    for bind in binds {
        args.push("-b".into());
        args.push(format!("{}:{}", bind.android, bind.debian));
    }
    args
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tempdir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "rustterm-{name}-{}-{}",
            std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn default_binds_cover_standard_folders() {
        let binds = default_binds(Path::new("/storage/emulated/0"));
        assert_eq!(binds.len(), 8);
        assert!(binds.iter().any(|b| b.debian == "/sdcard/Download"));
        assert!(binds.iter().all(|b| b.android.starts_with("/storage/emulated/0")));
    }

    #[test]
    fn setup_creates_mount_points_and_storage_links() {
        let rootfs = tempdir("rootfs");
        let n = setup(&rootfs, Path::new("/storage/emulated/0")).unwrap();
        assert_eq!(n, 8);
        assert!(rootfs.join("sdcard/Download").is_dir());
        // Flat links under ~/storage.
        let link = rootfs.join("root/storage/Download");
        let meta = std::fs::symlink_metadata(&link).unwrap();
        assert!(meta.file_type().is_symlink());
        assert_eq!(fs::read_link(&link).unwrap().to_string_lossy(), "/sdcard/Download");
        assert!(rootfs.join("root/storage/sdcard").is_symlink());
        fs::remove_dir_all(&rootfs).ok();
    }

    #[test]
    fn setup_is_idempotent() {
        let rootfs = tempdir("rootfs2");
        setup(&rootfs, Path::new("/storage/emulated/0")).unwrap();
        setup(&rootfs, Path::new("/storage/emulated/0")).unwrap();
        assert!(rootfs.join("sdcard/Music").is_dir());
        fs::remove_dir_all(&rootfs).ok();
    }

    #[test]
    fn bind_args_are_paired() {
        let args = bind_args(&default_binds(Path::new("/sd")));
        assert!(args.windows(2).any(|w| w == ["-b", "/sd:/sdcard"]));
    }
}
