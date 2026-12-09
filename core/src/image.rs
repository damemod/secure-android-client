//! Allowlisted thumbnail channel. Images are fetched only from hosts the user
//! confirmed, capped in size, checked by Content-Type, and written into the
//! app-private directory under a hash-derived name. The UI then loads the local
//! file: no remote image request and no site JavaScript ever reaches the view.

use crate::download::{DownloadAccess, Unrestricted};
use crate::error::{CoreError, Result};
use crate::net;
use crate::sanitize::clean_text;
use crate::storage::confined_path;
use sha2::{Digest, Sha256};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::SystemTime;

static THUMBNAIL_GENERATION: Mutex<u64> = Mutex::new(0);

/// Refresh a file's modification time to `now` (or to an explicit instant in
/// tests). Touching on a cache hit keeps LRU eviction honest: an often-read
/// file must not look old just because it was fetched long ago.
fn touch(path: &Path, when: SystemTime) -> std::io::Result<()> {
    let times = std::fs::FileTimes::new().set_modified(when);
    std::fs::File::open(path)?.set_times(times)
}

const MAX_IMAGE: u64 = 5 * 1024 * 1024;
/// Upper bound on cached thumbnail files on disk, independent of the UI map.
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
    fetch_thumbnail_with(root, url, allowed, |url, allowed| {
        net::fetch_image(url, allowed, MAX_IMAGE)
    })
}

fn fetch_thumbnail_with(
    root: &Path,
    url: &str,
    allowed: &[String],
    fetch: impl FnOnce(&str, &[String]) -> Result<(String, Vec<u8>)>,
) -> Result<String> {
    fetch_thumbnail_checked(root, url, allowed, &mut Unrestricted, |url, allowed, _| {
        fetch(url, allowed)
    })
}

pub(crate) fn fetch_authorized_thumbnail(
    root: &Path,
    url: &str,
    allowed: &[String],
    access: &mut impl DownloadAccess,
) -> Result<String> {
    fetch_thumbnail_checked(root, url, allowed, access, |url, allowed, access| {
        net::fetch_authorized_image(url, allowed, MAX_IMAGE, || access.check())
    })
}

fn fetch_thumbnail_checked<A: DownloadAccess>(
    root: &Path,
    url: &str,
    allowed: &[String],
    access: &mut A,
    fetch: impl FnOnce(&str, &[String], &mut A) -> Result<(String, Vec<u8>)>,
) -> Result<String> {
    access.check()?;
    let url = clean_text(url, 1024);
    if url.is_empty() {
        return Err(CoreError::Parse("empty image url".into()));
    }
    // Cache hit: a previous fetch already stored this URL under one of the
    // allowed extensions. Return the local path without another network call,
    // TLS handshake or JNI round trip. Re-check the allowlist first so a cached
    // hit never bypasses a domain the user has since unconfirmed.
    if !net::is_allowed_url(&url, allowed) {
        return Err(CoreError::HostNotAllowed("thumbnail source".into()));
    }
    let generation_guard = THUMBNAIL_GENERATION
        .lock()
        .map_err(|_| CoreError::Storage("thumbnail lock unavailable".into()))?;
    let generation = *generation_guard;
    for ext in ["png", "jpg", "webp", "gif"] {
        let cached_rel = format!("thumbs/{}", image_name(&url, ext));
        if let Ok(cached_path) = image_path(root, &cached_rel) {
            if std::fs::metadata(&cached_path)
                .map(|m| m.is_file() && m.len() > 0)
                .unwrap_or(false)
            {
                // Refresh mtime so a cache hit participates in LRU eviction.
                // Without this, a file fetched once and only ever hit stays
                // the oldest by mtime, so eviction deletes it while it is
                // still shown in the current list and the card has no local
                // image to load.
                let _permit = access.lock()?;
                let _ = touch(&cached_path, SystemTime::now());
                return Ok(cached_rel);
            }
        }
    }
    drop(generation_guard);
    let (content_type, bytes) = fetch(&url, allowed, access)?;
    let ext = allowed_image_type(&content_type)
        .ok_or_else(|| CoreError::Parse("image content type rejected".into()))?;
    if bytes.is_empty() || bytes.len() as u64 > MAX_IMAGE {
        return Err(CoreError::Parse("image size rejected".into()));
    }
    let name = image_name(&url, ext);
    let rel = format!("thumbs/{name}");
    let guard = THUMBNAIL_GENERATION
        .lock()
        .map_err(|_| CoreError::Storage("thumbnail lock unavailable".into()))?;
    if *guard != generation {
        return Err(CoreError::Storage("thumbnail cache was cleared".into()));
    }
    let _permit = access.lock()?;
    let path = image_path(root, &rel)?;
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    publish_thumbnail(&path, &bytes)?;
    evict_old_thumbnails(root, Some(&path))?;
    Ok(rel)
}

