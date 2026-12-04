//! Resumable downloads. Names are sanitized into a confined directory, and
//! range requests are issued only to hosts already in the network allowlist.

use crate::error::{CoreError, Result};
use crate::net;
use crate::sanitize::clean_text;
use crate::storage::confined_path;
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{LazyLock, Mutex};

// Each range request carries fresh TLS/HTTP headers and a remote round trip.
// A 1 MiB chunk meant ~33 sequential requests for a typical 30 MiB file on a
// high-latency link. 8 MiB stays well under net::RANGE_READ_CAP (16 MiB) while
// cutting request count roughly fourfold. A short 206 does NOT end the loop
// when Content-Range reports a larger total — the server may cap each response
// below the requested window while bytes remain.
const CHUNK: u64 = 8 * 1024 * 1024;

// A single download call is bounded so an allowlisted but misbehaving origin
// cannot hold it open indefinitely. A short 206 is not an EOF signal, so we
// keep requesting — but a server returning tiny bodies forever, or repeatedly
// disagreeing about Content-Range, must hit a hard ceiling. 4096 requests at
// the 8 MiB window allow far more than any realistic media file, while 1 KiB
// short bodies cap total growth at roughly 4 MiB.
const MAX_416_RESTARTS: u32 = 1;
const MAX_RANGE_REQUESTS: u32 = 4096;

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
    let path = confined_path(root, &name)?;
    if root
        .join(&name)
        .symlink_metadata()
        .is_ok_and(|metadata| metadata.is_symlink())
    {
        return Err(CoreError::Storage(
            "download destination cannot be a symlink".into(),
        ));
    }
    Ok(path)
}

static ACTIVE_DOWNLOADS: LazyLock<Mutex<HashSet<PathBuf>>> = LazyLock::new(Mutex::default);

struct DownloadGuard<'a>(&'a Path);

impl<'a> DownloadGuard<'a> {
    fn acquire(path: &'a Path) -> Result<Self> {
        let mut active = ACTIVE_DOWNLOADS
            .lock()
            .map_err(|_| CoreError::Storage("download lock unavailable".into()))?;
        if !active.insert(path.to_path_buf()) {
            return Err(CoreError::Storage("download already in progress".into()));
        }
        Ok(Self(path))
    }
}

impl Drop for DownloadGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut active) = ACTIVE_DOWNLOADS.lock() {
            active.remove(self.0);
        }
    }
}

/// What a 416 (range-not-satisfiable) response means for local bytes.
/// A 416 alone only proves the requested offset is at/after EOF; it does not
/// prove the local file matches the *current* remote resource. Accepting every
/// 416 would report success for a stale file left over after the remote grew
/// shorter. Restart is safe because the file is discarded before reuse.
#[derive(Debug, PartialEq, Eq)]
enum Range416Decision {
    /// Local bytes are proven complete (authoritative total matches, or the
    /// file was written from zero this session and we wrote up to this offset).
    Complete,
    /// Local bytes cannot be trusted; discard and fetch from offset zero.
    Restart,
    /// Even offset zero was refused; the resource cannot be downloaded.
    Fail,
}

fn decide_416(cursor: u64, total: u64, expected_total: u64) -> Range416Decision {
    if total > 0 && expected_total > 0 && total != expected_total {
        return Range416Decision::Restart;
    }
    let total = total.max(expected_total);
    if total > 0 && cursor == total {
        // Authoritative total matches the bytes we hold: truly complete.
        Range416Decision::Complete
    } else if cursor == 0 {
        // Nothing to reuse and even offset zero was refused. Restarting would
        // request the same rejected offset forever, so fail here.
        Range416Decision::Fail
    } else if total > 0 {
        // Local length disagrees with the current remote total: stale bytes.
        Range416Decision::Restart
    } else {
        // Unknown total: the caller has already checked the prefix's version.
        Range416Decision::Complete
    }
}

/// Whether an authoritative Content-Range total says the download is done.
/// A short body is never an EOF signal on its own: an origin may legally cap
/// each 206 below the requested window while more bytes remain. When the total
/// is unknown the caller keeps requesting until the origin answers 416.
fn reached_total(cursor: u64, total: u64) -> bool {
    total > 0 && cursor == total
}

