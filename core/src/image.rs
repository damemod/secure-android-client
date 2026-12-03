//! Allowlisted thumbnail channel. Images are fetched only from hosts the user
//! confirmed, capped in size, checked by Content-Type, and written into the
//! app-private directory under a hash-derived name. The UI then loads the local
//! file: no remote image request and no site JavaScript ever reaches the view.

use crate::error::{CoreError, Result};
use crate::net;
use crate::sanitize::clean_text;
use crate::storage::confined_path;
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};

const MAX_IMAGE: u64 = 5 * 1024 * 1024;
/// Upper bound on cached thumbnail files on disk. Matches the UI map cap so a
/// long browsing session cannot grow the thumbs directory without limit.
const MAX_CACHED_THUMBS: usize = 300;

fn allowed_image_type(value: &str) -> Option<&'static str> {
    let mime = value
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    match mime.as_str() {
        "image/png" => Some("png"),
        "image/jpeg" => Some("jpg"),
        "image/webp" => Some("webp"),
        "image/gif" => Some("gif"),
        _ => None,
    }
}

fn image_name(url: &str, ext: &str) -> String {
    let digest = Sha256::digest(url.as_bytes());
    let hex: String = digest.iter().take(16).map(|b| format!("{b:02x}")).collect();
    format!("thumb_{hex}.{ext}")
}

/// Fetch one thumbnail into `root/thumbs/...` and return its confined relative
/// path. Anything outside the allowlist, an image content type, or the size cap
/// is rejected without writing a file.
pub fn fetch_thumbnail(root: &Path, url: &str, allowed: &[String]) -> Result<String> {
    let url = clean_text(url, 1024);
    if url.is_empty() {
        return Err(CoreError::Parse("empty image url".into()));
    }
    // Cache hit: a previous fetch already stored this URL under one of the
    // allowed extensions. Return the local path without another network call,
    // TLS handshake or JNI round trip. Re-check the allowlist first so a cached
    // hit never bypasses a domain the user has since unconfirmed.
    if !net::is_allowed_url(&url, allowed) {
        return Err(CoreError::HostNotAllowed(url));
    }
    for ext in ["png", "jpg", "webp", "gif"] {
        let cached_rel = format!("thumbs/{}", image_name(&url, ext));
        if let Ok(cached_path) = image_path(root, &cached_rel) {
            if std::fs::metadata(&cached_path)
                .map(|m| m.is_file() && m.len() > 0)
                .unwrap_or(false)
            {
                return Ok(cached_rel);
            }
        }
    }
    let (content_type, bytes) = net::fetch_image(&url, allowed, MAX_IMAGE)?;
    let ext = allowed_image_type(&content_type)
        .ok_or_else(|| CoreError::Parse("image content type rejected".into()))?;
    if bytes.is_empty() || bytes.len() as u64 > MAX_IMAGE {
        return Err(CoreError::Parse("image size rejected".into()));
    }
    let name = image_name(&url, ext);
    let rel = format!("thumbs/{name}");
    let path = image_path(root, &rel)?;
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    // Atomic write: a reader never observes a half-written image file.
    let tmp = path.with_extension(format!("{ext}.tmp"));
    std::fs::write(&tmp, &bytes)?;
    std::fs::rename(&tmp, &path)?;
    evict_old_thumbnails(root)?;
    Ok(rel)
}

/// Keep the on-disk thumbnail cache bounded. When the directory holds more
/// than MAX_CACHED_THUMBS files, delete the oldest by modification time until
/// it is back at the cap. A failed stat is treated as oldest so a broken entry
/// is removed first rather than blocking eviction.
fn evict_old_thumbnails(root: &Path) -> Result<()> {
    let dir = confined_path(root, "thumbs")?;
    if !dir.exists() {
        return Ok(());
    }
    let mut entries: Vec<_> = std::fs::read_dir(&dir)?
        .filter_map(|e| e.ok())
        .filter(|e| e.path().is_file())
        .map(|e| {
            let modified = e.metadata().and_then(|m| m.modified()).ok();
            (modified, e.path())
        })
        .collect();
    if entries.len() <= MAX_CACHED_THUMBS {
        return Ok(());
    }
    entries.sort_by_key(|entry| entry.0);
    let excess = entries.len() - MAX_CACHED_THUMBS;
    for (_, path) in entries.into_iter().take(excess) {
        let _ = std::fs::remove_file(path);
    }
    Ok(())
}

fn image_path(root: &Path, relative: &str) -> Result<PathBuf> {
    confined_path(root, relative)
}

/// Remove cached thumbnails older than nothing on purge; the UI calls this
/// when the image toggle is turned off so no local image data lingers.
pub fn clear_thumbnails(root: &Path) -> Result<()> {
    let dir = confined_path(root, "thumbs")?;
    if dir.exists() {
        std::fs::remove_dir_all(&dir)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_known_image_types_map_to_extension() {
        assert_eq!(allowed_image_type("image/png"), Some("png"));
        assert_eq!(
            allowed_image_type("IMAGE/JPEG; charset=binary"),
            Some("jpg")
        );
        assert_eq!(allowed_image_type("image/webp"), Some("webp"));
        assert_eq!(allowed_image_type("text/html"), None);
        assert_eq!(allowed_image_type("image/svg+xml"), None);
    }

    #[test]
    fn cached_thumbnail_is_reused_without_refetch() {
        let root = std::env::temp_dir().join(format!("thumb-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(root.join("thumbs"));
        let url = "https://example.invalid/a.png";
        let allowed = vec!["example.invalid".to_string()];
        let rel = format!("thumbs/{}", image_name(url, "png"));
        let path = root.join(&rel);
        std::fs::write(&path, b"cached-image-bytes").unwrap();
        // is_allowed_url passes for the allowed host; existing file short-circuits
        // before any network call, so this returns the cached path.
        assert_eq!(fetch_thumbnail(&root, url, &allowed).unwrap(), rel);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn eviction_keeps_newest_and_drops_oldest() {
        let root = std::env::temp_dir().join(format!("thumb-evict-{}", std::process::id()));
        let dir = root.join("thumbs");
        let _ = std::fs::create_dir_all(&dir);
        // Write a small batch of "old" files, then let their mtime settle
        // before writing the rest, so ordering is deterministic without a
        // clock-setting dependency.
        for i in 0..5 {
            std::fs::write(dir.join(format!("old_{i:03}.png")), b"x").unwrap();
        }
        std::thread::sleep(std::time::Duration::from_millis(20));
        for i in 0..MAX_CACHED_THUMBS {
            std::fs::write(dir.join(format!("new_{i:03}.png")), b"x").unwrap();
        }
        evict_old_thumbnails(&root).unwrap();
        let remaining: Vec<_> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(remaining.len(), MAX_CACHED_THUMBS);
        // Exactly the five oldest are gone; none of the newer files were
        // removed, so the cache stays at the cap with recent content.
        for i in 0..5 {
            assert!(!remaining
                .iter()
                .any(|n| n.starts_with(&format!("old_{i:03}"))));
        }
        assert!(remaining.iter().any(|n| n.starts_with("new_")));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn image_name_is_stable_and_path_safe() {
        let a = image_name("https://example.invalid/a.png", "png");
        let b = image_name("https://example.invalid/a.png", "png");
        assert_eq!(a, b);
        assert!(!a.contains('/') && !a.contains('\\'));
        assert!(a.starts_with("thumb_") && a.ends_with(".png"));
        let stem = a.trim_start_matches("thumb_").trim_end_matches(".png");
        assert!(stem.chars().all(|c| c.is_ascii_hexdigit()));
    }
}
