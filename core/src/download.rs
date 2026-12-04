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
    confined_path(root, &name)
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

fn decide_416(cursor: u64, total: u64, written_from_zero: bool) -> Range416Decision {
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
    } else if written_from_zero {
        // Unknown total, but every byte up to `cursor` came from this session's
        // 206 responses, so a 416 at `cursor` is the true EOF.
        Range416Decision::Complete
    } else {
        // Unknown total with reused stale bytes: cannot trust them.
        Range416Decision::Restart
    }
}

/// Whether an authoritative Content-Range total says the download is done.
/// A short body is never an EOF signal on its own: an origin may legally cap
/// each 206 below the requested window while more bytes remain. When the total
/// is unknown the caller keeps requesting until the origin answers 416.
fn reached_total(cursor: u64, total: u64) -> bool {
    total > 0 && cursor >= total
}

/// Whether another restart after an inconsistent 416 is allowed. Extracted so
/// the "salvage stale file once, then fail" policy is directly testable.
fn may_restart(restarts: u32) -> bool {
    restarts < MAX_416_RESTARTS
}

/// Download one https resource into `root/<safe name>`. Existing bytes are
/// reused: a Range request is sent for the remainder. Returns total size.
/// Version marker carried in the sidecar: the ETag from the first range
/// response. An origin that swaps the resource under the same URL usually
/// changes the ETag, so a same-length replacement no longer passes as a
/// resume — instead it restarts from zero. `None` origins fall back to the
/// URL+length check (they expose no version to compare).
type VersionTag = Option<String>;
type RangeReply = (u16, Vec<u8>, u64, VersionTag);

/// Save the resume boundary together with the remote version the bytes came
/// from. Keeping the ETag prevents an unchanged-length resource swap from
/// being blessed as a completed download.
fn save_verified_length(path: &Path, url: &str, len: u64, version: &VersionTag) {
    let fp = url_fingerprint(url);
    let body = match version {
        Some(tag) => format!("{} {} {}", fp, len, tag),
        None => format!("{} {}", fp, len),
    };
    let _ = std::fs::write(resume_sidecar(path), body);
}

static ACTIVE_DOWNLOADS: LazyLock<Mutex<HashSet<PathBuf>>> =
    LazyLock::new(|| Mutex::new(HashSet::new()));

struct DownloadReservation(PathBuf);

impl DownloadReservation {
    fn acquire(path: &Path) -> Result<Self> {
        let mut active = ACTIVE_DOWNLOADS.lock().unwrap_or_else(|e| e.into_inner());
        if !active.insert(path.to_owned()) {
            return Err(CoreError::Storage("download already in progress".into()));
        }
        Ok(Self(path.to_owned()))
    }
}

impl Drop for DownloadReservation {
    fn drop(&mut self) {
        ACTIVE_DOWNLOADS
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&self.0);
    }
}

/// Download one https resource into `root/<safe name>`. The download is built
/// in a sibling `.part` file and renamed onto the final path only on success:
/// a retry of an already-complete item can therefore never delete the good
/// copy before the replacement is fully written. Existing `.part` bytes are
/// reused only when a matching sidecar proves they came from this URL and
/// remote version.
pub fn resume_download(root: &Path, title: &str, url: &str, allowed: &[String]) -> Result<u64> {
    if !net::is_allowed_url(url, allowed) {
        return Err(CoreError::HostNotAllowed(url.to_string()));
    }
    let final_path = media_path(root, title)?;
    download_to(&final_path, url, |start, end| {
        net::fetch_range(url, allowed, start, end)
    })
}