/// Whether another restart after an inconsistent 416 is allowed. Extracted so
/// the "salvage stale file once, then fail" policy is directly testable.
fn may_restart(restarts: u32) -> bool {
    restarts < MAX_416_RESTARTS
}

type VersionTag = Option<String>;

fn save_verified_length(path: &Path, url: &str, len: u64, total: u64, version: &VersionTag) {
    if let Some(tag) = version {
        let body = format!("{} {len} {total} {tag}", url_fingerprint(url));
        let _ = std::fs::write(resume_sidecar(path), body);
    }
}

/// Download one https resource into `root/<safe name>`. The download is built
/// in a sibling `.part` file and renamed onto the final path only on success:
/// a retry of an already-complete item can therefore never delete the good
/// copy before the replacement is fully written. Existing `.part` bytes are
/// reused only when a matching sidecar proves they came from this URL and
/// remote version.
pub fn resume_download(root: &Path, title: &str, url: &str, allowed: &[String]) -> Result<u64> {
    resume_authorized_download(root, title, url, allowed, &mut Unrestricted, |_| Ok(()))
}

/// The host can revoke between operations. Persistence holds the same guard
/// as revocation; the network request never holds it across blocking I/O.
pub(crate) trait DownloadAccess {
    fn check(&mut self) -> Result<()>;
    fn lock(&mut self) -> Result<impl Drop + '_>;
}

struct Unrestricted;

impl Drop for Unrestricted {
    fn drop(&mut self) {}
}

impl DownloadAccess for Unrestricted {
    fn check(&mut self) -> Result<()> {
        Ok(())
    }

    fn lock(&mut self) -> Result<impl Drop + '_> {
        Ok(Unrestricted)
    }
}

pub(crate) fn resume_authorized_download(
    root: &Path,
    title: &str,
    url: &str,
    allowed: &[String],
    access: &mut impl DownloadAccess,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    if !net::is_allowed_url(url, allowed) {
        return Err(CoreError::HostNotAllowed("download source".into()));
    }
    // media_path may create the parent directory.
    let final_path = {
        let _permit = access.lock()?;
        media_path(root, title)?
    };
    resume_authorized_with(
        &final_path,
        url,
        access,
        |start, end, access| net::fetch_download_range(url, allowed, start, end, || access.check()),
        publish,
    )
}

#[cfg(test)]
fn resume_with(
    final_path: &Path,
    url: &str,
    mut fetch: impl FnMut(u64, u64) -> Result<net::DownloadRange>,
) -> Result<u64> {
    resume_authorized_with(
        final_path,
        url,
        &mut Unrestricted,
        |start, end, _| fetch(start, end),
        |_| Ok(()),
    )
}

