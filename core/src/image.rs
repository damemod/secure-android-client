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
    std::fs::write(&path, &bytes)?;
    Ok(rel)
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