fn download_to(
    final_path: &Path,
    url: &str,
    mut fetch: impl FnMut(u64, u64) -> Result<RangeReply>,
) -> Result<u64> {
    let _reservation = DownloadReservation::acquire(final_path)?;
    let path = part_path(final_path);
    let (existing, trusted, initial_version) = reusable_prefix(&path, url)?;
    let mut file = OpenOptions::new().create(true).append(true).open(&path)?;
    let mut cursor = existing;
    // Every byte in [0, cursor) is app-verified: written this call or covered
    // by a matching sidecar. An empty file or a verified resume both qualify;
    // an untrusted prefix was already discarded by reusable_prefix().
    let mut written_from_zero = existing == 0 || trusted;
    let mut version: VersionTag = initial_version;
    // Bound the loop: an origin dribbling tiny 206 bodies, or flip-flopping on
    // range metadata, cannot keep the download alive without limit. A restart
    // is permitted once, to salvage a stale file, then any further mismatch
    // fails instead of deleting and refetching forever.
    let mut restarts = 0u32;
    let mut requests = 0u32;
    loop {
        requests = requests.saturating_add(1);
        if requests > MAX_RANGE_REQUESTS {
            // Keep the partial file: the budget bounds ONE call, not the whole
            // download. Deleting here would restart a large media file from zero
            // on the next call and hit the same ceiling again forever. Every
            // byte on disk came from allowlisted, verified range responses, so
            // resuming from the existing length is safe. Persist that verified
            // boundary so the next call trusts these bytes across the call.
            save_verified_length(&path, url, cursor, &version);
            drop(file);
            return Err(CoreError::Network("too many range requests".into()));
        }
        let end = cursor.saturating_add(CHUNK).saturating_sub(1);
        let fetched = fetch(cursor, end);
        let (status, bytes, total, etag) = match fetched {
            Ok(f) => f,
            Err(e) => {
                // A transport failure after verified bytes must preserve those
                // bytes' resume boundary. Otherwise the next call discards a
                // trusted prefix and refetches from zero forever on a flaky
                // origin. Offset zero has nothing worth saving.
                if cursor > 0 {
                    save_verified_length(&path, url, cursor, &version);
                }
                drop(file);
                return Err(e);
            }
        };
        // First authoritative ETag pins the version for the whole download. A
        // later response disagreeing means the resource changed mid-download:
        // restart instead of splicing two versions into one file.
        // A full 200 replaces the prefix, so it needs no version match.
        if matches!(status, 206 | 416) && version.is_some() && etag != version {
            if !may_restart(restarts) {
                drop(file);
                let _ = std::fs::remove_file(&path);
                clear_verified_length(&path);
                return Err(CoreError::Network(
                    "remote resource version could not be verified during download".into(),
                ));
            }
            restarts += 1;
            drop(file);
            std::fs::remove_file(&path)?;
            clear_verified_length(&path);
            version = None;
            file = OpenOptions::new().create(true).append(true).open(&path)?;
            cursor = 0;
            written_from_zero = true;
            continue;
        }
        match status {
            416 => match decide_416(cursor, total, written_from_zero) {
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
                    // Local length disagrees with the current remote total (or
                    // unknown total with reused bytes): discard and restart —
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
                    version = None;
                    written_from_zero = true;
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
                if bytes.is_empty() {
                    break;
                }
                if version.is_none() {
                    version = etag;
                }
                file.write_all(&bytes)?;
                cursor += bytes.len() as u64;
                if reached_total(cursor, total) {
                    break;
                }
                // No authoritative total: a short body is NOT proof of EOF.
                // Keep requesting until the origin answers 416, which our
                // written_from_zero flag then interprets as the real end.
            }
            other => {
                drop(file);
                let _ = std::fs::remove_file(&path);
                clear_verified_length(&path);
                return Err(CoreError::Network(format!("unexpected status {other}")));
            }
        }
    }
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
fn reusable_prefix(path: &Path, url: &str) -> Result<(u64, bool, VersionTag)> {
    if !path.exists() {
        return Ok((0, false, None));
    }
    match verified_length(path, url) {
        Some((len, version)) => Ok((len, true, version)),
        None => {
            drop(std::fs::remove_file(path));
            clear_verified_length(path);
            Ok((0, false, None))
        }
    }
}

/// Sidecar next to a download: the byte count this app verified for a given
/// URL. It lets a partial file resume trust across calls, so an unknown-total
/// origin can be completed over several budget-bounded calls. The URL digest
/// prevents a file from being trusted after the source URL changes.
fn resume_sidecar(path: &Path) -> std::path::PathBuf {
    let mut p = path.to_path_buf();
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("download");
    p.set_file_name(format!(".{}.resume", name));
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

/// A sidecar is trusted only if it parses to (`fingerprint`, `len`[, `etag`])
/// AND the media file currently holds exactly `len` bytes. Any mismatch means
/// the bytes may be foreign, so they are treated as untrusted and restarted.
/// The optional ETag identifies the remote version those bytes came from.
fn verified_length(path: &Path, url: &str) -> Option<(u64, VersionTag)> {
    let raw = std::fs::read_to_string(resume_sidecar(path)).ok()?;
    let mut parts = raw.trim().splitn(3, ' ');
    let fingerprint = parts.next()?;
    let len: u64 = parts.next()?.parse().ok()?;
    let version = parts.next().filter(|v| !v.is_empty()).map(str::to_string);
    if fingerprint != url_fingerprint(url) {
        return None;
    }
    let actual = fs_metadata_len(path).ok()?;
    if actual == len {
        Some((len, version))
    } else {
        None
    }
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

    #[test]
    fn untagged_range_or_eof_restarts_a_tagged_download() {
        let root = std::env::temp_dir().join(format!("download-version-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let url = "https://media.example.invalid/video";
        for status in [206, 416] {
            let path = root.join(format!("{status}.mp4"));
            let mut replies = [
                (0, (206, b"old".to_vec(), 6, Some("v1".into()))),
                (
                    3,
                    (
                        status,
                        if status == 416 {
                            vec![]
                        } else {
                            b"bad".to_vec()
                        },
                        if status == 416 { 3 } else { 6 },
                        None,
                    ),
                ),
                (0, (200, b"replacement".to_vec(), 0, None)),
            ]
            .into_iter();
            let len = download_to(&path, url, |start, _| {
                let (expected, reply) = replies.next().expect("unexpected range request");
                assert_eq!(start, expected);
                Ok(reply)
            })
            .unwrap();
            assert_eq!(len, 11);
            assert_eq!(std::fs::read(path).unwrap(), b"replacement");
            assert!(replies.next().is_none());
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn matching_ranges_resume_and_full_responses_replace_the_prefix() {
        let root = std::env::temp_dir().join(format!("download-resume-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let url = "https://media.example.invalid/video";
        for (status, tag, expected) in [
            (206, "v1", b"oldnew".as_slice()),
            (200, "v2", b"new".as_slice()),
        ] {
            let path = root.join(format!("{status}.mp4"));
            let part = part_path(&path);
            std::fs::write(&part, b"old").unwrap();
            save_verified_length(&part, url, 3, &Some("v1".into()));
            let len = download_to(&path, url, |start, _| {
                assert_eq!(start, 3);
                Ok((status, b"new".to_vec(), 6, Some(tag.into())))
            })
            .unwrap();
            assert_eq!(len, expected.len() as u64);
            assert_eq!(std::fs::read(path).unwrap(), expected);
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn active_target_rejects_duplicate_but_allows_a_later_download() {
        let root =
            std::env::temp_dir().join(format!("download-reservation-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let other = root.join("other.mp4");
        let url = "https://media.example.invalid/video";
        let reply = |_, _| Ok((200, b"body".to_vec(), 0, None));
        download_to(&path, url, |start, end| {
            assert!(matches!(
                download_to(&path, url, |_, _| panic!("duplicate must not fetch")),
                Err(CoreError::Storage(_)),
            ));
            assert_eq!(download_to(&other, url, reply).unwrap(), 4);
            reply(start, end)
        })
        .unwrap();
        assert_eq!(download_to(&path, url, reply).unwrap(), 4);
        assert_eq!(std::fs::read(path).unwrap(), b"body");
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
            decide_416(3 * 1024, 3 * 1024, false),
            Range416Decision::Complete
        );
        // Local file longer than the shortened remote resource: stale, restart.
        assert_eq!(
            decide_416(5 * 1024, 3 * 1024, false),
            Range416Decision::Restart
        );
        // Local file shorter than the remote total: incomplete, restart.
        assert_eq!(
            decide_416(2 * 1024, 3 * 1024, false),
            Range416Decision::Restart
        );
        // Unknown total, bytes written this session: a 416 is the true EOF.
        assert_eq!(decide_416(3 * 1024, 0, true), Range416Decision::Complete);
        // Unknown total over reused bytes: cannot trust, restart.
        assert_eq!(decide_416(3 * 1024, 0, false), Range416Decision::Restart);
        // Offset zero refused: nothing to restart from, fail.
        assert_eq!(decide_416(0, 0, true), Range416Decision::Fail);
        assert_eq!(decide_416(0, 3 * 1024, false), Range416Decision::Fail);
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
            (0, false, None)
        );

        // A file with no matching sidecar is foreign/untrusted: it is deleted
        // and the next call starts from zero.
        std::fs::write(&path, b"foreign-bytes").unwrap();
        assert_eq!(
            reusable_prefix(&path, "https://a.example/v").unwrap(),
            (0, false, None)
        );
        assert!(!path.exists());

        // A file whose sidecar matches this URL and length is app-verified and
        // reused; written_from_zero must then be true so an unknown-total 416
        // can complete it. Its ETag version is restored too.
        std::fs::write(&path, b"verified-bytes").unwrap();
        let tag = Some("v1".to_string());
        save_verified_length(&path, "https://a.example/v", 14, &tag);
        let (len, trusted, restored_tag) = reusable_prefix(&path, "https://a.example/v").unwrap();
        assert_eq!((len, trusted), (14, true));
        assert_eq!(restored_tag, tag);
        assert!(len == 0 || trusted); // written_from_zero invariant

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

        let tag = Some("etag-1".to_string());
        save_verified_length(&path, "https://a.example/v", 10, &tag);
        // Right URL, length and version: trusted across calls with its ETag.
        assert_eq!(
            verified_length(&path, "https://a.example/v"),
            Some((10, tag.clone()))
        );
        // Different URL at the same length: not trusted (source changed).
        assert_eq!(verified_length(&path, "https://b.example/v"), None);

        // File edited after the sidecar was written: length mismatch, untrusted.
        std::fs::write(&path, b"0123456789AB").unwrap();
        assert_eq!(verified_length(&path, "https://a.example/v"), None);

        clear_verified_length(&path);
        let _ = std::fs::remove_dir_all(&root);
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