fn resume_authorized_with<A: DownloadAccess>(
    final_path: &Path,
    url: &str,
    access: &mut A,
    mut fetch: impl FnMut(u64, u64, &mut A) -> Result<net::DownloadRange>,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    let _guard = DownloadGuard::acquire(final_path)?;
    let setup_permit = access.lock()?;
    let path = part_path(final_path);
    for sibling in [&path, &resume_sidecar(&path)] {
        if sibling.symlink_metadata().is_ok_and(|m| m.is_symlink()) {
            return Err(CoreError::Storage(
                "download workspace cannot be a symlink".into(),
            ));
        }
    }
    let (existing, mut expected_total, initial_version) = reusable_prefix(&path, url)?;
    let mut file = OpenOptions::new().create(true).append(true).open(&path)?;
    let mut cursor = existing;
    let mut version = initial_version;
    let mut requests = 0u32;
    let mut restarts = 0;
    drop(setup_permit);
    loop {
        requests = requests.saturating_add(1);
        if requests > MAX_RANGE_REQUESTS {
            let _permit = access.lock()?;
            // Keep the partial file: the budget bounds ONE call, not the whole
            // download. Save a boundary if the source provided a strong ETag,
            // so a later call can check the version and continue.
            save_verified_length(&path, url, cursor, expected_total, &version);
            drop(file);
            return Err(CoreError::Network("too many range requests".into()));
        }
        let end = cursor.saturating_add(CHUNK).saturating_sub(1);
        access.check()?;
        let fetched = fetch(cursor, end, access);
        // No response, including an error or 416, can mutate the part or
        // its resume marker after revocation.
        let _permit = access.lock()?;
        let (status, bytes, total, etag) = match fetched {
            Ok(f) => f,
            Err(e) => {
                // A transport failure after verified bytes must preserve those
                // bytes' resume boundary. Otherwise the next call discards a
                // trusted prefix and refetches from zero forever on a flaky
                // origin. Offset zero has nothing worth saving.
                if cursor > 0 {
                    save_verified_length(&path, url, cursor, expected_total, &version);
                }
                drop(file);
                return Err(e);
            }
        };
        // Only ranges for the same representation may extend or complete an
        // existing prefix. A full 200 replaces it and needs no comparison.
        if cursor == 0 {
            version = etag.clone();
        } else if matches!(status, 206 | 416) && etag != version {
            if !may_restart(restarts) {
                drop(file);
                let _ = std::fs::remove_file(&path);
                clear_verified_length(&path);
                return Err(CoreError::Network(
                    "remote resource version changed during download".into(),
                ));
            }
            restarts += 1;
            drop(file);
            std::fs::remove_file(&path)?;
            clear_verified_length(&path);
            version = None;
            file = OpenOptions::new().create(true).append(true).open(&path)?;
            cursor = 0;
            expected_total = 0;
            continue;
        }
        if total > 0 && expected_total > 0 && total != expected_total && status == 206 {
            return Err(CoreError::Network(
                "resource length changed during download".into(),
            ));
        }
        match status {
            416 => match decide_416(cursor, total, expected_total) {
                Range416Decision::Complete => break,
                Range416Decision::Fail => {
                    drop(file);
                    let _ = std::fs::remove_file(&path);
                    clear_verified_length(&path);
                    return Err(CoreError::Network(
                        "range request rejected from offset zero".into(),
                    ));
                }
                Range416Decision::Restart => {
                    // Local length disagrees with the current remote total:
                    // discard and restart —
                    // but only once. A second mismatch means the origin cannot
                    // be trusted to complete this file; fail instead of
                    // deleting and refetching on every subsequent 416.
                    if !may_restart(restarts) {
                        drop(file);
                        let _ = std::fs::remove_file(&path);
                        clear_verified_length(&path);
                        return Err(CoreError::Network(
                            "range metadata inconsistent after restart".into(),
                        ));
                    }
                    restarts += 1;
                    drop(file);
                    std::fs::remove_file(&path)?;
                    clear_verified_length(&path);
                    file = OpenOptions::new().create(true).append(true).open(&path)?;
                    cursor = 0;
                    expected_total = 0;
                    version = None;
                }
            },
            200 => {
                // The origin ignored Range: bytes is the full body from zero.
                // If it reached the reader cap we cannot tell a complete body
                // from a clipped one, so refuse to persist a truncated file.
                if bytes.len() as u64 >= net::RANGE_READ_CAP {
                    drop(file);
                    let _ = std::fs::remove_file(&path);
                    clear_verified_length(&path);
                    return Err(CoreError::Network("full response exceeded read cap".into()));
                }
                drop(file);
                std::fs::remove_file(&path)?;
                clear_verified_length(&path);
                file = OpenOptions::new().create(true).append(true).open(&path)?;
                cursor = 0;
                file.write_all(&bytes)?;
                cursor += bytes.len() as u64;
                break;
            }
            206 => {
                file.write_all(&bytes)?;
                cursor += bytes.len() as u64;
                if total > 0 {
                    expected_total = total;
                }
                if cursor > expected_total && expected_total > 0 {
                    return Err(CoreError::Network("range exceeded resource length".into()));
                }
                if reached_total(cursor, expected_total) {
                    break;
                }
                // No authoritative total: a short body is NOT proof of EOF.
                // Keep requesting until a consistent 416 establishes EOF.
            }
            other => {
                drop(file);
                let _ = std::fs::remove_file(&path);
                clear_verified_length(&path);
                return Err(CoreError::Network(format!("unexpected status {other}")));
            }
        }
    }
    if cursor == 0 {
        return Err(CoreError::Network("empty download".into()));
    }
    let _permit = access.lock()?;
    file.flush()?;
    drop(file);
    // Completion clears the resume marker: a finished file needs no sidecar,
    // and verify_file() can validate it independently. Clear it on the .part
    // path — that is where the sidecar was written throughout this call.
    clear_verified_length(&path);
    // Publish atomically: the final path switches from the old copy to the
    // complete new one in a single rename. A concurrent reader sees either the
    // whole previous file or the whole new file, never a partial replacement.
    std::fs::rename(&path, final_path)?;
    publish(cursor)?;
    Ok(cursor)
}

