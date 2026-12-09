//! Resumable downloads. Names are sanitized into a confined directory, and
//! range requests are issued only to hosts already in the network allowlist.

use crate::error::{CoreError, Result};
use crate::net;
mod quota;
use crate::sanitize::clean_text;
use crate::storage::confined_path;
use quota::Quota;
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

pub(crate) fn managed_staging_key(key: &str) -> bool {
    key.strip_prefix("dl_").is_some_and(|hex| {
        hex.len() == 48
            && hex
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    })
}

static ACTIVE_DOWNLOADS: LazyLock<Mutex<HashSet<PathBuf>>> = LazyLock::new(Mutex::default);

pub(crate) struct DownloadGuard<'a>(&'a Path);

impl<'a> DownloadGuard<'a> {
    pub(crate) fn acquire(path: &'a Path) -> Result<Self> {
        let mut active = ACTIVE_DOWNLOADS
            .lock()
            .map_err(|_| CoreError::Storage("download lock unavailable".into()))?;
        if !active.insert(path.to_path_buf()) {
            return Err(CoreError::Storage("download already in progress".into()));
        }
        Ok(Self(path))
    }
}

impl DownloadGuard<'_> {
    pub(crate) fn remove_guarded_files(&self) -> Result<()> {
        let partial = part_path(self.0);
        remove_if_present(&resume_sidecar(&partial))?;
        remove_if_present(&resume_sidecar(self.0))?;
        remove_if_present(&partial)?;
        remove_if_present(self.0)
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
    /// Local bytes are proven complete: an authoritative total matches cursor.
    Complete,
    /// A 416 with no authoritative total and a restored prefix. A matching
    /// ETag proves only the representation, not that the prefix spans the
    /// whole resource. Keep the checkpoint; do not publish from this.
    Unverified,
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
        // No authoritative total and a restored prefix: the version matches,
        // but a 416 alone cannot prove the prefix covers the whole resource.
        Range416Decision::Unverified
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

// Allow a full response header field plus the SHA-256 and numeric fields.
const MAX_CHECKPOINT_BYTES: u64 = 100 * 1024 + 128;

fn save_verified_length(path: &Path, url: &str, len: u64, total: u64, version: &VersionTag) {
    if let Some(tag) = version {
        let body = format!("{} {len} {total} {tag}", url_fingerprint(url));
        if body.len() as u64 <= MAX_CHECKPOINT_BYTES {
            let _ = std::fs::write(resume_sidecar(path), body);
        }
    }
}

/// Download one https resource into `root/<safe name>`. The download is built
/// in a sibling `.part` file and renamed onto the final path only on success:
/// a retry of an already-complete item can therefore never delete the good
/// copy before the replacement is fully written. Existing `.part` bytes are
/// reused only when a matching sidecar proves they came from this URL and
/// remote version.
pub fn resume_download(root: &Path, title: &str, url: &str, allowed: &[String]) -> Result<u64> {
    resume_download_in(
        root,
        title,
        url,
        allowed,
        &mut Unrestricted,
        |_| Ok(()),
        None,
    )
}

/// The host can revoke between operations. Persistence holds the same guard
/// as revocation; the network request never holds it across blocking I/O.
pub(crate) trait DownloadAccess {
    fn check(&mut self) -> Result<()>;
    fn lock(&mut self) -> Result<impl Drop + '_>;
}

pub(crate) struct Unrestricted;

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

#[cfg(feature = "jni-bridge")]
pub(crate) fn resume_managed_download(
    root: &Path,
    title: &str,
    url: &str,
    allowed: &[String],
    access: &mut impl DownloadAccess,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    resume_download_in(
        root,
        title,
        url,
        allowed,
        access,
        publish,
        Some(&Quota::managed(root)),
    )
}

fn resume_download_in(
    root: &Path,
    title: &str,
    url: &str,
    allowed: &[String],
    access: &mut impl DownloadAccess,
    publish: impl FnOnce(u64) -> Result<()>,
    quota: Option<&Quota>,
) -> Result<u64> {
    if !net::is_allowed_url(url, allowed) {
        return Err(CoreError::HostNotAllowed("download source".into()));
    }
    // media_path may create the parent directory.
    let final_path = {
        let _permit = access.lock()?;
        media_path(root, title)?
    };
    resume_with_quota(
        &final_path,
        url,
        access,
        |start, end, access| net::fetch_download_range(url, allowed, start, end, || access.check()),
        |file, access| {
            let response = net::open_full_download(url, allowed, || access.check())?;
            let length = net::full_response_length(&response)?;
            copy_full_response_with_quota(
                response.into_reader(),
                Some(length),
                file,
                access,
                full_fallback_cap(quota),
                quota,
            )
        },
        publish,
        quota,
    )
}

// Managed downloads already have a process-wide disk quota and free-space
// floor. Full-response streaming uses that disk bound instead of the range
// buffer cap; callers without managed quota keep the existing 16 MiB limit.
fn full_fallback_cap(quota: Option<&Quota>) -> u64 {
    quota.map_or(net::RANGE_READ_CAP, |quota| quota.limit)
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

#[cfg(test)]
fn resume_authorized_with<A: DownloadAccess>(
    final_path: &Path,
    url: &str,
    access: &mut A,
    fetch: impl FnMut(u64, u64, &mut A) -> Result<net::DownloadRange>,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    resume_authorized_with_fallback(
        final_path,
        url,
        access,
        fetch,
        |_, _| {
            Err(CoreError::Network(
                "full response unavailable in mock".into(),
            ))
        },
        publish,
    )
}

#[cfg(test)]
fn resume_authorized_with_fallback<A: DownloadAccess>(
    final_path: &Path,
    url: &str,
    access: &mut A,
    fetch: impl FnMut(u64, u64, &mut A) -> Result<net::DownloadRange>,
    fetch_full: impl FnMut(&mut File, &mut A) -> Result<u64>,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    resume_with_quota(final_path, url, access, fetch, fetch_full, publish, None)
}

fn resume_with_quota<A: DownloadAccess>(
    final_path: &Path,
    url: &str,
    access: &mut A,
    mut fetch: impl FnMut(u64, u64, &mut A) -> Result<net::DownloadRange>,
    mut fetch_full: impl FnMut(&mut File, &mut A) -> Result<u64>,
    publish: impl FnOnce(u64) -> Result<()>,
    quota: Option<&Quota>,
) -> Result<u64> {
    let _guard = DownloadGuard::acquire(final_path)?;
    let setup_permit = access.lock()?;
    let mut setup_lock = quota.map(Quota::lock).transpose()?;
    let path = part_path(final_path);
    for sibling in [&path, &resume_sidecar(&path)] {
        if sibling.symlink_metadata().is_ok_and(|m| m.is_symlink()) {
            return Err(CoreError::Storage(
                "download workspace cannot be a symlink".into(),
            ));
        }
    }
    let (existing, mut expected_total, initial_version) = reusable_prefix(&path, url)?;
    if let Some((q, guard)) = quota.zip(setup_lock.as_mut()) {
        q.reclaim_complete_staging(guard, final_path)?;
        q.admit(guard, 0)?;
    }
    let mut file = OpenOptions::new().create(true).append(true).open(&path)?;
    let mut cursor = existing;
    let mut version = initial_version;
    drop(setup_lock);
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
            Err(CoreError::FullMediaResponseTooLarge) if quota.is_some() => {
                // The server ignored Range. A full response must replace, never
                // append to, a previously verified prefix.
                if cursor > 0 {
                    drop(file);
                    let (stage, file) = quota::open_full_staging(final_path)?;
                    drop(_permit);
                    return stage.run(file, |temp, file| {
                        finish_full_fallback(
                            file,
                            temp,
                            final_path,
                            access,
                            &mut fetch_full,
                            |length| publish_replacing_prefix(&path, length, publish),
                            quota,
                        )
                    });
                }
                drop(_permit);
                return finish_full_fallback(
                    file,
                    &path,
                    final_path,
                    access,
                    &mut fetch_full,
                    publish,
                    quota,
                );
            }
            Err(CoreError::FullMediaResponseTooLarge) => {
                // A complete response starts at zero; retrying this prefix would
                // keep requesting an offset the server has already ignored.
                drop(file);
                remove_if_present(&resume_sidecar(&path))?;
                remove_if_present(&path)?;
                return Err(CoreError::FullMediaResponseTooLarge);
            }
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
        let mut disk = quota.map(Quota::lock).transpose()?;
        // Only ranges for the same representation may extend or complete an
        // existing prefix. A full 200 replaces it and needs no comparison.
        if cursor == 0 {
            version = etag.clone();
        } else if matches!(status, 206 | 416) && etag != version {
            if !may_restart(restarts) {
                drop(file);
                remove_if_present(&resume_sidecar(&path))?;
                remove_if_present(&path)?;
                return Err(CoreError::Network(
                    "remote resource version changed during download".into(),
                ));
            }
            restarts += 1;
            drop(file);
            remove_if_present(&resume_sidecar(&path))?;
            remove_if_present(&path)?;
            version = None;
            file = OpenOptions::new().create(true).append(true).open(&path)?;
            cursor = 0;
            expected_total = 0;
            continue;
        }
        if total > 0 && expected_total > 0 && total != expected_total && status == 206 {
            // Contradictory metadata invalidates this prefix even when the
            // origin repeats the ETag. A user retry must not resume it.
            drop(file);
            remove_if_present(&resume_sidecar(&path))?;
            remove_if_present(&path)?;
            return Err(CoreError::Network(
                "resource length changed during download".into(),
            ));
        }
        // A single complete 206 is self-consistent; otherwise an untagged
        // response cannot be combined safely with later responses.
        if cursor == 0
            && status == 206
            && etag.is_none()
            && !(total > 0 && total == bytes.len() as u64)
        {
            drop(disk);
            drop(_permit);
            return finish_full_fallback(
                file,
                &path,
                final_path,
                access,
                &mut fetch_full,
                publish,
                quota,
            );
        }
        // A restart discards a proven stale prefix before estimating the new
        // representation. Recheck space on the response that will write bytes.
        if let Some((q, guard)) = quota.zip(disk.as_mut()) {
            let growth = match status {
                200 => bytes.len() as u64,
                206 => total.saturating_sub(cursor).max(bytes.len() as u64),
                _ => 0,
            };
            if growth > 0 {
                let checkpoint = version.as_ref().filter(|_| status == 206).map_or(0, |tag| {
                    let next = cursor.saturating_add(bytes.len() as u64);
                    let total = total.max(expected_total);
                    if reached_total(next, total) {
                        return 0;
                    }
                    // SHA-256 hex, three spaces, two decimal lengths and the ETag.
                    67 + next.to_string().len() as u64
                        + total.to_string().len() as u64
                        + tag.len() as u64
                });
                q.admit_with_checkpoint(
                    guard,
                    &mut quota::StreamBudget::default(),
                    growth,
                    bytes.len() as u64,
                    checkpoint,
                )?;
            }
        }
        match status {
            416 => match decide_416(cursor, total, expected_total) {
                Range416Decision::Complete => {
                    return finalize_download(file, &path, final_path, cursor, publish)
                }
                Range416Decision::Unverified => {
                    // A matching ETag says nothing about the prefix length.
                    // Verify a complete GET in separate staging so a short or
                    // interrupted response cannot consume the checkpoint.
                    save_verified_length(&path, url, cursor, expected_total, &version);
                    drop(file);
                    let (stage, file) = quota::open_full_staging(final_path)?;
                    drop(disk);
                    drop(_permit);
                    return stage.run(file, |temp, file| {
                        finish_full_fallback(
                            file,
                            temp,
                            final_path,
                            access,
                            &mut fetch_full,
                            |length| publish_replacing_prefix(&path, length, publish),
                            quota,
                        )
                    });
                }
                Range416Decision::Fail => {
                    drop(file);
                    remove_if_present(&resume_sidecar(&path))?;
                    remove_if_present(&path)?;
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
                        remove_if_present(&resume_sidecar(&path))?;
                        remove_if_present(&path)?;
                        return Err(CoreError::Network(
                            "range metadata inconsistent after restart".into(),
                        ));
                    }
                    restarts += 1;
                    drop(file);
                    remove_if_present(&resume_sidecar(&path))?;
                    remove_if_present(&path)?;
                    file = OpenOptions::new().create(true).append(true).open(&path)?;
                    cursor = 0;
                    expected_total = 0;
                    version = None;
                }
            },
            200 => {
                // The origin ignored Range: bytes is the full body from zero.
                // The shared media reader already verified EOF within its budget.
                if quota.is_some() && cursor > 0 {
                    // Stage a complete 200 separately: an ENOSPC after preflight
                    // must not erase the existing verified prefix or its marker.
                    drop(file);
                    return quota::stage_full(final_path, &bytes, |length| {
                        publish_replacing_prefix(&path, length, publish)
                    });
                }
                drop(file);
                remove_if_present(&resume_sidecar(&path))?;
                remove_if_present(&path)?;
                file = OpenOptions::new().create(true).append(true).open(&path)?;
                cursor = 0;
                file.write_all(&bytes)?;
                cursor += bytes.len() as u64;
                return finalize_download(file, &path, final_path, cursor, publish);
            }
            206 => {
                // The old marker describes exactly cursor bytes. It stays valid
                // if a short OS write has to be rolled back before publication.
                let effective_total = if total > 0 { total } else { expected_total };
                if let Some(next_cursor) = cursor.checked_add(bytes.len() as u64) {
                    if effective_total > 0 && next_cursor > effective_total {
                        // Reject before touching the file or its checkpoint:
                        // otherwise a truncated .part with an outdated marker
                        // would destroy a still-recoverable verified prefix.
                        drop(file);
                        return Err(CoreError::Network("range exceeded resource length".into()));
                    }
                } else {
                    drop(file);
                    return Err(CoreError::Network("range length overflow".into()));
                }
                if let Err(error) = file.write_all(&bytes) {
                    file.set_len(cursor)?;
                    return Err(error.into());
                }
                cursor += bytes.len() as u64;
                if total > 0 {
                    expected_total = total;
                }
                if reached_total(cursor, expected_total) {
                    return finalize_download(file, &path, final_path, cursor, publish);
                }
                // Checkpoint the verified prefix while revocation is excluded.
                // An in-flight next range may be revoked before it returns.
                save_verified_length(&path, url, cursor, expected_total, &version);
                // No authoritative total: a short body is NOT proof of EOF.
                // Keep requesting until a consistent 416 establishes EOF.
            }
            other => {
                drop(file);
                remove_if_present(&resume_sidecar(&path))?;
                remove_if_present(&path)?;
                return Err(CoreError::Network(format!("unexpected status {other}")));
            }
        }
    }
}

