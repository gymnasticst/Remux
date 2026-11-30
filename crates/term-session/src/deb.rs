//! Extraction of Debian packages (`.deb`), which are `ar` archives whose
//! `data.tar.*` member holds the files.
//!
//! The Android side uses this to unpack PRoot and its libraries from the Termux
//! package repository without shelling out to `dpkg`.

use std::io::{self, Cursor, Read};
use std::path::Path;

use crate::bootstrap;

const AR_MAGIC: &[u8; 8] = b"!<arch>\n";

/// Returns the `data.tar.*` member of a `.deb`.
pub fn data_member(bytes: &[u8]) -> io::Result<(String, &[u8])> {
    if bytes.len() < 8 || &bytes[..8] != AR_MAGIC {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "not an ar archive"));
    }
    let mut offset = 8;
    while offset + 60 <= bytes.len() {
        let header = &bytes[offset..offset + 60];
        if &header[58..60] != b"`\n" {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "bad ar member header"));
        }
        let name = ar_name(&header[0..16]);
        let size: usize = String::from_utf8_lossy(&header[48..58])
            .trim()
            .parse()
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "bad ar member size"))?;
        let start = offset + 60;
        let end = start + size;
        if end > bytes.len() {
            return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "truncated ar member"));
        }
        if name.starts_with("data.tar") {
            return Ok((name, &bytes[start..end]));
        }
        offset = end + (size % 2);
    }
    Err(io::Error::new(io::ErrorKind::NotFound, "no data.tar member"))
}

fn ar_name(raw: &[u8]) -> String {
    let end = raw.iter().position(|&b| b == b'/' || b == 0x20).unwrap_or(raw.len());
    String::from_utf8_lossy(&raw[..end]).trim_end_matches('/').to_string()
}

/// Extracts a `.deb` payload into `dest`.
pub fn extract_deb(bytes: &[u8], dest: &Path) -> io::Result<usize> {
    let (name, data) = data_member(bytes)?;
    let reader: Box<dyn Read> = if name.ends_with(".xz") {
        Box::new(xz2::read::XzDecoder::new(Cursor::new(data)))
    } else if name.ends_with(".gz") {
        Box::new(flate2::read::GzDecoder::new(Cursor::new(data)))
    } else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("unsupported payload compression: {name}"),
        ));
    };
    bootstrap::extract_tar(reader, dest)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::io::Write;

    fn ar_member(name: &str, data: &[u8]) -> Vec<u8> {
        let mut header = [b' '; 60];
        header[..name.len()].copy_from_slice(name.as_bytes());
        header[16..28].copy_from_slice(b"0           ");
        header[28..34].copy_from_slice(b"0     ");
        header[34..40].copy_from_slice(b"0     ");
        header[40..48].copy_from_slice(b"100644  ");
        let size = format!("{:<10}", data.len());
        header[48..58].copy_from_slice(size.as_bytes());
        header[58..60].copy_from_slice(b"`\n");
        let mut out = header.to_vec();
        out.extend_from_slice(data);
        if data.len() % 2 == 1 {
            out.push(b'\n');
        }
        out
    }

    fn tar_xz(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut tar_bytes = Vec::new();
        {
            let mut builder = tar::Builder::new(&mut tar_bytes);
            for (name, content) in files {
                let mut header = tar::Header::new_gnu();
                header.set_size(content.len() as u64);
                header.set_mode(0o755);
                header.set_cksum();
                builder.append_data(&mut header, name, Cursor::new(content)).unwrap();
            }
            builder.finish().unwrap();
        }
        let mut encoder = xz2::write::XzEncoder::new(Vec::new(), 6);
        encoder.write_all(&tar_bytes).unwrap();
        encoder.finish().unwrap()
    }

    fn deb_with(payload_name: &str, payload: &[u8]) -> Vec<u8> {
        let mut out = AR_MAGIC.to_vec();
        out.extend(ar_member("debian-binary", b"2.0\n"));
        out.extend(ar_member("control.tar.gz", b"junk"));
        out.extend(ar_member(payload_name, payload));
        out
    }

    #[test]
    fn finds_the_data_member() {
        let deb = deb_with("data.tar.xz", b"payload");
        let (name, data) = data_member(&deb).unwrap();
        assert_eq!(name, "data.tar.xz");
        assert_eq!(data, b"payload");
    }

    #[test]
    fn rejects_non_ar_input() {
        assert!(data_member(b"nope").is_err());
    }

    #[test]
    fn extracts_deb_payload() {
        let dir = std::env::temp_dir().join(format!("rustterm-deb-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let payload = tar_xz(&[("usr/bin/proot", b"#!/bin/sh\n"), ("usr/lib/libtalloc.so", b"x")]);
        let deb = deb_with("data.tar.xz", &payload);
        let count = extract_deb(&deb, &dir).unwrap();
        assert_eq!(count, 2);
        assert_eq!(fs::read(dir.join("usr/bin/proot")).unwrap(), b"#!/bin/sh\n");
        fs::remove_dir_all(&dir).ok();
    }
}