fn fs_metadata_len(path: &Path) -> Result<u64> {
    Ok(std::fs::metadata(path)?.len())
}

/// Decide whether an existing file's bytes may be resumed. Only a sidecar that
/// matches both this URL and the exact byte length proves app-verified bytes.
/// Anything else — a foreign file, an edited file, or a partial whose sidecar
/// was never written — is discarded before a single range is appended. Without
/// this, unverified bytes would be mixed with fresh ranges and then blessed by
/// save_verified_length at the request limit, so a later call would treat a
/// bogus prefix as trusted.
fn reusable_prefix(path: &Path, url: &str) -> Result<(u64, u64, VersionTag)> {
    let trusted = verified_length(path, url);
    // Consume the marker before changing any bytes. Losing power or failing
    // to remove a stale marker must never let it describe a replacement file.
    remove_if_present(&resume_sidecar(path))?;
    match trusted {
        Some(checkpoint) => Ok(checkpoint),
        None => {
            remove_if_present(path)?;
            Ok((0, 0, None))
        }
    }
}

/// Sidecar records the URL, byte count, expected total and strong validator.
fn resume_sidecar(path: &Path) -> std::path::PathBuf {
    let mut p = path.to_path_buf();
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("download");
    let marker = format!(".{name}.resume");
    // The title is bounded in characters; an all-emoji title can still put
    // the marker over the Android filesystem's 255-byte component limit.
    p.set_file_name(if marker.len() <= 255 {
        marker
    } else {
        format!(".{}.resume", hex::encode(Sha256::digest(name.as_bytes())))
    });
    p
}

/// In-progress downloads live beside their final name. The `.part` suffix
/// keeps a complete file intact while a retry replaces it.
fn part_path(final_path: &Path) -> std::path::PathBuf {
    let mut p = final_path.to_path_buf();
    let name = final_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("download.mp4");
    p.set_file_name(format!("{}.part", name));
    p
}

fn url_fingerprint(url: &str) -> String {
    let digest = Sha256::digest(url.as_bytes());
    hex::encode(digest)
}

/// A checkpoint must match the URL and exact file size and carry a strong ETag.
fn verified_length(path: &Path, url: &str) -> Option<(u64, u64, VersionTag)> {
    let raw = std::fs::read_to_string(resume_sidecar(path)).ok()?;
    let mut parts = raw.trim().splitn(4, ' ');
    let fingerprint = parts.next()?;
    let len: u64 = parts.next()?.parse().ok()?;
    // An older checkpoint did not preserve a known total and cannot prove
    // completeness on retry. Treat its partial bytes as unverified.
    let total: u64 = parts.next()?.parse().ok()?;
    let version = Some(parts.next().filter(|v| net::strong_etag(v))?.to_owned());
    if fingerprint != url_fingerprint(url) {
        return None;
    }
    let actual = fs_metadata_len(path).ok()?;
    if actual == len && len > 0 && (total == 0 || len <= total) {
        Some((len, total, version))
    } else {
        None
    }
}

fn remove_if_present(path: &Path) -> Result<()> {
    match std::fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e.into()),
    }
}

