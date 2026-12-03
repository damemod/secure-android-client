//! Resumable downloads. Names are sanitized into a confined directory, and
//! range requests are issued only to hosts already in the network allowlist.

use crate::error::{CoreError, Result};
use crate::net;
use crate::sanitize::clean_text;
use crate::storage::confined_path;
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

// Each range request carries fresh TLS/HTTP headers and a remote round trip.
// A 1 MiB chunk meant ~33 sequential requests for a typical 30 MiB file on a
// high-latency link. 8 MiB stays well under net::RANGE_READ_CAP (16 MiB) while
// cutting request count roughly fourfold. A short 206 does NOT end the loop
// when Content-Range reports a larger total — the server may cap each response
// below the requested window while bytes remain.
const CHUNK: u64 = 8 * 1024 * 1024;

/// Map an arbitrary title to a safe filename: no separators, no control
/// characters, no leading dots, bounded length.
pub fn safe_folder(raw: &str) -> String {
    let mut out: String = raw
        .chars()
        .filter(|c| !c.is_control() && !"/\\:*?\"<>|".contains(*c))
        .map(|c| if c == ' ' { '_' } else { c })
        .collect();
    // truncate() counts bytes and panics mid-character on multibyte titles.
    if out.chars().count() > 60 {
        out = out.chars().take(60).collect();
    }
    if out.is_empty() {
        out.push_str("untitled");
    }
    out
}

/// Path used for a downloaded media item. Kept here so the downloader, the
/// verifier and the UI-facing path query all agree on one naming rule.
pub fn media_path(root: &Path, title: &str) -> Result<std::path::PathBuf> {
    let name = format!("{}.mp4", safe_folder(&clean_text(title, 60)));
    confined_path(root, &name)
}

/// Download one https resource into `root/<safe name>`. Existing bytes are
/// reused: a Range request is sent for the remainder. Returns total size.
pub fn resume_download(root: &Path, title: &str, url: &str, allowed: &[String]) -> Result<u64> {
    if !net::is_allowed_url(url, allowed) {
        return Err(CoreError::HostNotAllowed(url.to_string()));
    }
    let path = media_path(root, title)?;
    let mut existing = 0u64;
    if path.exists() {
        existing = fs_metadata_len(&path)?;
    }
    let mut file = OpenOptions::new().create(true).append(true).open(&path)?;
    let mut cursor = existing;
    loop {
        let end = cursor.saturating_add(CHUNK).saturating_sub(1);
        let (status, bytes, total) = net::fetch_range(url, allowed, cursor, end)?;
        // 416 means the requested offset is at/after EOF: the file is complete.
        // It must be handled before the generic non-206 branch, which discards
        // the file for origins that ignored Range.
        if status == 416 {
            break;
        }
        // Any other non-206 status means the server restarted from zero.
        if status != 206 {
            // The origin ignored Range: bytes is the full body from offset zero.
            // If it reached the reader cap we cannot tell a complete response
            // from a clipped one, so refuse to persist a truncated file.
            if bytes.len() as u64 >= net::RANGE_READ_CAP {
                drop(file);
                let _ = std::fs::remove_file(&path);
                return Err(CoreError::Network("full response exceeded read cap".into()));
            }
            drop(file);
            std::fs::remove_file(&path)?;
            file = OpenOptions::new().create(true).append(true).open(&path)?;
            cursor = 0;
            file.write_all(&bytes)?;
            cursor += bytes.len() as u64;
            break;
        }
        if bytes.is_empty() {
            break;
        }
        file.write_all(&bytes)?;
        cursor += bytes.len() as u64;
        // Completion comes from the authoritative Content-Range total, not a
        // short body: an origin may cap each 206 below the requested 8 MiB
        // while bytes remain. Only when the total is unknown is a short body
        // the best available EOF signal.
        if total > 0 {
            if cursor >= total {
                break;
            }
        } else if (bytes.len() as u64) < CHUNK {
            break;
        }
    }
    file.flush()?;
    Ok(cursor)
}

fn fs_metadata_len(path: &Path) -> Result<u64> {
    Ok(std::fs::metadata(path)?.len())
}

/// Verify a completed file is readable from the beginning; used by the UI
/// before handing the path to the media player.
pub fn verify_file(root: &Path, title: &str) -> Result<u64> {
    let path = media_path(root, title)?;
    let mut file = File::open(&path)?;
    let mut buf = [0u8; 16];
    let n = file.read(&mut buf)?;
    file.seek(SeekFrom::End(0))?;
    Ok(file.stream_position()?).and_then(|size| {
        if n == 0 {
            Err(CoreError::Storage("empty file".into()))
        } else {
            Ok(size)
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unsafe_title_is_confined() {
        assert_eq!(safe_folder("../etc/passwd"), "..etcpasswd");
        assert_eq!(safe_folder("a/b:c*d?e\"f<g>h|i"), "abcdefghi");
        assert!(!safe_folder("..").contains('/'));
        assert_eq!(safe_folder(""), "untitled");
    }

    #[test]
    fn safe_folder_keeps_multibyte_titles_without_panic() {
        let multibyte = "🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬中文";
        let name = safe_folder(multibyte);
        assert!(name.chars().count() <= 60);
        assert_eq!(name, "🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬🎬中文");
        assert!(!name.contains('/') && !name.contains('\\'));
    }

    #[test]
    fn verify_rejects_empty_file() {
        let root = std::env::temp_dir().join(format!("dl-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&root);
        let path = confined_path(&root, "empty.mp4").unwrap();
        let _ = std::fs::write(&path, b"");
        assert!(verify_file(&root, "empty").is_err());
        let _ = std::fs::write(&path, b"data");
        assert_eq!(verify_file(&root, "empty").unwrap(), 4);
        let _ = std::fs::remove_dir_all(&root);
    }
}