// The writer lock makes the fixed temporary name exclusive. Remove an old
// entry without following it, then use create_new to prevent aliasing a file.
fn publish_thumbnail(path: &Path, bytes: &[u8]) -> Result<()> {
    let tmp = path.with_added_extension("tmp");
    match std::fs::remove_file(&tmp) {
        Ok(()) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.into()),
    }
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&tmp)?;
    file.write_all(bytes)?;
    drop(file);
    std::fs::rename(&tmp, path)?;
    Ok(())
}

/// Keep the on-disk thumbnail cache bounded. When the directory holds more
/// than MAX_CACHED_THUMBS files, delete the oldest by modification time until
/// it is back at the cap. A failed stat is treated as oldest so a broken entry
/// is removed first rather than blocking eviction.
///
/// `keep` is the file written by the fetch that triggered this pass. It is
/// excluded from deletion: if the device clock stepped back, the just-written
/// file can carry an mtime older than cached entries, and blindly taking the
/// oldest N would delete the image the caller is about to display.
fn evict_old_thumbnails(root: &Path, keep: Option<&Path>) -> Result<()> {
    let dir = confined_path(root, "thumbs")?;
    if !dir.exists() {
        return Ok(());
    }
    let all: Vec<_> = std::fs::read_dir(&dir)?
        .filter_map(|e| e.ok())
        .filter(|e| e.path().is_file() && e.path().extension().is_none_or(|ext| ext != "tmp"))
        .map(|e| {
            let modified = e.metadata().and_then(|m| m.modified()).ok();
            (modified, e.path())
        })
        .collect();
    let mut evictable: Vec<_> = all
        .into_iter()
        .filter(|(_, p)| keep.map(|k| p != k).unwrap_or(true))
        .collect();
    // Count the kept file toward the cap: the directory may hold at most
    // MAX_CACHED_THUMBS including it.
    let protected = usize::from(keep.is_some());
    if evictable.len() + protected <= MAX_CACHED_THUMBS {
        return Ok(());
    }
    let excess = evictable.len() + protected - MAX_CACHED_THUMBS;
    evictable.sort_by_key(|entry| entry.0);
    for (_, path) in evictable.into_iter().take(excess) {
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
    let mut generation = THUMBNAIL_GENERATION
        .lock()
        .map_err(|_| CoreError::Storage("thumbnail lock unavailable".into()))?;
    *generation = generation.wrapping_add(1);
    let dir = confined_path(root, "thumbs")?;
    if dir.exists() {
        std::fs::remove_dir_all(&dir)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, UNIX_EPOCH};

    // These tests share the process-wide thumbnail generation.
    static GENERATION_TEST_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn revoked_thumbnail_response_is_not_cached() {
        let _serial = GENERATION_TEST_LOCK.lock().unwrap();
        struct Access(bool);
        impl DownloadAccess for Access {
            fn check(&mut self) -> Result<()> {
                if self.0 {
                    Err(CoreError::CapabilityDenied("revoked".into()))
                } else {
                    Ok(())
                }
            }
            fn lock(&mut self) -> Result<impl Drop + '_> {
                self.check()?;
                Ok(Unrestricted)
            }
        }
        let root = std::env::temp_dir().join(format!("revoked-thumbnail-{}", std::process::id()));
        let result = fetch_thumbnail_checked(
            &root,
            "https://example.invalid/image",
            &["example.invalid".into()],
            &mut Access(false),
            |_, _, access| {
                access.0 = true;
                Ok(("image/png".into(), vec![1]))
            },
        );
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert!(!root.join("thumbs").exists());
    }

    #[test]
    fn a_fetch_started_before_purge_cannot_publish_afterward() {
        let _serial = GENERATION_TEST_LOCK.lock().unwrap();
        let root = std::env::temp_dir().join(format!("thumb-purge-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let allowed = ["example.invalid".to_owned()];
        let result =
            fetch_thumbnail_with(&root, "https://example.invalid/image", &allowed, |_, _| {
                clear_thumbnails(&root).unwrap();
                Ok(("image/png".into(), b"thumbnail".to_vec()))
            });
        assert!(result.is_err());
        assert!(!root.join("thumbs").exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn thumbnail_publish_does_not_follow_existing_temporary_symlink() {
        let base = std::env::temp_dir().join(format!("thumb-path-{}", std::process::id()));
        let cache = base.join("cache");
        std::fs::create_dir_all(&cache).unwrap();
        let image = cache.join("image.png");
        let other = base.join("other");
        std::fs::write(&other, b"unchanged").unwrap();
        std::os::unix::fs::symlink(&other, image.with_added_extension("tmp")).unwrap();
        publish_thumbnail(&image, b"thumbnail").unwrap();
        assert_eq!(std::fs::read(&other).unwrap(), b"unchanged");
        assert_eq!(std::fs::read(&image).unwrap(), b"thumbnail");
        std::fs::remove_dir_all(base).unwrap();
    }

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
        let _serial = GENERATION_TEST_LOCK.lock().unwrap();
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
        struct RevokedAtUse;
        impl DownloadAccess for RevokedAtUse {
            fn check(&mut self) -> Result<()> {
                Ok(())
            }
            fn lock(&mut self) -> Result<impl Drop + '_> {
                Err::<Unrestricted, _>(CoreError::CapabilityDenied("revoked".into()))
            }
        }
        assert!(matches!(
            fetch_thumbnail_checked(&root, url, &allowed, &mut RevokedAtUse, |_, _, _| {
                panic!("a cache hit must not fetch")
            }),
            Err(CoreError::CapabilityDenied(_))
        ));
        assert!(matches!(
            fetch_thumbnail(&root, url, &[]),
            Err(CoreError::HostNotAllowed(_))
        ));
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
        let pending = root.join("thumbs/pending.png.tmp");
        std::fs::write(&pending, b"unpublished").unwrap();
        evict_old_thumbnails(&root, None).unwrap();
        assert!(pending.exists());
        std::fs::remove_file(pending).unwrap();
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
    fn eviction_keeps_the_just_written_file_even_with_old_mtime() {
        // Simulate a device clock step-back: the freshly written file has the
        // oldest mtime. It must survive eviction because the caller is about
        // to display it.
        let root = std::env::temp_dir().join(format!("thumb-keep-{}", std::process::id()));
        let dir = root.join("thumbs");
        let _ = std::fs::create_dir_all(&dir);
        let kept = dir.join("just_written.png");
        std::fs::write(&kept, b"fresh").unwrap();
        touch(&kept, UNIX_EPOCH + Duration::from_secs(1)).unwrap();
        let mut newer: Vec<_> = (0..MAX_CACHED_THUMBS)
            .map(|i| dir.join(format!("cached_{i:03}.png")))
            .collect();
        for path in &newer {
            std::fs::write(path, b"x").unwrap();
            touch(path, UNIX_EPOCH + Duration::from_secs(2_000_000_000)).unwrap();
        }
        evict_old_thumbnails(&root, Some(&kept)).unwrap();
        assert!(kept.exists(), "just-written file was evicted");
        let remaining: Vec<_> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(remaining.len(), MAX_CACHED_THUMBS);
        newer.retain(|p| p.exists());
        assert!(
            newer.len() < MAX_CACHED_THUMBS,
            "no cached file was evicted"
        );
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