fn publish_replacing_prefix(
    path: &Path,
    length: u64,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<()> {
    publish(length)?;
    // The index already owns the new media. Retiring old scratch files
    // cannot roll back publication or turn it into a failed download.
    let _ = remove_if_present(&resume_sidecar(path));
    let _ = remove_if_present(path);
    Ok(())
}

// Full bodies stream to disk in bounded buffers. The revocation monitor is
fn finish_full_fallback<A: DownloadAccess>(
    mut file: File,
    path: &Path,
    final_path: &Path,
    access: &mut A,
    fetch_full: &mut impl FnMut(&mut File, &mut A) -> Result<u64>,
    publish: impl FnOnce(u64) -> Result<()>,
    quota: Option<&Quota>,
) -> Result<u64> {
    let error = match fetch_full(&mut file, access) {
        Ok(length) => match access.lock() {
            Ok(_permit) => {
                let _disk = quota.map(Quota::lock).transpose()?;
                let mut renamed = false;
                let result = finalize_download(file, path, final_path, length, |len| {
                    renamed = true;
                    publish(len)
                });
                // A full response has no resumable checkpoint. Keep the quota
                // lock through cleanup. Once renamed, index publication may
                // already be visible; only recovery may retire that generation.
                if result.is_err() && !renamed {
                    remove_if_present(&resume_sidecar(path))?;
                    remove_if_present(path)?;
                }
                return result;
            }
            Err(error) => error,
        },
        Err(error) => error,
    };
    drop(file);
    let _disk = quota.map(Quota::lock).transpose()?;
    remove_if_present(&resume_sidecar(path))?;
    remove_if_present(path)?;
    Err(error)
}

// held only while mutating the private staging file, never across a read.
#[cfg(test)]
fn copy_full_response<A: DownloadAccess>(
    reader: impl Read,
    declared: Option<u64>,
    file: &mut File,
    access: &mut A,
    max: u64,
) -> Result<u64> {
    copy_full_response_with_quota(reader, declared, file, access, max, None)
}

fn copy_full_response_with_quota<A: DownloadAccess>(
    mut reader: impl Read,
    declared: Option<u64>,
    file: &mut File,
    access: &mut A,
    max: u64,
    quota: Option<&Quota>,
) -> Result<u64> {
    if declared.is_some_and(|n| n > max) {
        return Err(CoreError::FullMediaResponseTooLarge);
    }
    let mut budget = quota::StreamBudget::default();
    let mut total = 0u64;
    let mut chunk = [0u8; 64 * 1024];
    loop {
        access.check()?;
        let n = reader
            .read(&mut chunk)
            .map_err(|_| CoreError::Network("full media read failed".into()))?;
        access.check()?;
        if n == 0 {
            break;
        }
        total = total
            .checked_add(n as u64)
            .filter(|&n| n <= max)
            .ok_or(CoreError::FullMediaResponseTooLarge)?;
        let _permit = access.lock()?;
        let mut disk = quota.map(Quota::lock).transpose()?;
        if let Some((q, guard)) = quota.zip(disk.as_mut()) {
            q.admit_block(
                guard,
                &mut budget,
                declared
                    .unwrap_or(total)
                    .saturating_sub(total - n as u64)
                    .max(n as u64),
                n as u64,
            )?;
        }
        file.write_all(&chunk[..n])?;
    }
    if declared.is_some_and(|len| len != total) {
        return Err(CoreError::Network("incomplete full media response".into()));
    }
    Ok(total)
}

// Called while the last response's permit is still held. Revocation cannot
// separate the verified final write from publishing the download.
fn finalize_download(
    mut file: File,
    path: &Path,
    final_path: &Path,
    cursor: u64,
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    if cursor == 0 {
        return Err(CoreError::Network("empty download".into()));
    }
    file.flush()?;
    drop(file);
    // Completion clears the resume marker: a finished file needs no sidecar,
    // and verify_file() can validate it independently. Clear it on the .part
    // path — that is where the sidecar was written throughout this call.
    // Publish atomically: the final path switches from the old copy to the
    // complete new one in a single rename. A concurrent reader sees either the
    // whole previous file or the whole new file, never a partial replacement.
    std::fs::rename(path, final_path)?;
    clear_verified_length(path);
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
    // Keep a verified pair intact during admission and network I/O. The append
    // or replacement branch invalidates it immediately before changing bytes.
    match trusted {
        Some(checkpoint) => Ok(checkpoint),
        None => {
            remove_if_present(&resume_sidecar(path))?;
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
    let raw =
        crate::storage::read_bounded_file(&resume_sidecar(path), MAX_CHECKPOINT_BYTES).ok()??;
    let raw = std::str::from_utf8(&raw).ok()?;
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
    remove_files_after(root, title, || Ok(()))
}

/// Hold the destination guard across the index commit and unlink so a legacy
/// writer cannot replace the file between those operations.
pub(crate) fn remove_files_after(
    root: &Path,
    title: &str,
    before_remove: impl FnOnce() -> Result<()>,
) -> Result<()> {
    let final_path = media_path(root, title)?;
    let guard = DownloadGuard::acquire(&final_path)?;
    before_remove()?;
    guard.remove_guarded_files()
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

/// Non-blocking variant for read-only library validation (e.g. `list`). A
/// media path with no writer holding a FIFO open must never stall the caller:
/// `list` runs under the offline index lock, so a blocking open would freeze
/// playback, publication and deletion for every other record too. The
/// descriptor is checked to be a regular file before any read is attempted,
/// so an anomalous entry is skipped without consuming a queued byte.
pub fn verify_file_nonblocking(root: &Path, title: &str) -> Result<u64> {
    let path = media_path(root, title)?;
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let mut file = options.open(&path)?;
    // Inspect the opened descriptor, not the path: the type check must apply
    // to the exact object we will read from, even if the path is raced.
    if !file.metadata()?.is_file() {
        return Err(CoreError::Storage(
            "media path is not a regular file".into(),
        ));
    }
    let mut buf = [0u8; 16];
    let n = file.read(&mut buf)?;
    if n == 0 {
        return Err(CoreError::Storage("empty file".into()));
    }
    file.seek(SeekFrom::End(0))?;
    Ok(file.stream_position()?)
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
        *access.0.lock().unwrap() = false;
        let revoked_again = resume_authorized_with(
            &path,
            "https://example.invalid/clip",
            &mut access,
            |offset, _, access| {
                assert_eq!(offset, 4);
                *access.0.lock().unwrap() = true;
                Err(CoreError::CapabilityDenied("revoked again".into()))
            },
            |_| panic!("revoked request must not publish"),
        );
        assert!(matches!(revoked_again, Err(CoreError::CapabilityDenied(_))));
        let resumed = resume_with(&path, "https://example.invalid/clip", |offset, _| {
            assert_eq!(offset, 4);
            Ok((206, b"rest".to_vec(), 8, Some(r#""v1""#.into())))
        })
        .unwrap();
        assert_eq!(resumed, 8);
        assert_eq!(std::fs::read(&path).unwrap(), b"keptrest");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn full_response_requires_unambiguous_declared_length() {
        let known: ureq::Response = "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc"
            .parse()
            .unwrap();
        let chunked: ureq::Response =
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nabc"
                .parse()
                .unwrap();
        let ambiguous: ureq::Response =
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 3\r\n\r\n5\r\nabc"
                .parse()
                .unwrap();
        let close: ureq::Response = "HTTP/1.1 200 OK\r\n\r\nabc".parse().unwrap();
        let compressed: ureq::Response =
            "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 3\r\n\r\nabc"
                .parse()
                .unwrap();
        assert_eq!(net::full_response_length(&known).unwrap(), 3);
        assert!(net::full_response_length(&chunked).is_err());
        assert!(net::full_response_length(&ambiguous).is_err());
        assert!(net::full_response_length(&close).is_err());
        assert!(net::full_response_length(&compressed).is_err());
    }

    #[test]
    fn untagged_partial_uses_one_complete_representation() {
        let root = std::env::temp_dir().join(format!("dl-untagged-full-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        std::fs::write(&path, b"previous").unwrap();
        let mut access = Unrestricted;
        let mut ranges = 0;
        let mut full = 0;
        let len = resume_authorized_with_fallback(
            &path,
            "https://example.invalid/video",
            &mut access,
            |offset, _, _| {
                ranges += 1;
                assert_eq!(offset, 0);
                Ok((206, b"old".to_vec(), 6, None))
            },
            |file, access| {
                full += 1;
                copy_full_response(&b"newnew"[..], Some(6), file, access, 64)
            },
            |_| Ok(()),
        )
        .unwrap();
        assert_eq!((len, ranges, full), (6, 1, 1));
        assert_eq!(std::fs::read(&path).unwrap(), b"newnew");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn untagged_complete_206_needs_no_second_request() {
        let root =
            std::env::temp_dir().join(format!("dl-untagged-complete-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let len = resume_authorized_with_fallback(
            &path,
            "https://example.invalid/video",
            &mut Unrestricted,
            |_, _, _| Ok((206, b"complete".to_vec(), 8, None)),
            |_, _| panic!("complete response requires no fallback"),
            |_| Ok(()),
        )
        .unwrap();
        assert_eq!(len, 8);
        assert_eq!(std::fs::read(&path).unwrap(), b"complete");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn untagged_full_fallback_streams_at_range_buffer_cap() {
        let root = std::env::temp_dir().join(format!("dl-full-stream-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let length = net::RANGE_READ_CAP;
        let len = resume_authorized_with_fallback(
            &path,
            "https://example.invalid/video",
            &mut Unrestricted,
            |_, _, _| Ok((206, b"old".to_vec(), length, None)),
            |file, access| {
                copy_full_response(
                    std::io::repeat(0x5a).take(length),
                    Some(length),
                    file,
                    access,
                    length,
                )
            },
            |_| Ok(()),
        )
        .unwrap();
        assert_eq!(len, length);
        assert_eq!(std::fs::metadata(&path).unwrap().len(), length);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn managed_full_fallback_streams_above_range_cap_without_mixing() {
        let root =
            std::env::temp_dir().join(format!("dl-full-managed-large-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let path = root.join("clip.mp4");
        std::fs::write(&path, b"old").unwrap();
        let length = net::RANGE_READ_CAP + 1024 * 1024;
        let quota = Quota {
            dir: &root,
            limit: length + 10,
            floor: 0,
            block_size: 1,
            free: |_| Ok(u64::MAX),
        };
        let size = resume_with_quota(
            &path,
            "https://example.invalid/video",
            &mut Unrestricted,
            |_, _, _| Ok((206, vec![0xaa], length, None)),
            |file, access| {
                copy_full_response_with_quota(
                    std::io::repeat(0x5a).take(length),
                    Some(length),
                    file,
                    access,
                    full_fallback_cap(Some(&quota)),
                    Some(&quota),
                )
            },
            |_| Ok(()),
            Some(&quota),
        )
        .unwrap();
        assert_eq!(size, length);
        let mut file = File::open(&path).unwrap();
        let mut first = [0u8; 1];
        file.read_exact(&mut first).unwrap();
        assert_eq!(first, [0x5a]);
        assert_eq!(file.metadata().unwrap().len(), length);
        assert_eq!(full_fallback_cap(None), net::RANGE_READ_CAP);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn managed_ignored_range_replaces_prefix_only_with_complete_response() {
        let root = std::env::temp_dir().join(format!("dl-ignored-range-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let path = root.join("clip.mp4");
        std::fs::write(&path, b"old").unwrap();
        let length = net::RANGE_READ_CAP + 1024 * 1024;
        let url = "https://example.invalid/video";
        let part = part_path(&path);
        std::fs::write(&part, b"prefix").unwrap();
        save_verified_length(&part, url, 6, length, &Some(r#""v1""#.into()));
        let quota = Quota {
            dir: &root,
            limit: length + 10,
            floor: 0,
            block_size: 1,
            free: |_| Ok(u64::MAX),
        };
        let result = resume_with_quota(
            &path,
            url,
            &mut Unrestricted,
            |offset, _, _| {
                assert_eq!(offset, 6);
                Err(CoreError::FullMediaResponseTooLarge)
            },
            |file, access| {
                copy_full_response_with_quota(
                    std::io::repeat(0x5a).take(length),
                    Some(length),
                    file,
                    access,
                    full_fallback_cap(Some(&quota)),
                    Some(&quota),
                )
            },
            |_| Ok(()),
            Some(&quota),
        )
        .unwrap();
        assert_eq!(result, length);
        assert_eq!(std::fs::metadata(&path).unwrap().len(), length);
        assert_eq!(std::fs::read(&path).unwrap()[0], 0x5a);
        assert!(!part.exists());
        assert!(!resume_sidecar(&part).exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn failed_managed_ignored_range_keeps_old_file_and_verified_prefix() {
        // Eleven bytes fit old playable bytes + full response, but not when
        // counting the verified prefix too. Sixteen bytes reach body reading.
        for quota_limit in [11_u64, 16] {
            let root = std::env::temp_dir().join(format!(
                "dl-ignored-range-failed-{}-{quota_limit}",
                std::process::id()
            ));
            std::fs::create_dir(&root).unwrap();
            let path = root.join("clip.mp4");
            std::fs::write(&path, b"old").unwrap();
            let part = part_path(&path);
            std::fs::write(&part, b"x").unwrap();
            let url = "https://example.invalid/video";
            save_verified_length(&part, url, 1, 8, &Some(r#""v1""#.into()));
            let quota = Quota {
                dir: &root,
                limit: quota_limit,
                floor: 0,
                block_size: 1,
                free: |_| Ok(u64::MAX),
            };
            let result = resume_with_quota(
                &path,
                url,
                &mut Unrestricted,
                |offset, _, _| {
                    assert_eq!(offset, 1);
                    Err(CoreError::FullMediaResponseTooLarge)
                },
                |file, access| {
                    copy_full_response_with_quota(
                        &b"short"[..],
                        Some(8),
                        file,
                        access,
                        full_fallback_cap(Some(&quota)),
                        Some(&quota),
                    )
                },
                |_| panic!("incomplete data published"),
                Some(&quota),
            );
            if quota_limit == 11 {
                assert!(matches!(result, Err(CoreError::DownloadStorageLimit)));
            } else {
                assert!(matches!(result, Err(CoreError::Network(_))));
            }
            assert_eq!(std::fs::read(&path).unwrap(), b"old");
            assert_eq!(std::fs::read(&part).unwrap(), b"x");
            assert_eq!(verified_length(&part, url).unwrap().0, 1);
            assert_eq!(std::fs::read_dir(&root).unwrap().count(), 3);
            let size = resume_with_quota(
                &path,
                url,
                &mut Unrestricted,
                |offset, _, _| {
                    assert_eq!(offset, 1);
                    Ok((206, b"1234567".to_vec(), 8, Some(r#""v1""#.into())))
                },
                |_, _| panic!("strong ETag range should resume"),
                |_| Ok(()),
                Some(&quota),
            )
            .unwrap();
            assert_eq!(size, 8);
            assert_eq!(std::fs::read(&path).unwrap(), b"x1234567");
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn full_fallback_interruption_or_limit_never_replaces_previous_file() {
        for (body, declared, max) in [(&b"partial"[..], Some(8), 64), (&b"oversize"[..], None, 7)] {
            let root =
                std::env::temp_dir().join(format!("dl-full-reject-{}-{max}", std::process::id()));
            std::fs::create_dir_all(&root).unwrap();
            let path = root.join("clip.mp4");
            std::fs::write(&path, b"previous").unwrap();
            let result = resume_authorized_with_fallback(
                &path,
                "https://example.invalid/video",
                &mut Unrestricted,
                |_, _, _| Ok((206, b"old".to_vec(), 6, None)),
                |file, access| copy_full_response(body, declared, file, access, max),
                |_| panic!("incomplete transfer published"),
            );
            assert!(result.is_err());
            assert_eq!(std::fs::read(&path).unwrap(), b"previous");
            assert!(!resume_sidecar(&part_path(&path)).exists());
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn revocation_during_full_body_read_prevents_writing_and_publication() {
        struct Access(std::rc::Rc<std::cell::Cell<bool>>);
        impl DownloadAccess for Access {
            fn check(&mut self) -> Result<()> {
                if self.0.get() {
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
        struct RevokeOnRead(std::rc::Rc<std::cell::Cell<bool>>);
        impl Read for RevokeOnRead {
            fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
                out[0] = b'x';
                self.0.set(true);
                Ok(1)
            }
        }
        let root = std::env::temp_dir().join(format!("dl-full-revoke-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let mut access = Access(std::rc::Rc::new(std::cell::Cell::new(false)));
        let result = resume_authorized_with_fallback(
            &path,
            "https://example.invalid/video",
            &mut access,
            |_, _, _| Ok((206, b"old".to_vec(), 6, None)),
            |file, access| {
                let reader = RevokeOnRead(access.0.clone());
                copy_full_response(reader, None, file, access, 64)
            },
            |_| panic!("revoked transfer published"),
        );
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert!(!path.exists());
        assert!(!part_path(&path).exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn published_replacement_is_successful_even_if_prefix_checkpoint_cannot_be_removed() {
        let root = std::env::temp_dir().join(format!("prefix-cleanup-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let partial = root.join("movie.mp4.part");
        let checkpoint = resume_sidecar(&partial);
        std::fs::create_dir(&checkpoint).unwrap();
        std::fs::write(&partial, b"old").unwrap();
        let record = root.join("published");
        let result = publish_replacing_prefix(&partial, 8, |_| {
            std::fs::write(&record, b"complete")?;
            Ok(())
        });
        assert!(result.is_ok());
        assert_eq!(std::fs::read(record).unwrap(), b"complete");
        assert!(!partial.exists());
        assert!(checkpoint.is_dir());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn full_fallback_retires_only_unpublished_staging_after_finalize_failure() {
        for before_rename in [true, false] {
            let root = std::env::temp_dir().join(format!(
                "full-publish-fail-{}-{before_rename}",
                std::process::id()
            ));
            std::fs::create_dir_all(&root).unwrap();
            let final_path = root.join("movie.mp4");
            let part = part_path(&final_path);
            if before_rename {
                std::fs::create_dir(&final_path).unwrap();
            }
            let file = File::create(&part).unwrap();
            let mut called = false;
            let result = finish_full_fallback(
                file,
                &part,
                &final_path,
                &mut Unrestricted,
                &mut |file, _| {
                    file.write_all(b"complete")?;
                    Ok(8)
                },
                |_| {
                    called = true;
                    Err(CoreError::Storage("index error".into()))
                },
                None,
            );
            assert!(result.is_err());
            assert!(!part.exists());
            assert_eq!(called, !before_rename);
            if before_rename {
                assert!(final_path.is_dir());
            } else {
                assert_eq!(std::fs::read(&final_path).unwrap(), b"complete");
            }
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn revoked_full_fallback_discards_staging_after_first_write_or_before_publish() {
        struct Access(std::rc::Rc<std::cell::Cell<bool>>);
        impl DownloadAccess for Access {
            fn check(&mut self) -> Result<()> {
                if self.0.get() {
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
        struct RevokeAfterFirstRead {
            revoked: std::rc::Rc<std::cell::Cell<bool>>,
            reads: u8,
        }
        impl Read for RevokeAfterFirstRead {
            fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
                self.reads += 1;
                if self.reads == 1 {
                    out[..3].copy_from_slice(b"new");
                    Ok(3)
                } else {
                    self.revoked.set(true);
                    Ok(0)
                }
            }
        }
        for after_eof in [false, true] {
            let root = std::env::temp_dir().join(format!(
                "dl-full-revoke-written-{}-{after_eof}",
                std::process::id()
            ));
            std::fs::create_dir_all(&root).unwrap();
            let path = root.join("clip.mp4");
            let part = part_path(&path);
            std::fs::write(&path, b"previous copy").unwrap();
            let other = part_path(&root.join("other.mp4"));
            std::fs::write(&other, b"safe").unwrap();
            save_verified_length(
                &other,
                "https://example.invalid/other",
                4,
                8,
                &Some("\"other\"".into()),
            );
            let quota = Quota {
                dir: &root,
                limit: 20,
                floor: 0,
                block_size: 1,
                free: |_| Ok(100),
            };
            let mut access = Access(std::rc::Rc::new(std::cell::Cell::new(false)));
            let result = resume_with_quota(
                &path,
                "https://example.invalid/video",
                &mut access,
                |_, _, _| Ok((206, b"old".to_vec(), 6, None)),
                |file, access| {
                    let result = if after_eof {
                        copy_full_response(&b"new"[..], Some(3), file, access, 64)
                    } else {
                        let reader = RevokeAfterFirstRead {
                            revoked: access.0.clone(),
                            reads: 0,
                        };
                        copy_full_response(reader, None, file, access, 64)
                    };
                    assert_eq!(std::fs::read(&part).unwrap(), b"new");
                    access.0.set(true);
                    result
                },
                |_| panic!("revoked transfer published"),
                Some(&quota),
            );
            assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
            assert_eq!(std::fs::read(&path).unwrap(), b"previous copy");
            assert!(!part.exists());
            assert!(!resume_sidecar(&part).exists());
            assert_eq!(std::fs::read(&other).unwrap(), b"safe");
            assert!(verified_length(&other, "https://example.invalid/other").is_some());
            let mut disk = quota.lock().unwrap();
            quota.admit(&mut disk, 3).unwrap();
            drop(disk);
            access.0.set(false);
            let retry = resume_with_quota(
                &path,
                "https://example.invalid/video",
                &mut access,
                |_, _, _| Ok((206, b"old".to_vec(), 6, None)),
                |file, access| copy_full_response(&b"new"[..], Some(3), file, access, 64),
                |_| Ok(()),
                Some(&quota),
            )
            .unwrap();
            assert_eq!(retry, 3);
            assert_eq!(std::fs::read(&path).unwrap(), b"new");
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn completion_uses_the_final_response_permit_without_reacquiring() {
        struct SingleResponseAccess {
            range_arrived: bool,
            locks_after_response: u32,
        }
        impl DownloadAccess for SingleResponseAccess {
            fn check(&mut self) -> Result<()> {
                Ok(())
            }

            fn lock(&mut self) -> Result<impl Drop + '_> {
                if self.range_arrived {
                    self.locks_after_response += 1;
                    if self.locks_after_response > 1 {
                        return Err(CoreError::CapabilityDenied(
                            "revoked after first release".into(),
                        ));
                    }
                }
                Ok(Unrestricted)
            }
        }

        let root = std::env::temp_dir().join(format!("dl-final-permit-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let mut access = SingleResponseAccess {
            range_arrived: false,
            locks_after_response: 0,
        };
        let mut total = None;
        let result = resume_authorized_with(
            &path,
            "https://example.invalid/clip",
            &mut access,
            |offset, _, access| {
                assert_eq!(offset, 0);
                access.range_arrived = true;
                Ok((206, b"done".to_vec(), 4, Some(r#""v1""#.into())))
            },
            |len| {
                total = Some(len);
                Ok(())
            },
        )
        .unwrap();
        assert_eq!(result, 4);
        assert_eq!(total, Some(4));
        assert_eq!(access.locks_after_response, 1);
        assert_eq!(std::fs::read(&path).unwrap(), b"done");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn oversized_full_response_retires_only_the_partial_copy() {
        let root = std::env::temp_dir().join(format!("dl-full-overflow-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("clip.mp4");
        let url = "https://example.invalid/clip";
        std::fs::write(&path, b"previous").unwrap();
        let mut offsets = Vec::new();
        let err = resume_with(&path, url, |start, _| {
            offsets.push(start);
            if start == 0 {
                Ok((206, b"head".to_vec(), 8, Some(r#""v1""#.into())))
            } else {
                Err(CoreError::FullMediaResponseTooLarge)
            }
        });
        assert!(matches!(err, Err(CoreError::FullMediaResponseTooLarge)));
        assert_eq!(offsets, [0, 4]);
        assert_eq!(std::fs::read(&path).unwrap(), b"previous");
        assert!(!resume_sidecar(&part_path(&path)).exists());
        resume_with(&path, url, |start, _| {
            assert_eq!(start, 0);
            Ok((206, b"replacement".to_vec(), 11, Some(r#""v2""#.into())))
        })
        .unwrap();
        assert_eq!(std::fs::read(&path).unwrap(), b"replacement");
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
    fn restart_preserves_partial_when_checkpoint_cannot_be_removed() {
        for status in [200, 206, 416] {
            let root = std::env::temp_dir()
                .join(format!("dl-marker-unlink-{}-{status}", std::process::id()));
            std::fs::create_dir_all(&root).unwrap();
            let path = root.join("clip.mp4");
            let partial = part_path(&path);
            let url = "https://example.invalid/video";
            std::fs::write(&path, b"complete").unwrap();
            std::fs::write(&partial, b"old").unwrap();
            let old_tag = Some(r#""v1""#.to_owned());
            save_verified_length(&partial, url, 3, 6, &old_tag);
            let marker = resume_sidecar(&partial);
            let result = resume_with(&path, url, |start, _| {
                assert_eq!(start, 3);
                // Simulate an unlink failure after admission, while retaining a
                // readable checkpoint during the initial resume check.
                std::fs::remove_file(&marker).unwrap();
                std::fs::create_dir(&marker).unwrap();
                let tag = if status == 416 {
                    old_tag.clone()
                } else {
                    Some(r#""v2""#.to_owned())
                };
                Ok((status, b"new".to_vec(), 4, tag))
            });
            assert!(result.is_err());
            assert_eq!(std::fs::read(&partial).unwrap(), b"old");
            assert_eq!(std::fs::read(&path).unwrap(), b"complete");
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn busy_replacement_cannot_delete_the_published_generation() {
        let root = std::env::temp_dir().join(format!("busy-delete-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let dir = crate::offline::prepare(&root).unwrap();
        let key = format!("dl_{}", "1".repeat(48));
        let record = crate::model::DownloadRecord {
            storage_key: key.clone(),
            total: 3,
            ..Default::default()
        };
        let stage = media_path(&dir, &key).unwrap();
        std::fs::write(&stage, b"old").unwrap();
        crate::offline::publish(&root, &dir, record).unwrap();
        let saved = crate::storage::load_downloads(&root).unwrap().remove(0);
        let guard = DownloadGuard::acquire(&stage).unwrap();
        assert!(crate::offline::remove(&root, &key).is_err());
        assert_eq!(
            std::fs::read(crate::offline::open_record(&root, &saved).unwrap()).unwrap(),
            b"old"
        );
        drop(guard);
        assert!(crate::offline::remove(&root, &key).unwrap().is_empty());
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
    fn inconsistent_total_invalidates_checkpoint_without_replacing_playable_copy() {
        let root = std::env::temp_dir().join(format!("conflicting-total-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let final_path = root.join("item.mp4");
        let part = part_path(&final_path);
        let url = "https://example.invalid/v";
        let tag = Some(r#""stable""#.to_owned());
        std::fs::write(&final_path, b"previous").unwrap();
        std::fs::write(&part, b"old").unwrap();
        save_verified_length(&part, url, 3, 6, &tag);
        let result = resume_authorized_with_fallback(
            &final_path,
            url,
            &mut Unrestricted,
            |start, _, _| {
                assert_eq!(start, 3);
                Ok((206, b"differ".to_vec(), 9, tag.clone()))
            },
            |_, _| panic!("unexpected fallback for a tagged response"),
            |_| panic!("cannot publish conflicting response"),
        );
        assert!(matches!(result, Err(CoreError::Network(_))));
        assert_eq!(std::fs::read(&final_path).unwrap(), b"previous");
        assert!(!resume_sidecar(&part).exists());
        assert!(!part.exists());

        let total = resume_authorized_with_fallback(
            &final_path,
            url,
            &mut Unrestricted,
            |start, _, _| {
                assert_eq!(start, 0);
                Ok((206, b"new".to_vec(), 3, tag.clone()))
            },
            |_, _| panic!("unexpected fallback for a complete response"),
            |_| Ok(()),
        )
        .unwrap();
        assert_eq!(total, 3);
        assert_eq!(std::fs::read(&final_path).unwrap(), b"new");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn managed_retry_reclaims_only_its_unpublished_completed_staging() {
        let root = std::env::temp_dir().join(format!("quota-stage-retry-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let previous = root.join(format!("g{}.mp4", "b".repeat(32)));
        let other = root.join(format!("dl_{}.mp4", "c".repeat(48)));
        let target = root.join(format!("dl_{}.mp4", "a".repeat(48)));
        std::fs::write(&previous, b"old").unwrap();
        std::fs::write(&other, b"other").unwrap();
        let quota = Quota {
            dir: &root,
            limit: 11, // old generation, other key's staging and three new bytes
            floor: 0,
            block_size: 1,
            free: |_| Ok(100),
        };
        let url = "https://example.invalid/video";
        let rejection = resume_with_quota(
            &target,
            url,
            &mut Unrestricted,
            |_, _, _| Ok((200, b"one".to_vec(), 3, None)),
            |_, _| panic!("small complete response already available"),
            |_| {
                Err(CoreError::Storage(
                    "injected publication preflight failure".into(),
                ))
            },
            Some(&quota),
        );
        assert!(matches!(rejection, Err(CoreError::Storage(_))));
        assert_eq!(std::fs::read(&target).unwrap(), b"one");

        // A distinct verified .part can coexist with failed complete staging.
        // It is not reclaimable and still determines the correct next range.
        let partial = part_path(&target);
        std::fs::write(&partial, b"tw").unwrap();
        let etag = Some(r#""current""#.to_owned());
        save_verified_length(&partial, url, 2, 3, &etag);
        let length = resume_with_quota(
            &target,
            url,
            &mut Unrestricted,
            |start, _, _| {
                assert_eq!(start, 2);
                assert!(!target.exists());
                Ok((206, b"o".to_vec(), 3, etag.clone()))
            },
            |_, _| panic!("range response should complete this prefix"),
            |_| Ok(()),
            Some(&quota),
        )
        .unwrap();
        assert_eq!(length, 3);
        assert_eq!(std::fs::read(&target).unwrap(), b"two");
        assert_eq!(std::fs::read(&previous).unwrap(), b"old");
        assert_eq!(std::fs::read(&other).unwrap(), b"other");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn quota_refusal_preserves_playable_copy_and_verified_partial() {
        let url = "https://example.invalid/v";
        for (status, low_space) in [(200, false), (206, false), (206, true)] {
            let root = std::env::temp_dir()
                .join(format!("quota-{}-{status}-{low_space}", std::process::id()));
            std::fs::create_dir(&root).unwrap();
            let path = root.join("item.mp4");
            let part = part_path(&path);
            let tag = Some(r#""v1""#.to_owned());
            std::fs::write(&path, b"previous").unwrap();
            std::fs::write(&part, b"abc").unwrap();
            save_verified_length(&part, url, 3, 9, &tag);
            let quota = Quota {
                dir: &root,
                limit: if low_space { 100 } else { 16 },
                floor: 10,
                block_size: 1,
                free: if low_space { |_| Ok(15) } else { |_| Ok(100) },
            };
            let result = resume_with_quota(
                &path,
                url,
                &mut Unrestricted,
                |start, _, _| {
                    assert_eq!(start, 3);
                    Ok((status, b"123456".to_vec(), 9, tag.clone()))
                },
                |_, _| panic!("unexpected fallback"),
                |_| panic!("publication after refusal"),
                Some(&quota),
            );
            assert!(matches!(result, Err(CoreError::DownloadStorageLimit)));
            assert_eq!(std::fs::read(&path).unwrap(), b"previous");
            assert_eq!(std::fs::read(&part).unwrap(), b"abc");
            assert_eq!(verified_length(&part, url), Some((3, 9, tag)));
            // Once space is available, replace the old tagged prefix via a
            // complete 200 without appending to its representation.
            let quota = Quota {
                limit: 64,
                free: |_| Ok(100),
                ..quota
            };
            resume_with_quota(
                &path,
                url,
                &mut Unrestricted,
                |s, _, _| {
                    assert_eq!(s, 3);
                    Ok((200, b"new".to_vec(), 3, None))
                },
                |_, _| panic!(),
                |_| Ok(()),
                Some(&quota),
            )
            .unwrap();
            assert_eq!(std::fs::read(&path).unwrap(), b"new");
            assert!(!part.exists());
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn admission_reclaims_only_unusable_prefixes_before_checking_space() {
        let url = "https://example.invalid/v";
        for status in [0, 206, 416] {
            let root = std::env::temp_dir().join(format!(
                "quota-prefix-reset-{}-{status}",
                std::process::id()
            ));
            std::fs::create_dir(&root).unwrap();
            let path = root.join("item.mp4");
            let part = part_path(&path);
            std::fs::write(&path, b"previous").unwrap();
            std::fs::write(&part, b"old").unwrap();
            let old_tag = Some(r#""old""#.into());
            let new_tag = Some(r#""new""#.into());
            if status != 0 {
                save_verified_length(&part, url, 3, 6, &old_tag);
            }
            let quota = Quota {
                dir: &root,
                limit: 16,
                floor: 4,
                block_size: 1,
                free: if status == 0 {
                    |dir| {
                        Ok(
                            if dir
                                .join("item.mp4.part")
                                .metadata()
                                .is_ok_and(|m| m.len() > 0)
                            {
                                2
                            } else {
                                100
                            },
                        )
                    }
                } else {
                    |_| Ok(100)
                },
            };
            let mut offsets = vec![];
            let result = resume_with_quota(
                &path,
                url,
                &mut Unrestricted,
                |off, _, _| {
                    offsets.push(off);
                    assert_eq!(std::fs::read(&path).unwrap(), b"previous");
                    if off == 0 {
                        Ok((206, b"latest".to_vec(), 6, new_tag.clone()))
                    } else {
                        Ok((
                            status,
                            if status == 416 {
                                vec![]
                            } else {
                                b"est".to_vec()
                            },
                            6,
                            new_tag.clone(),
                        ))
                    }
                },
                |_, _| panic!(),
                |_| Ok(()),
                Some(&quota),
            )
            .unwrap();
            assert_eq!(result, 6);
            assert_eq!(offsets, if status == 0 { vec![0] } else { vec![3, 0] });
            assert_eq!(std::fs::read(&path).unwrap(), b"latest");
            std::fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn concurrent_payloads_cannot_both_consume_the_last_bytes() {
        let root = std::env::temp_dir().join(format!("quota-concurrent-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let gate = std::sync::Barrier::new(2);
        let quota = Quota {
            dir: &root,
            limit: 10,
            floor: 0,
            block_size: 1,
            free: |_| Ok(100),
        };
        let run = |name| {
            resume_with_quota(
                &root.join(name),
                "x",
                &mut Unrestricted,
                |_, _, _| {
                    gate.wait();
                    Ok((206, vec![0; 6], 6, None))
                },
                |_, _| panic!(),
                |_| Ok(()),
                Some(&quota),
            )
        };
        std::thread::scope(|s| {
            let a = s.spawn(|| run("a.mp4"));
            let b = s.spawn(|| run("b.mp4"));
            let outcomes = [a.join().unwrap(), b.join().unwrap()];
            assert_eq!(outcomes.iter().filter(|r| matches!(r, Ok(6))).count(), 1);
            assert_eq!(
                outcomes
                    .iter()
                    .filter(|r| matches!(r, Err(CoreError::DownloadStorageLimit)))
                    .count(),
                1
            );
        });
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn full_stream_fallback_rechecks_declared_growth_before_writing() {
        let root = std::env::temp_dir().join(format!("quota-full-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let path = root.join("clip.mp4");
        std::fs::write(&path, b"old").unwrap();
        let quota = Quota {
            dir: &root,
            limit: 10,
            floor: 0,
            block_size: 1,
            free: |_| Ok(100),
        };
        let result = resume_with_quota(
            &path,
            "x",
            &mut Unrestricted,
            |_, _, _| Ok((206, vec![0; 1], 2, None)),
            |file, access| {
                copy_full_response_with_quota(
                    &[0u8; 8][..],
                    Some(8),
                    file,
                    access,
                    32,
                    Some(&quota),
                )
            },
            |_| panic!(),
            Some(&quota),
        );
        assert!(matches!(result, Err(CoreError::DownloadStorageLimit)));
        assert_eq!(std::fs::read(&path).unwrap(), b"old");
        assert!(!part_path(&path).exists());
        // A discarded partial response may identify a larger representation.
        // Admit the complete response against the bytes that will be written.
        let length = resume_with_quota(
            &path,
            "x",
            &mut Unrestricted,
            |_, _, _| Ok((206, vec![0; 1], 20, None)),
            |file, access| {
                copy_full_response_with_quota(&b"new"[..], Some(3), file, access, 32, Some(&quota))
            },
            |_| Ok(()),
            Some(&quota),
        )
        .unwrap();
        assert_eq!(length, 3);
        assert_eq!(std::fs::read(&path).unwrap(), b"new");
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn over_limit_library_is_untouched_before_fetch() {
        let root = std::env::temp_dir().join(format!("quota-over-{}", std::process::id()));
        std::fs::create_dir(&root).unwrap();
        let path = root.join("item.mp4");
        std::fs::write(&path, b"old copy").unwrap();
        let quota = Quota {
            dir: &root,
            limit: 4,
            floor: 0,
            block_size: 1,
            free: |_| Ok(100),
        };
        let result = resume_with_quota(
            &path,
            "x",
            &mut Unrestricted,
            |_, _, _| panic!("unnecessary fetch"),
            |_, _| panic!(),
            |_| panic!(),
            Some(&quota),
        );
        assert!(matches!(result, Err(CoreError::DownloadStorageLimit)));
        assert_eq!(verify_file(&root, "item").unwrap(), 8);
        assert!(!part_path(&path).exists());
        remove_files(&root, "item").unwrap();
        std::fs::remove_dir_all(root).unwrap();
    }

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
        // Unknown total, bytes written this session: a 416 alone proves only
        // EOF at the cursor, not that every byte before it was received.
        assert_eq!(decide_416(3 * 1024, 0, 0), Range416Decision::Unverified);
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

        // Even a matching record with only trailing whitespace is not trusted
        // once the physical marker exceeds its read budget.
        let marker = resume_sidecar(&path);
        let mut raw = std::fs::read_to_string(&marker).unwrap();
        raw.push_str(&" ".repeat(MAX_CHECKPOINT_BYTES as usize + 1 - raw.len()));
        std::fs::write(&marker, raw).unwrap();
        assert_eq!(verified_length(&path, "https://a.example/v"), None);
        save_verified_length(&path, "https://a.example/v", 10, 20, &tag);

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
                0 => Ok((206, b"abc".to_vec(), 6, Some(r#""v1""#.into()))),
                3 => Ok((416, Vec::new(), 0, Some(r#""v1""#.into()))),
                _ => panic!("unexpected request offset: {start}"),
            }
        });
        assert!(result.is_err());
        // The preceding 206 supplied a total of six bytes, so retry once from zero.
        assert_eq!(offsets, [0, 3, 0, 3]);
        assert!(!path.exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn unknown_total_416_keeps_prefix_and_checkpoint_without_publishing() {
        let root = std::env::temp_dir().join(format!("dl-416-unverified-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = media_path(&root, "clip").unwrap();
        let url = "https://example.invalid/clip";
        let tag = Some(r#""v1""#.to_owned());
        let mut offsets = Vec::new();
        let mut published = false;
        let result = resume_authorized_with(
            &path,
            url,
            &mut Unrestricted,
            |start, _, _| {
                offsets.push(start);
                match start {
                    // Total is `*`; the checkpoint records an unknown length.
                    0 => Ok((206, b"abc".to_vec(), 0, tag.clone())),
                    3 => Ok((416, Vec::new(), 0, tag.clone())),
                    _ => panic!("unexpected request offset: {start}"),
                }
            },
            |_| {
                published = true;
                Ok(())
            },
        );
        assert!(result.is_err());
        assert_eq!(offsets, [0, 3]);
        assert!(!published);
        assert!(!path.exists());
        let part = part_path(&path);
        assert_eq!(std::fs::read(&part).unwrap(), b"abc");
        assert_eq!(
            verified_length(&part, url),
            Some((3, 0, Some(r#""v1""#.to_owned())))
        );
        // The next attempt can validate the complete response without fetching
        // the prefix again. A short full response still preserves that prefix.
        for declared in [5, 4] {
            let mut full_calls = 0;
            let result = resume_authorized_with_fallback(
                &path,
                url,
                &mut Unrestricted,
                |start, _, _| {
                    assert_eq!(start, 3);
                    Ok((416, Vec::new(), 0, tag.clone()))
                },
                |file, access| {
                    full_calls += 1;
                    copy_full_response(&b"abcd"[..], Some(declared), file, access, 16)
                },
                |_| Ok(()),
            );
            assert_eq!(full_calls, 1);
            if declared == 5 {
                assert!(result.is_err());
                assert_eq!(std::fs::read(&part).unwrap(), b"abc");
                assert_eq!(verified_length(&part, url), Some((3, 0, tag.clone())));
            } else {
                assert_eq!(result.unwrap(), 4);
                assert_eq!(std::fs::read(&path).unwrap(), b"abcd");
            }
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn overlong_206_is_rejected_before_it_touches_verified_prefix() {
        let root = std::env::temp_dir().join(format!("dl-long-206-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = media_path(&root, "clip").unwrap();
        let url = "https://example.invalid/clip";
        let tag = Some(r#""v1""#.to_owned());
        assert!(resume_with(&path, url, |start, _| match start {
            0 => Ok((206, b"abcdefgh".to_vec(), 10, tag.clone())),
            8 => Ok((206, b"jklm".to_vec(), 0, tag.clone())),
            _ => panic!("unexpected offset: {start}"),
        })
        .is_err());

        let part = part_path(&path);
        assert_eq!(std::fs::read(&part).unwrap(), b"abcdefgh");
        assert_eq!(
            verified_length(&part, url),
            Some((8, 10, Some(r#""v1""#.to_owned())))
        );

        let len = resume_with(&path, url, |start, _| match start {
            // Only the remaining two bytes now complete the same version.
            8 => Ok((206, b"ij".to_vec(), 10, tag.clone())),
            _ => panic!("unexpected offset: {start}"),
        })
        .unwrap();
        assert_eq!(len, 10);
        assert_eq!(std::fs::read(&path).unwrap(), b"abcdefghij");
        assert!(!part.exists());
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