pub(crate) fn remove_files(root: &Path, title: &str) -> Result<()> {
    let final_path = media_path(root, title)?;
    let _guard = DownloadGuard::acquire(&final_path)?;
    let partial = part_path(&final_path);
    remove_if_present(&resume_sidecar(&partial))?;
    remove_if_present(&resume_sidecar(&final_path))?; // legacy marker
    remove_if_present(&partial)?;
    remove_if_present(&final_path)
}

fn clear_verified_length(path: &Path) {
    let _ = std::fs::remove_file(resume_sidecar(path));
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

    struct TestAccess(std::sync::Mutex<bool>);

    impl DownloadAccess for TestAccess {
        fn check(&mut self) -> Result<()> {
            let _permit = self.lock()?;
            Ok(())
        }

        fn lock(&mut self) -> Result<impl Drop + '_> {
            let guard = self.0.lock().unwrap();
            if *guard {
                return Err(CoreError::CapabilityDenied("revoked".into()));
            }
            Ok(guard)
        }
    }

    #[test]
    fn revocation_while_a_range_is_in_flight_discards_its_bytes() {
        let root = std::env::temp_dir().join(format!("dl-revoked-range-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        std::fs::write(&path, b"previous copy").unwrap();
        let mut access = TestAccess(false.into());
        let mut offsets = Vec::new();
        let result = resume_authorized_with(
            &path,
            "https://example.invalid/clip",
            &mut access,
            |offset, _, access| {
                offsets.push(offset);
                let bytes = if offset == 0 {
                    b"kept"
                } else {
                    assert_eq!(offset, 4);
                    *access.0.lock().unwrap() = true;
                    b"late"
                };
                Ok((206, bytes.to_vec(), 8, Some(r#""v1""#.into())))
            },
            |_| panic!("revoked response must not publish an offline record"),
        );
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert_eq!(offsets, [0, 4]);
        assert_eq!(std::fs::read(&path).unwrap(), b"previous copy");
        assert_eq!(std::fs::read(part_path(&path)).unwrap(), b"kept");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn a_revoked_request_is_rejected_before_transport_or_writes() {
        let root = std::env::temp_dir().join(format!("dl-revoked-queued-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let result = resume_authorized_with(
            &path,
            "https://example.invalid/clip",
            &mut TestAccess(true.into()),
            |_, _, _| panic!("revoked request may not reach transport"),
            |_| panic!("revoked request may not publish"),
        );
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert!(!path.exists() && !part_path(&path).exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn missing_etag_during_a_tagged_download_restarts_from_zero() {
        let root =
            std::env::temp_dir().join(format!("dl-midstream-version-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        for status in [206, 416] {
            let path = root.join(format!("{status}.mp4"));
            let mut offsets = Vec::new();
            let len = resume_with(&path, "https://example.invalid/video", |start, _| {
                offsets.push(start);
                match offsets.len() {
                    1 => Ok((206, b"old".to_vec(), 6, Some(r#""v1""#.into()))),
                    2 => Ok((
                        status,
                        if status == 206 {
                            b"bad".to_vec()
                        } else {
                            vec![]
                        },
                        6,
                        None,
                    )),
                    3 => Ok((200, b"new".to_vec(), 0, None)),
                    _ => panic!("unexpected request"),
                }
            })
            .unwrap();
            assert_eq!(offsets, [0, 3, 0]);
            assert_eq!(len, 3);
            assert_eq!(std::fs::read(path).unwrap(), b"new");
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn full_response_replaces_a_verified_partial_even_if_version_changes() {
        let root = std::env::temp_dir().join(format!("dl-full-replacement-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let partial = part_path(&path);
        let url = "https://example.invalid/video";
        std::fs::write(&partial, b"old").unwrap();
        save_verified_length(&partial, url, 3, 6, &Some(r#""v1""#.into()));
        let size = resume_with(&path, url, |start, _| {
            assert_eq!(start, 3);
            Ok((200, b"new".to_vec(), 3, Some(r#""v2""#.into())))
        })
        .unwrap();
        assert_eq!(size, 3);
        assert_eq!(std::fs::read(&path).unwrap(), b"new");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn active_download_excludes_writes_and_removal_for_same_destination() {
        let root = std::env::temp_dir().join(format!("dl-guard-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let target = media_path(&root, "clip").unwrap();
        let guard = DownloadGuard::acquire(&target).unwrap();
        assert!(
            resume_with(&target, "https://example.invalid/clip", |_, _| {
                panic!("another writer must not start");
            })
            .is_err()
        );
        assert!(crate::storage::remove_download(&root, "clip").is_err());
        assert!(DownloadGuard::acquire(&media_path(&root, "other").unwrap()).is_ok());
        drop(guard);
        assert!(DownloadGuard::acquire(&target).is_ok());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn download_paths_do_not_alias_other_files_in_the_same_root() {
        let root = std::env::temp_dir().join(format!("dl-alias-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let other = root.join("settings.json");
        std::fs::write(&other, b"settings").unwrap();
        std::os::unix::fs::symlink(&other, root.join("clip.mp4")).unwrap();
        assert!(media_path(&root, "clip").is_err());
        assert!(crate::storage::remove_download(&root, "clip").is_err());
        assert_eq!(std::fs::read(&other).unwrap(), b"settings");
        std::fs::remove_dir_all(root).unwrap();
    }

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

    // A 416 is completion only when local bytes match the origin's total, or
    // when all bytes were written this session (unknown total but proven EOF).
    #[test]
    fn a_416_completes_only_when_local_length_matches_remote_total() {
        assert_eq!(
            decide_416(3 * 1024, 3 * 1024, 0),
            Range416Decision::Complete
        );
        // Local file longer than the shortened remote resource: stale, restart.
        assert_eq!(decide_416(5 * 1024, 3 * 1024, 0), Range416Decision::Restart);
        // Local file shorter than the remote total: incomplete, restart.
        assert_eq!(decide_416(2 * 1024, 3 * 1024, 0), Range416Decision::Restart);
        // Unknown total, bytes written this session: a 416 is the true EOF.
        assert_eq!(decide_416(3 * 1024, 0, 0), Range416Decision::Complete);
        // Offset zero refused: nothing to restart from, fail.
        assert_eq!(decide_416(0, 0, 0), Range416Decision::Fail);
        assert_eq!(decide_416(0, 3 * 1024, 0), Range416Decision::Fail);
    }

    // A stale file is salvaged by one restart; a second inconsistent 416 must
    // fail rather than delete-and-refetch forever.
    #[test]
    fn only_one_automatic_restart_is_allowed() {
        assert!(may_restart(0));
        assert!(!may_restart(MAX_416_RESTARTS));
        assert!(!may_restart(MAX_416_RESTARTS + 1));
    }

    // An untrusted prefix must be discarded before any range is appended —
    // otherwise a request-limit save would bless mixed bytes as verified.
    #[test]
    fn untrusted_prefix_is_discarded_while_verified_prefix_is_reused() {
        let root = std::env::temp_dir().join(format!("prefix-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&root);
        let path = confined_path(&root, "clip.mp4").unwrap();

        // No file at all: start from zero, nothing to trust.
        assert_eq!(
            reusable_prefix(&path, "https://a.example/v").unwrap(),
            (0, 0, None)
        );

        // A file with no matching sidecar is foreign/untrusted: it is deleted
        // and the next call starts from zero.
        std::fs::write(&path, b"foreign-bytes").unwrap();
        assert_eq!(
            reusable_prefix(&path, "https://a.example/v").unwrap(),
            (0, 0, None)
        );
        assert!(!path.exists());

        // A file whose sidecar matches this URL and length is app-verified and
        // reused only when the next response confirms its restored ETag.
        std::fs::write(&path, b"verified-bytes").unwrap();
        let tag = Some(r#""v1""#.to_string());
        save_verified_length(&path, "https://a.example/v", 14, 0, &tag);
        let (len, total, restored_tag) = reusable_prefix(&path, "https://a.example/v").unwrap();
        assert_eq!((len, total), (14, 0));
        assert_eq!(restored_tag, tag);

        clear_verified_length(&path);
        let _ = std::fs::remove_dir_all(&root);
    }

    // A sidecar restores trust across calls only for the same URL and byte
    // length. A foreign or edited file must never be treated as verified.
    #[test]
    fn resume_sidecar_trusts_only_matching_url_and_length() {
        let root = std::env::temp_dir().join(format!("sidecar-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&root);
        let path = confined_path(&root, "movie.mp4").unwrap();
        std::fs::write(&path, b"0123456789").unwrap();

        // No sidecar: existing bytes are untrusted.
        assert_eq!(verified_length(&path, "https://a.example/v"), None);

        // Old sidecars carry no total and must fail closed on retry.
        std::fs::write(
            resume_sidecar(&path),
            format!(r#"{} 10 "etag-1""#, url_fingerprint("https://a.example/v")),
        )
        .unwrap();
        assert_eq!(verified_length(&path, "https://a.example/v"), None);

        let tag = Some(r#""etag-1""#.to_string());
        save_verified_length(&path, "https://a.example/v", 10, 20, &tag);
        // Right URL, length and version: trusted across calls with its ETag.
        assert_eq!(
            verified_length(&path, "https://a.example/v"),
            Some((10, 20, tag.clone()))
        );
        // Different URL at the same length: not trusted (source changed).
        assert_eq!(verified_length(&path, "https://b.example/v"), None);

        // File edited after the sidecar was written: length mismatch, untrusted.
        std::fs::write(&path, b"0123456789AB").unwrap();
        assert_eq!(verified_length(&path, "https://a.example/v"), None);

        clear_verified_length(&path);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn interrupted_replacement_keeps_old_copy_and_only_resumes_matching_etag() {
        for (case, next_tag) in [
            ("same", Some(r#""v1""#)),
            ("changed", Some(r#""v2""#)),
            ("missing", None),
        ] {
            let root =
                std::env::temp_dir().join(format!("dl-replace-{}-{case}", std::process::id()));
            std::fs::create_dir_all(&root).unwrap();
            let path = media_path(&root, "clip").unwrap();
            std::fs::write(&path, b"previous copy").unwrap();
            let url = "https://example.invalid/clip";
            let v1 = Some(r#""v1""#.to_owned());
            let result = resume_with(&path, url, |start, _| match start {
                0 => Ok((206, b"abc".to_vec(), 0, v1.clone())),
                3 => Err(CoreError::Network("interrupted".into())),
                _ => panic!("unexpected request offset: {start}"),
            });
            assert!(result.is_err());
            assert_eq!(std::fs::read(&path).unwrap(), b"previous copy");

            let mut offsets = Vec::new();
            let len = resume_with(&path, url, |start, _| {
                offsets.push(start);
                match start {
                    3 => Ok((416, vec![], 3, next_tag.map(str::to_owned))),
                    0 => Ok((200, b"new".to_vec(), 0, None)),
                    _ => panic!("unexpected request offset: {start}"),
                }
            })
            .unwrap();
            assert_eq!(len, 3);
            if next_tag == v1.as_deref() {
                assert_eq!(offsets, [3]);
                assert_eq!(std::fs::read(&path).unwrap(), b"abc");
            } else {
                assert_eq!(offsets, [3, 0]);
                assert_eq!(std::fs::read(&path).unwrap(), b"new");
            }
            assert!(!resume_sidecar(&part_path(&path)).exists());
            assert!(!part_path(&path).exists());
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn unknown_length_416_cannot_complete_below_previously_reported_total() {
        let root = std::env::temp_dir().join(format!("dl-total-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = media_path(&root, "clip").unwrap();
        let mut offsets = Vec::new();
        let result = resume_with(&path, "https://example.invalid/clip", |start, _| {
            offsets.push(start);
            match start {
                0 => Ok((206, b"abc".to_vec(), 6, None)),
                3 => Ok((416, Vec::new(), 0, None)),
                _ => panic!("unexpected request offset: {start}"),
            }
        });
        assert!(result.is_err());
        assert_eq!(offsets, [0, 3, 0, 3]);
        assert!(!path.exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn retry_does_not_publish_a_prefix_under_inconsistent_416() {
        for reported_total in [0, 3] {
            let root = std::env::temp_dir().join(format!(
                "dl-retry-total-{}-{reported_total}",
                std::process::id()
            ));
            std::fs::create_dir_all(&root).unwrap();
            let path = media_path(&root, "clip").unwrap();
            std::fs::write(&path, b"original").unwrap();
            let url = "https://example.invalid/clip";
            let tag = Some(r#""v1""#.to_owned());
            assert!(resume_with(&path, url, |start, _| match start {
                0 => Ok((206, b"abc".to_vec(), 6, tag.clone())),
                3 => Err(CoreError::Network("interrupted".into())),
                _ => panic!("unexpected offset: {start}"),
            })
            .is_err());

            let mut offsets = Vec::new();
            let len = resume_with(&path, url, |start, _| {
                offsets.push(start);
                match start {
                    3 => Ok((416, vec![], reported_total, tag.clone())),
                    0 => {
                        assert_eq!(std::fs::read(&path).unwrap(), b"original");
                        Ok((200, b"abcdef".to_vec(), 0, None))
                    }
                    _ => panic!("unexpected offset: {start}"),
                }
            })
            .unwrap();
            assert_eq!(offsets, [3, 0]);
            assert_eq!(len, 6);
            assert_eq!(std::fs::read(&path).unwrap(), b"abcdef");
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn retry_appends_a_206_only_when_its_etag_matches() {
        for has_etag in [true, false] {
            let root = std::env::temp_dir()
                .join(format!("dl-retry-206-{}-{has_etag}", std::process::id()));
            std::fs::create_dir_all(&root).unwrap();
            let path = media_path(&root, "clip").unwrap();
            let url = "https://example.invalid/clip";
            let tag = Some(r#""v1""#.to_owned());
            assert!(resume_with(&path, url, |start, _| match start {
                0 => Ok((206, b"abc".to_vec(), 6, tag.clone())),
                3 => Err(CoreError::Network("interrupted".into())),
                _ => panic!("unexpected offset: {start}"),
            })
            .is_err());

            let len = resume_with(&path, url, |start, _| match start {
                3 if has_etag => Ok((206, b"def".to_vec(), 0, tag.clone())),
                3 => Ok((206, b"bad".to_vec(), 6, None)),
                0 if !has_etag => Ok((200, b"abcdef".to_vec(), 0, None)),
                _ => panic!("unexpected offset: {start}"),
            })
            .unwrap();
            assert_eq!(len, 6);
            assert_eq!(std::fs::read(&path).unwrap(), b"abcdef");
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn missing_partial_and_user_removal_retire_checkpoints() {
        let root = std::env::temp_dir().join(format!("dl-remove-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let final_path = media_path(&root, "clip").unwrap();
        let partial = part_path(&final_path);
        let marker = resume_sidecar(&partial);
        let url = "https://example.invalid/clip";
        let v1 = Some(r#""v1""#.to_owned());
        save_verified_length(&partial, url, 3, 0, &v1);
        assert!(marker.exists());
        assert_eq!(reusable_prefix(&partial, url).unwrap(), (0, 0, None));
        assert!(!marker.exists());

        std::fs::write(&final_path, b"complete").unwrap();
        std::fs::write(&partial, b"new").unwrap();
        save_verified_length(&partial, url, 3, 0, &v1);
        let legacy_marker = final_path.with_file_name(".clip.mp4.resume");
        std::fs::write(&legacy_marker, b"obsolete").unwrap();
        crate::storage::remove_download(&root, "clip").unwrap();
        for path in [final_path, partial, marker, legacy_marker] {
            assert!(!path.exists(), "{path:?} survived removal");
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    // A short 206 must not end the download while Content-Range reports more.
    #[test]
    fn short_206_does_not_end_download_while_total_reports_more_bytes() {
        // 1 MiB body out of an 8 MiB request, total 3 MiB: keep going.
        assert!(!reached_total(1024 * 1024, 3 * 1024 * 1024));
        // Reached the authoritative total: done.
        assert!(reached_total(3 * 1024 * 1024, 3 * 1024 * 1024));
        // Unknown total: never conclude from a short body; the caller keeps
        // requesting until a 416 proves EOF.
        assert!(!reached_total(1024 * 1024, 0));
        assert!(!reached_total(CHUNK, 0));
    }
}
