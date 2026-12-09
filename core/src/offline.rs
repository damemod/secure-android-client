//! Stage resumable bytes separately, then publish an immutable file and its index.
//! No previous playable path is ever reused for a replacement.
use crate::{download, model::DownloadRecord, storage, CoreError, Result};
use std::{
    collections::{BTreeSet, HashSet},
    fs::{self, File},
    path::{Path, PathBuf},
    sync::{LazyLock, Mutex},
};

#[cfg(any(target_os = "android", target_os = "linux"))]
mod staging_cleanup;

#[cfg(any(target_os = "android", target_os = "linux"))]
pub use staging_cleanup::discard_unindexed_staging;

#[derive(Default, Debug, PartialEq, Eq, serde::Serialize)]
pub struct StagingCleanup {
    pub keys_cleared: usize,
    pub keys_not_cleared: usize,
    pub scan_incomplete: bool,
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub fn discard_unindexed_staging(_: &Path) -> Result<StagingCleanup> {
    Ok(StagingCleanup {
        scan_incomplete: true,
        ..StagingCleanup::default()
    })
}

static PREPARED: LazyLock<Mutex<HashSet<PathBuf>>> = LazyLock::new(Mutex::default);
static INDEX: Mutex<()> = Mutex::new(());
fn invalid() -> CoreError {
    CoreError::Storage("offline record unavailable".into())
}

fn named_file(value: &str, prefix: char) -> bool {
    value.len() == 33
        && value.starts_with(prefix)
        && value.as_bytes()[1..]
            .iter()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(b))
}
fn valid_generation(value: &str) -> bool {
    named_file(value, 'g')
}
fn directory(root: &Path) -> Result<PathBuf> {
    let path = root.join("offline-media");
    if path.symlink_metadata().is_ok_and(|m| m.is_symlink()) {
        return Err(invalid());
    }
    storage::confined_path(root, "offline-media")
}

// Unlike immutable generations, legacy media shares the application root with
// unrelated files. Only a name witnessed in the index may enter this journal.
const LEGACY_RETIREMENTS: &str = "offline-retirements.json";
// A complete generation that could not be indexed must survive a cold sweep.
// The journal records the file and its record so the next call can republish
// without downloading again; the index lock makes this update atomic with the
// index write it accompanies.
const UNPUBLISHED_GENERATIONS: &str = "offline-unpublished.json";

fn journal_path(root: &Path) -> Result<PathBuf> {
    if root
        .join(LEGACY_RETIREMENTS)
        .symlink_metadata()
        .is_ok_and(|m| m.is_symlink())
    {
        return Err(invalid());
    }
    storage::confined_path(root, LEGACY_RETIREMENTS)
}

// An unpublished journal entry is the complete generation file plus the
// record needed to publish it again. It is written under the same INDEX lock
// as the index operation it accompanies, and replayed at cold preparation so
// a failed index commit cannot be erased by the orphan sweep. The record is
// persisted so a retry can publish without inventing or redownloading bytes.
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct UnpublishedGeneration {
    generation: String,
    record: DownloadRecord,
    expected: Option<ExpectedDownload>,
}

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
struct ExpectedDownload {
    record: Option<DownloadRecord>,
}

fn unpublished_path(root: &Path) -> Result<PathBuf> {
    if root
        .join(UNPUBLISHED_GENERATIONS)
        .symlink_metadata()
        .is_ok_and(|m| m.is_symlink())
    {
        return Err(invalid());
    }
    storage::confined_path(root, UNPUBLISHED_GENERATIONS)
}

fn read_unpublished(path: &Path) -> Result<Vec<UnpublishedGeneration>> {
    let pending: Option<Vec<UnpublishedGeneration>> = storage::read_json(path)?;
    let Some(pending) = pending else {
        return Ok(Vec::new());
    };
    if pending.len() > 256
        || pending.iter().any(|entry| {
            !valid_generation(&entry.generation)
                || entry.record.generation != entry.generation
                || storage::download_storage_name(&entry.record).is_none()
        })
    {
        return Err(invalid());
    }
    Ok(pending)
}

fn write_unpublished(path: &Path, entries: &[UnpublishedGeneration]) -> Result<()> {
    if entries.is_empty() {
        if path.exists() {
            fs::remove_file(path)?;
            File::open(path.parent().ok_or_else(invalid)?)?.sync_all()?;
        }
        return Ok(());
    }
    storage::write_json(path, entries)
}

fn remember_unpublished(root: &Path, entry: UnpublishedGeneration) -> Result<()> {
    let path = unpublished_path(root)?;
    let mut pending = read_unpublished(&path)?;
    if pending.len() >= 256 {
        return Err(invalid());
    }
    pending.retain(|existing| existing.generation != entry.generation);
    pending.push(entry);
    write_unpublished(&path, &pending)
}

// Called only from cold preparation (before any process path is cached) or
// under INDEX. Never delete a file outside the offline-media directory: a
// journal entry supplied by a corrupt or hostile source is ignored.
fn retry_unpublished(root: &Path, records: &[DownloadRecord]) -> Result<()> {
    let path = unpublished_path(root)?;
    let pending = read_unpublished(&path)?;
    if pending.is_empty() {
        return Ok(());
    }
    let dir = directory(root)?;
    let mut current = records.to_vec();
    let mut remaining = Vec::new();
    for entry in pending {
        if current.contains(&entry.record) {
            continue;
        }
        let Some(expected) = &entry.expected else {
            // Older journals cannot prove the predecessor; retain for recovery.
            remaining.push(entry);
            continue;
        };
        let key = storage::download_storage_name(&entry.record);
        if current
            .iter()
            .find(|r| storage::download_storage_name(r) == key)
            != expected.record.as_ref()
        {
            continue;
        }
        let result = (|| -> Result<()> {
            let length = download::verify_file_nonblocking(&dir, &entry.generation)?;
            if length != entry.record.total {
                return Err(invalid());
            }
            let mut planned = current.clone();
            storage::apply_download_upsert(&mut planned, entry.record.clone())?;
            remember_legacy(
                root,
                legacy_names(&current)
                    .difference(&legacy_names(&planned))
                    .cloned()
                    .collect(),
            )?;
            storage::publish_download_index(root, &planned)?;
            current = planned;
            Ok(())
        })();
        if result.is_err() {
            current = storage::read_downloads(root)?;
            if !current.contains(&entry.record) {
                remaining.push(entry);
            }
        }
    }
    // Persist successful republications before dropping their retry state.
    write_unpublished(&path, &remaining)?;
    Ok(())
}

fn legacy_stem(name: &str) -> String {
    download::safe_folder(&crate::sanitize::clean_text(name, 60))
}

fn legacy_names(records: &[DownloadRecord]) -> BTreeSet<String> {
    records
        .iter()
        .filter(|r| r.generation.is_empty())
        .filter_map(storage::download_storage_name)
        .map(legacy_stem)
        .collect()
}

fn read_legacy_journal(path: &Path) -> Result<Option<BTreeSet<String>>> {
    let pending: Option<BTreeSet<String>> = storage::read_json(path)?;
    if pending.as_ref().is_some_and(|names| {
        names.len() > 4096 || names.iter().any(|name| *name != legacy_stem(name))
    }) {
        return Err(invalid());
    }
    Ok(pending)
}

fn remember_legacy(root: &Path, names: BTreeSet<String>) -> Result<()> {
    if names.is_empty() {
        return Ok(());
    }
    let path = journal_path(root)?;
    let mut pending = read_legacy_journal(&path)?.unwrap_or_default();
    pending.extend(names);
    if pending.len() > 4096 {
        return Err(invalid());
    }
    storage::write_json(&path, &pending)
}

// INDEX (or cold preparation) excludes an index publication during replay.
fn retry_legacy(root: &Path, records: &[DownloadRecord], requested: Option<&str>) -> Result<()> {
    let path = journal_path(root)?;
    let Some(mut pending) = read_legacy_journal(&path)? else {
        return Ok(());
    };
    let live = legacy_names(records);
    let mut first_error = None;
    pending.retain(|name| {
        if live.contains(name) {
            return false;
        }
        match download::remove_files(root, name) {
            Ok(()) => false,
            Err(error) => {
                if requested == Some(name.as_str()) {
                    first_error.get_or_insert(error);
                }
                true
            }
        }
    });
    // Persist unlinks before discarding their retry information.
    File::open(root)?.sync_all()?;
    if pending.is_empty() {
        fs::remove_file(&path)?;
        File::open(root)?.sync_all()?;
    } else {
        storage::write_json(&path, &pending)?;
    }
    first_error.map_or(Ok(()), Err)
}

/// Sweep only on cold open, before any reader or writer in this process has a
/// generation path. An already playing session can reopen its original file.
pub(crate) fn prepare(root: &Path) -> Result<PathBuf> {
    prepare_with_unlink(root, |path| fs::remove_file(path))
}

fn prepare_with_unlink(
    root: &Path,
    mut unlink: impl FnMut(&Path) -> std::io::Result<()>,
) -> Result<PathBuf> {
    let root = root.canonicalize()?;
    let mut prepared = PREPARED.lock().map_err(|_| invalid())?;
    let dir = directory(&root)?;
    if !prepared.contains(&root) {
        // A downgraded client can rewrite downloads.json without `generation`.
        // Restore those references from the head-only ledger before any
        // journal replay or orphan sweep can treat immutable media as garbage.
        let mut records = storage::read_downloads(&root)?;
        if storage::restore_generations(&root, &mut records)? {
            storage::save_downloads(&root, &records)?;
        }
        fs::create_dir_all(&dir)?;
        File::open(&root)?.sync_all()?;
        let _ = retry_legacy(&root, &records, None);
        if let Err(error) = retry_unpublished(&root, &records) {
            // A broken journal cannot take indexed downloads offline; keep the
            // complete generation on disk and retry on the next cold open.
            let _ = error;
        }
        let refreshed = storage::read_downloads(&root)?;
        let pending = unpublished_path(&root)
            .and_then(|p| read_unpublished(&p))
            .map(|rows| {
                rows.into_iter()
                    .map(|r| r.generation)
                    .collect::<BTreeSet<_>>()
            });
        let _ = retry_legacy(&root, &refreshed, None);
        let live: BTreeSet<_> = refreshed.iter().map(|r| r.generation.as_str()).collect();
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            if !entry.file_type()?.is_file() {
                continue;
            }
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("mp4") {
                continue;
            }
            let stem = path
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or_default();
            if (valid_generation(stem)
                && !live.contains(stem)
                && pending.as_ref().is_ok_and(|rows| !rows.contains(stem)))
                || named_file(stem, 'p')
                || (stem.starts_with("dl_") && stem.len() == 51)
            {
                // The index is healthy. An unrelated cleanup failure cannot
                // make indexed files unavailable. Keep its bytes visible to
                // quota and retry the sweep only on a fresh process cold open.
                let _ = unlink(&path);
            }
        }
        prepared.insert(root);
    }
    Ok(dir)
}

#[cfg(any(test, feature = "jni-bridge"))]
pub(crate) fn publish(root: &Path, dir: &Path, record: DownloadRecord) -> Result<()> {
    publish_with(root, dir, record, |records| {
        storage::publish_download_index(root, records)
    })
}

#[cfg(any(test, feature = "jni-bridge"))]
fn publish_with(
    root: &Path,
    dir: &Path,
    record: DownloadRecord,
    commit: impl FnOnce(&[DownloadRecord]) -> Result<()>,
) -> Result<()> {
    publish_with_sync(
        root,
        dir,
        record,
        commit,
        |dir| Ok(File::open(dir)?.sync_all()?),
        |path| fs::remove_file(path),
    )
}

#[cfg(any(test, feature = "jni-bridge"))]
fn publish_with_sync(
    root: &Path,
    dir: &Path,
    mut record: DownloadRecord,
    commit: impl FnOnce(&[DownloadRecord]) -> Result<()>,
    sync: impl FnOnce(&Path) -> Result<()>,
    cleanup: impl FnOnce(&Path) -> std::io::Result<()>,
) -> Result<()> {
    let _guard = INDEX.lock().map_err(|_| invalid())?;
    let key = storage::download_storage_name(&record)
        .filter(|_| !record.storage_key.is_empty())
        .ok_or_else(invalid)?;
    let staged = download::media_path(dir, key)?;
    let file = File::open(&staged)?;
    if file.metadata()?.len() != record.total || record.total == 0 {
        return Err(invalid());
    }
    file.sync_all()?;
    use std::{fs::OpenOptions, io::Read};
    let mut random = [0; 16];
    File::open("/dev/urandom")?.read_exact(&mut random)?;
    record.generation = format!("g{}", hex::encode(random));
    let generation = record.generation.clone();
    let dest = download::media_path(dir, &generation)?;
    // Check and persist retirement intent before consuming complete staging.
    let mut planned = storage::read_downloads(root)?;
    let previous_paths = legacy_names(&planned);
    let previous_generations: BTreeSet<_> = planned
        .iter()
        .filter(|r| valid_generation(&r.generation))
        .map(|r| r.generation.clone())
        .collect();
    let expected = planned
        .iter()
        .find(|r| storage::download_storage_name(r) == storage::download_storage_name(&record))
        .cloned();
    let publication_record = record.clone();
    storage::apply_download_upsert(&mut planned, record)?;
    // Journal only paths that will lose their last reference. Compare the
    // actual path stems to account for different titles sharing a file.
    let retained_paths = legacy_names(&planned);
    let retirements = previous_paths
        .into_iter()
        .filter(|path| !retained_paths.contains(path))
        .collect();
    remember_legacy(root, retirements)?;
    // Reserve an unused name, including across restarts; never replace an older version.
    drop(
        OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&dest)?,
    );
    let before_commit = fs::rename(staged, &dest)
        .map_err(Into::into)
        .and_then(|()| sync(dir));
    if let Err(error) = before_commit {
        // The index has not been touched. Only this publisher could have
        // referenced the name reserved above. Cold sweep retries on failure.
        if cleanup(&dest).is_ok() {
            let _ = File::open(dir).and_then(|directory| directory.sync_all());
        }
        return Err(error);
    }
    // Persist retry state before the commit can fail or the process can exit.
    remember_unpublished(
        root,
        UnpublishedGeneration {
            generation: generation.clone(),
            record: publication_record,
            expected: Some(ExpectedDownload { record: expected }),
        },
    )?;
    commit(&planned)?;
    let journal = unpublished_path(root)?;
    let mut remaining = read_unpublished(&journal)?;
    remaining.retain(|entry| entry.generation != generation);
    write_unpublished(&journal, &remaining)?;
    File::open(root)?.sync_all()?;
    // Already-open sessions retain their file after unlink. Index publication
    // must be durable before retiring generations; cold sweep retries failures.
    if let Ok(current) = storage::read_downloads(root) {
        let live: BTreeSet<_> = current.iter().map(|r| r.generation.as_str()).collect();
        let _ = retry_legacy(root, &current, None);
        for old in previous_generations {
            if !live.contains(old.as_str()) {
                if let Ok(p) = download::media_path(dir, &old) {
                    let _ = fs::remove_file(p);
                }
            }
        }
    }
    Ok(())
}

fn record_location<'a>(root: &Path, record: &'a DownloadRecord) -> Result<(PathBuf, &'a str)> {
    let key = storage::download_storage_name(record).ok_or_else(invalid)?;
    let (dir, name) = if record.generation.is_empty() {
        (root.to_path_buf(), key)
    } else if valid_generation(&record.generation) {
        (directory(root)?, record.generation.as_str())
    } else {
        return Err(invalid());
    };
    Ok((dir, name))
}

fn verified_path_with(root: &Path, record: &DownloadRecord, nonblocking: bool) -> Result<PathBuf> {
    let (dir, name) = record_location(root, record)?;
    let length = if nonblocking {
        download::verify_file_nonblocking(&dir, name)?
    } else {
        download::verify_file(&dir, name)?
    };
    if record.total > 0 && length != record.total {
        return Err(invalid());
    }
    download::media_path(&dir, name)
}

pub(crate) fn verified_path(root: &Path, record: &DownloadRecord) -> Result<PathBuf> {
    verified_path_with(root, record, false)
}

pub(crate) fn list(root: &Path) -> Result<Vec<DownloadRecord>> {
    prepare(root)?;
    let _guard = INDEX.lock().map_err(|_| invalid())?;
    Ok(playable(root, storage::read_downloads(root)?))
}

fn playable(root: &Path, records: Vec<DownloadRecord>) -> Vec<DownloadRecord> {
    records
        .into_iter()
        // Validation runs under INDEX in `list`. Use the non-blocking reader:
        // a media path with no writer holding a FIFO open would otherwise
        // block on open forever and freeze playback, publication and delete.
        // A non-regular or unreadable entry is skipped, other entries remain.
        .filter(|r| verified_path_with(root, r, true).is_ok())
        .collect()
}

pub fn open_record(root: &Path, expected: &DownloadRecord) -> Result<PathBuf> {
    prepare(root)?;
    let _guard = INDEX.lock().map_err(|_| invalid())?;
    if !storage::read_downloads(root)?.contains(expected) {
        return Err(invalid());
    }
    verified_path(root, expected)
}

fn open_read_only_media(path: &Path) -> Result<File> {
    let mut options = std::fs::OpenOptions::new();
    options.read(true);
    // A final path component can change after media_path validates it. Use the
    // target ABI constants, which differ between Linux x86_64 and Android ARM64.
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    Ok(options.open(path)?)
}

/// Open an independent read-only session while the index still authorizes the
/// exact record. The file stays readable after replacement or name removal.
pub fn open_verified_record(root: &Path, expected: &DownloadRecord) -> Result<File> {
    use std::io::{Read, Seek, SeekFrom};

    prepare(root)?;
    let _guard = INDEX.lock().map_err(|_| invalid())?;
    if !storage::read_downloads(root)?.contains(expected) {
        return Err(invalid());
    }
    let (dir, name) = record_location(root, expected)?;
    // Validate containment and use the original final component for O_NOFOLLOW.
    // media_path canonicalizes existing paths, which otherwise follows a raced symlink.
    download::media_path(&dir, name)?;
    let filename = format!(
        "{}.mp4",
        download::safe_folder(&crate::sanitize::clean_text(name, 60))
    );
    let path = dir.join(filename);
    let mut file = open_read_only_media(&path)?;
    let metadata = file.metadata()?;
    if !metadata.is_file()
        || metadata.len() == 0
        || (expected.total > 0 && metadata.len() != expected.total)
    {
        return Err(invalid());
    }
    let mut first = [0u8; 1];
    if file.read(&mut first)? != 1 {
        return Err(invalid());
    }
    file.seek(SeekFrom::Start(0))?;
    Ok(file)
}

pub fn remove(root: &Path, key: &str) -> Result<Vec<DownloadRecord>> {
    remove_with(root, key, None, |records| {
        storage::save_downloads(root, records)
    })
}

/// Remove the selected library record. A retry must not remove a replacement
/// that now has the same storage name, or staging that has no indexed owner.
pub fn remove_record(root: &Path, record: &DownloadRecord) -> Result<Vec<DownloadRecord>> {
    let key = storage::download_storage_name(record).ok_or_else(invalid)?;
    remove_with(root, key, Some(record), |records| {
        storage::save_downloads(root, records)
    })
}

/// Explicitly discard a partial download with no managed library record.
pub fn remove_unindexed_staging(root: &Path, key: &str) -> Result<()> {
    if !download::managed_staging_key(key) {
        return Err(invalid());
    }
    let dir = prepare(root)?;
    let _guard = INDEX.lock().map_err(|_| invalid())?;
    if storage::read_downloads(root)?
        .iter()
        .any(|record| record.storage_key == key)
    {
        return Err(invalid());
    }
    download::remove_files(&dir, key)?;
    File::open(&dir)?.sync_all()?;
    Ok(())
}

fn remove_with(
    root: &Path,
    key: &str,
    expected: Option<&DownloadRecord>,
    commit: impl FnOnce(&[DownloadRecord]) -> Result<()>,
) -> Result<Vec<DownloadRecord>> {
    let dir = prepare(root)?;
    let _guard = INDEX.lock().map_err(|_| invalid())?;
    let mut records = storage::read_downloads(root)?;
    let matches = |record: &DownloadRecord| {
        storage::download_storage_name(record) == Some(key)
            && expected.is_none_or(|expected| record == expected)
    };
    let old = records.iter().find(|record| matches(record)).cloned();
    // Only managed storage keys own staging names in offline-media. A
    // legacy title (or a generation name supplied as a key) never does.
    let staged_path = if download::managed_staging_key(key)
        && old.as_ref().is_some_and(|r| !r.storage_key.is_empty())
    {
        Some(download::media_path(&dir, key)?)
    } else {
        None
    };
    let staging_guard = staged_path
        .as_deref()
        .map(download::DownloadGuard::acquire)
        .transpose()?;
    records.retain(|record| !matches(record));
    let legacy_path_shared = if old.as_ref().is_some_and(|r| r.generation.is_empty()) {
        let path = download::media_path(root, key)?;
        records
            .iter()
            .filter(|r| r.generation.is_empty())
            .filter_map(storage::download_storage_name)
            .any(|name| download::media_path(root, name).is_ok_and(|other| other == path))
    } else {
        false
    };
    let persist = || {
        File::open(&dir)?.sync_all()?;
        if let Some(legacy) = old
            .as_ref()
            .filter(|r| r.generation.is_empty() && !legacy_path_shared)
        {
            remember_legacy(root, legacy_names(std::slice::from_ref(legacy)))?;
        }
        commit(&records)?;
        File::open(root)?.sync_all()?;
        Ok(())
    };
    if old.as_ref().is_some_and(|r| r.generation.is_empty()) && !legacy_path_shared {
        download::remove_files_after(root, key, persist)?;
        if let Some(guard) = &staging_guard {
            guard.remove_guarded_files()?;
            File::open(&dir)?.sync_all()?;
        }
        File::open(root)?.sync_all()?;
        let _ = retry_legacy(root, &records, None);
        return Ok(playable(root, records));
    }
    let retrying_missing = old.is_none();
    if retrying_missing {
        // The index contents did not change. Sync its directory before
        // unlinking so an earlier index rename is durable, even when there
        // is not enough space to rewrite the same index.
        File::open(&dir)?.sync_all()?;
        File::open(root)?.sync_all()?;
        // A previous removal may have committed its index but failed to unlink
        // or sync. INDEX excludes publishers; player leases and staged files
        // use different names and are never candidates for this retry.
        let live: BTreeSet<_> = records.iter().map(|r| r.generation.as_str()).collect();
        if let Some(selected) = expected.filter(|r| valid_generation(&r.generation)) {
            // A specific retry must not depend on unrelated orphans.
            if !live.contains(selected.generation.as_str()) {
                download::remove_files(&dir, &selected.generation)?;
            }
        } else if expected.is_none() {
            // Only the old key-only API lacks the identity of the retired
            // generation. An explicit legacy record uses its journal below.
            for entry in fs::read_dir(&dir)? {
                let entry = entry?;
                let path = entry.path();
                if path.extension().and_then(|s| s.to_str()) != Some("mp4")
                    || !entry.file_type()?.is_file()
                {
                    continue;
                }
                if let Some(name) = path
                    .file_stem()
                    .and_then(|s| s.to_str())
                    .filter(|s| valid_generation(s) && !live.contains(s))
                {
                    download::remove_files(&dir, name)?;
                }
            }
        }
        File::open(&dir)?.sync_all()?;
    } else {
        persist()?;
        if let Some(guard) = &staging_guard {
            guard.remove_guarded_files()?;
            File::open(&dir)?.sync_all()?;
        }
    }
    if let Some(old) = old.filter(|r| {
        valid_generation(&r.generation) && !records.iter().any(|r2| r2.generation == r.generation)
    }) {
        download::remove_files(&dir, &old.generation)?;
        File::open(&dir)?.sync_all()?;
    }
    // Complete the requested generation before unrelated journal work.
    // When its record is already gone, report a remaining failure for the
    // requested legacy path only. Other failed entries stay journaled.
    if retrying_missing && expected.is_none_or(|r| r.generation.is_empty()) {
        retry_legacy(root, &records, Some(&legacy_stem(key)))?;
    } else {
        let _ = retry_legacy(root, &records, None);
    }
    Ok(playable(root, records))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn final_component_swapped_to_symlink_after_validation_is_rejected() {
        use std::os::fd::AsRawFd;
        let root =
            std::env::temp_dir().join(format!("offline-symlink-swap-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        let path = root.join("Film.mp4");
        let target = root.join("other.mp4");
        fs::write(&path, b"old").unwrap();
        fs::write(&target, b"new").unwrap();
        // Validate the original file, then simulate its replacement immediately
        // before the same guarded open used by open_verified_record.
        assert_eq!(
            download::media_path(&root, "Film").unwrap(),
            path.canonicalize().unwrap()
        );
        let opened = open_read_only_media(&path).unwrap();
        // F_GETFL inspects the valid descriptor; it neither changes nor closes it.
        let flags = unsafe { libc::fcntl(opened.as_raw_fd(), libc::F_GETFL) };
        assert!(flags >= 0 && flags & libc::O_NONBLOCK != 0);
        drop(opened);
        fs::remove_file(&path).unwrap();
        std::os::unix::fs::symlink(&target, &path).unwrap();
        match open_read_only_media(&path) {
            Err(CoreError::Io(error)) => assert_eq!(error.raw_os_error(), Some(libc::ELOOP)),
            other => panic!("expected ELOOP after symlink replacement, got {other:?}"),
        }
        fs::remove_dir_all(root).unwrap();
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn list_validation_skips_fifo_instead_of_blocking_on_index_lock() {
        use std::time::{Duration, Instant};
        let root = std::env::temp_dir().join(format!("offline-fifo-list-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();

        let good = DownloadRecord {
            title: "Good".into(),
            total: 3,
            ..Default::default()
        };
        let good_path = download::media_path(&root, &good.title).unwrap();
        fs::write(&good_path, b"abc").unwrap();

        let fifo = DownloadRecord {
            title: "Fifo".into(),
            total: 3,
            ..Default::default()
        };
        let fifo_path = download::media_path(&root, &fifo.title).unwrap();
        let fifo_c = std::ffi::CString::new(fifo_path.as_os_str().as_encoded_bytes()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(fifo_c.as_ptr(), 0o600) }, 0);

        storage::save_downloads(&root, &[good.clone(), fifo]).unwrap();

        let start = Instant::now();
        let listed = list(&root).unwrap();
        assert!(start.elapsed() < Duration::from_secs(2));
        assert_eq!(listed, vec![good]);

        // The index lock must be free again immediately after validation.
        let lock_start = Instant::now();
        let _guard = INDEX.lock().unwrap();
        assert!(lock_start.elapsed() < Duration::from_secs(2));
        drop(_guard);

        fs::remove_file(&fifo_path).unwrap();
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn session_requires_index_membership_regular_file_and_expected_length() {
        let root =
            std::env::temp_dir().join(format!("offline-session-check-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        let record = DownloadRecord {
            title: "Film".into(),
            total: 3,
            ..Default::default()
        };
        let path = download::media_path(&root, &record.title).unwrap();
        fs::write(&path, b"old").unwrap();
        assert!(open_verified_record(&root, &record).is_err());
        storage::save_downloads(&root, std::slice::from_ref(&record)).unwrap();
        assert!(open_verified_record(&root, &record).is_ok());
        fs::write(&path, b"no").unwrap();
        assert!(open_verified_record(&root, &record).is_err());
        fs::write(&path, b"").unwrap();
        assert!(open_verified_record(&root, &record).is_err());
        fs::remove_file(&path).unwrap();
        #[cfg(unix)]
        {
            let target = root.join("elsewhere.mp4");
            fs::write(&target, b"old").unwrap();
            std::os::unix::fs::symlink(&target, &path).unwrap();
            assert!(open_verified_record(&root, &record).is_err());
            fs::remove_file(&path).unwrap();
        }
        fs::create_dir(&path).unwrap();
        assert!(open_verified_record(&root, &record).is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn retry_after_index_commit_reclaims_generation_but_preserves_player_lease() {
        let root = std::env::temp_dir().join(format!("offline-retry-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let generation = format!("g{}", "a".repeat(32));
        let old = dir.join(format!("{generation}.mp4"));
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "a".repeat(48)),
            generation,
            total: 3,
            ..Default::default()
        };
        fs::write(&old, b"abc").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&record)).unwrap();
        let mut lease = open_verified_record(&root, &record).unwrap();
        // Simulate a crash after index publication but before file retirement.
        storage::save_downloads(&root, &[]).unwrap();
        remove(&root, "already removed").unwrap();
        assert!(!old.exists());
        assert!(open_verified_record(&root, &record).is_err());
        let mut bytes = Vec::new();
        std::io::Read::read_to_end(&mut lease, &mut bytes).unwrap();
        assert_eq!(bytes, b"abc");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn specific_missing_record_retry_ignores_busy_unrelated_orphan() {
        let root =
            std::env::temp_dir().join(format!("offline-specific-retry-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let old = DownloadRecord {
            storage_key: format!("dl_{}", "a".repeat(48)),
            generation: format!("g{}", "a".repeat(32)),
            total: 3,
            ..Default::default()
        };
        let requested = download::media_path(&dir, &old.generation).unwrap();
        fs::write(&requested, b"old").unwrap();
        let other_name = format!("g{}", "b".repeat(32));
        let other = download::media_path(&dir, &other_name).unwrap();
        fs::write(&other, b"other").unwrap();
        let busy = download::DownloadGuard::acquire(&other).unwrap();
        storage::save_downloads(&root, &[]).unwrap();
        assert!(remove_record(&root, &old).unwrap().is_empty());
        assert!(!requested.exists());
        assert_eq!(fs::read(&other).unwrap(), b"other");
        drop(busy);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_missing_record_retry_ignores_unrelated_generations() {
        let root =
            std::env::temp_dir().join(format!("offline-legacy-retry-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let old = DownloadRecord {
            title: "legacy".into(),
            total: 3,
            ..Default::default()
        };
        let legacy = download::media_path(&root, &old.title).unwrap();
        fs::write(&legacy, b"old").unwrap();
        remember_legacy(&root, legacy_names(std::slice::from_ref(&old))).unwrap();
        storage::save_downloads(&root, &[]).unwrap();

        let other = download::media_path(&dir, &format!("g{}", "b".repeat(32))).unwrap();
        fs::write(&other, b"other").unwrap();
        let busy = download::DownloadGuard::acquire(&other).unwrap();
        assert!(remove_record(&root, &old).unwrap().is_empty());
        assert!(!legacy.exists());
        assert_eq!(fs::read(&other).unwrap(), b"other");
        drop(busy);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn specific_missing_record_retry_never_deletes_a_referenced_generation() {
        let root =
            std::env::temp_dir().join(format!("offline-specific-live-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let old = DownloadRecord {
            storage_key: format!("dl_{}", "a".repeat(48)),
            generation: format!("g{}", "a".repeat(32)),
            total: 3,
            ..Default::default()
        };
        let current = DownloadRecord {
            storage_key: format!("dl_{}", "b".repeat(48)),
            ..old.clone()
        };
        let live = download::media_path(&dir, &old.generation).unwrap();
        fs::write(&live, b"new").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&current)).unwrap();
        assert_eq!(remove_record(&root, &old).unwrap(), vec![current]);
        assert_eq!(fs::read(&live).unwrap(), b"new");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn missing_record_retry_does_not_need_space_to_rewrite_the_index() {
        let root = std::env::temp_dir().join(format!("offline-retry-full-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "b".repeat(48)),
            generation: format!("g{}", "b".repeat(32)),
            total: 3,
            ..Default::default()
        };
        let orphan = download::media_path(&dir, &record.generation).unwrap();
        fs::write(&orphan, b"old").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&record)).unwrap();
        let mut lease = open_verified_record(&root, &record).unwrap();

        // The current record is a different revision under the same key.
        let replacement = DownloadRecord {
            generation: format!("g{}", "c".repeat(32)),
            ..record.clone()
        };
        let live = download::media_path(&dir, &replacement.generation).unwrap();
        fs::write(&live, b"new").unwrap();
        let staging = download::media_path(&dir, &record.storage_key).unwrap();
        fs::write(&staging, b"staged").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&replacement)).unwrap();
        let index = root.join("downloads.json");
        let saved = fs::read(&index).unwrap();

        let pretend_full = |_: &[DownloadRecord]| {
            Err(std::io::Error::from(std::io::ErrorKind::StorageFull).into())
        };
        let survivors =
            remove_with(&root, &record.storage_key, Some(&record), pretend_full).unwrap();
        assert_eq!(survivors, vec![replacement]);
        assert_eq!(fs::read(index).unwrap(), saved);
        assert!(!orphan.exists());
        assert_eq!(fs::read(live).unwrap(), b"new");
        assert_eq!(fs::read(staging).unwrap(), b"staged");
        let mut bytes = Vec::new();
        std::io::Read::read_to_end(&mut lease, &mut bytes).unwrap();
        assert_eq!(bytes, b"old");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn deleting_legacy_title_shaped_like_a_key_preserves_managed_staging() {
        let root =
            std::env::temp_dir().join(format!("legacy-key-collision-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let key = format!("dl_{}", "a".repeat(48));
        let record = DownloadRecord {
            title: key.clone(),
            total: 3,
            ..Default::default()
        };
        storage::save_downloads(&root, std::slice::from_ref(&record)).unwrap();
        fs::write(download::media_path(&root, &key).unwrap(), b"old").unwrap();
        let part = dir.join(format!("{key}.mp4.part"));
        let checkpoint = dir.join(format!(".{key}.mp4.part.resume"));
        fs::write(&part, b"partial").unwrap();
        fs::write(&checkpoint, b"checkpoint").unwrap();
        assert!(remove_with(&root, &key, Some(&record), |_| Err(invalid())).is_err());
        assert_eq!(fs::read(&part).unwrap(), b"partial");
        assert_eq!(fs::read(&checkpoint).unwrap(), b"checkpoint");
        assert!(remove_record(&root, &record).unwrap().is_empty());
        assert!(remove_record(&root, &record).unwrap().is_empty());
        assert_eq!(fs::read(&part).unwrap(), b"partial");
        assert_eq!(fs::read(&checkpoint).unwrap(), b"checkpoint");
        let managed = DownloadRecord {
            generation: format!("g{}", "a".repeat(32)),
            storage_key: key.clone(),
            total: 3,
            ..Default::default()
        };
        fs::write(dir.join(format!("{}.mp4", managed.generation)), b"new").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&managed)).unwrap();
        assert_eq!(remove_record(&root, &record).unwrap(), vec![managed]);
        assert_eq!(fs::read(&part).unwrap(), b"partial");
        assert_eq!(fs::read(&checkpoint).unwrap(), b"checkpoint");
        assert!(remove_unindexed_staging(&root, &key).is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn unrelated_journal_error_does_not_block_generation_or_unindexed_partial_deletion() {
        let root =
            std::env::temp_dir().join(format!("offline-stuck-retirement-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        remember_legacy(&root, BTreeSet::from(["stuck".to_owned()])).unwrap();
        fs::create_dir(root.join("stuck.mp4.part")).unwrap();
        let key = format!("dl_{}", "a".repeat(48));
        let generation = format!("g{}", "a".repeat(32));
        let playable = dir.join(format!("{generation}.mp4"));
        fs::write(&playable, b"abc").unwrap();
        storage::save_downloads(
            &root,
            &[DownloadRecord {
                storage_key: key.clone(),
                generation,
                total: 3,
                ..Default::default()
            }],
        )
        .unwrap();
        assert!(remove(&root, &key).unwrap().is_empty());
        assert!(!playable.exists());
        let partial = dir.join(format!("{key}.mp4.part"));
        let checkpoint = dir.join(format!(".{key}.mp4.part.resume"));
        fs::write(&partial, b"abc").unwrap();
        fs::write(&checkpoint, b"checkpoint").unwrap();
        assert!(remove(&root, &key).unwrap().is_empty());
        assert!(partial.exists() && checkpoint.exists());
        remove_unindexed_staging(&root, &key).unwrap();
        assert!(!partial.exists() && !checkpoint.exists());
        assert!(root.join(LEGACY_RETIREMENTS).exists());
        assert!(remove(&root, "stuck").is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn remove_returns_only_playable_survivors_without_pruning_index() {
        let root = std::env::temp_dir().join(format!("offline-visible-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let records: Vec<_> = ["remove", "survivor", "missing"]
            .into_iter()
            .map(|title| DownloadRecord {
                title: title.into(),
                total: 3,
                ..Default::default()
            })
            .collect();
        for row in &records[..2] {
            fs::write(download::media_path(&root, &row.title).unwrap(), b"abc").unwrap();
        }
        storage::save_downloads(&root, &records).unwrap();
        assert_eq!(remove(&root, "remove").unwrap(), records[1..2]);
        assert_eq!(list(&root).unwrap(), records[1..2]);
        assert_eq!(storage::read_downloads(&root).unwrap(), records[1..]);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn probe_managed_staging_on_failed_index_commit() {
        let root = std::env::temp_dir().join(format!("delete-stage-probe-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let rec = DownloadRecord {
            storage_key: format!("dl_{}", "9".repeat(48)),
            generation: format!("g{}", "9".repeat(32)),
            total: 3,
            ..Default::default()
        };
        let playable = download::media_path(&dir, &rec.generation).unwrap();
        fs::write(&playable, b"old").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&rec)).unwrap();
        let part = dir.join(format!("{}.mp4.part", rec.storage_key));
        fs::write(&part, b"partial").unwrap();
        assert!(remove_with(&root, &rec.storage_key, Some(&rec), |_| Err(invalid())).is_err());
        assert_eq!(storage::read_downloads(&root).unwrap(), vec![rec.clone()]);
        assert_eq!(fs::read(playable).unwrap(), b"old");
        assert_eq!(fs::read(&part).unwrap(), b"partial");
        assert!(remove_record(&root, &rec).unwrap().is_empty());
        assert!(!part.exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn probe_cleanup_failure_after_committed_delete_keeps_staging() {
        let root =
            std::env::temp_dir().join(format!("delete-cleanup-probe-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let rec = DownloadRecord {
            storage_key: format!("dl_{}", "8".repeat(48)),
            generation: format!("g{}", "8".repeat(32)),
            total: 3,
            ..Default::default()
        };
        fs::write(download::media_path(&dir, &rec.generation).unwrap(), b"old").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&rec)).unwrap();
        let part = dir.join(format!("{}.mp4.part", rec.storage_key));
        fs::write(&part, b"partial").unwrap();
        let sidecar = dir.join(format!(".{}.mp4.part.resume", rec.storage_key));
        fs::create_dir(&sidecar).unwrap();
        assert!(remove_record(&root, &rec).is_err());
        assert!(storage::read_downloads(&root).unwrap().is_empty());
        assert_eq!(fs::read(&part).unwrap(), b"partial");
        fs::remove_dir(sidecar).unwrap();
        assert!(remove_record(&root, &rec).unwrap().is_empty());
        assert!(
            part.exists(),
            "retry must not remove potentially new unindexed staging"
        );
        remove_unindexed_staging(&root, &rec.storage_key).unwrap();
        assert!(!part.exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn failed_delete_commit_preserves_legacy_record_and_media() {
        let root =
            std::env::temp_dir().join(format!("offline-delete-commit-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let record = DownloadRecord {
            title: "Legacy film".into(),
            total: 3,
            ..Default::default()
        };
        let path = download::media_path(&root, &record.title).unwrap();
        fs::write(&path, b"old").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&record)).unwrap();
        assert!(
            remove_with(&root, &record.title, Some(&record), |remaining| {
                assert!(remaining.is_empty());
                assert!(path.exists());
                Err(invalid())
            })
            .is_err()
        );
        PREPARED
            .lock()
            .unwrap()
            .remove(&root.canonicalize().unwrap());
        assert_eq!(list(&root).unwrap(), vec![record.clone()]);
        assert!(!root.join(LEGACY_RETIREMENTS).exists());
        assert_eq!(fs::read(&path).unwrap(), b"old");
        assert!(remove(&root, &record.title).unwrap().is_empty());
        assert!(!path.exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_delete_keeps_shared_file_until_last_record_is_removed() {
        let root =
            std::env::temp_dir().join(format!("offline-legacy-remove-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let first = DownloadRecord {
            title: "My Film".into(),
            total: 3,
            ..Default::default()
        };
        let second = DownloadRecord {
            title: "My_Film".into(),
            ..first.clone()
        };
        let path = download::media_path(&root, &first.title).unwrap();
        assert_eq!(path, download::media_path(&root, &second.title).unwrap());
        fs::write(&path, b"old").unwrap();
        storage::save_downloads(&root, &[first.clone(), second.clone()]).unwrap();
        let mut lease = open_verified_record(&root, &first).unwrap();
        assert_eq!(remove(&root, &first.title).unwrap(), vec![second.clone()]);
        assert_eq!(list(&root).unwrap(), vec![second.clone()]);
        assert!(remove(&root, &second.title).unwrap().is_empty());
        assert!(!path.exists());
        let mut bytes = Vec::new();
        std::io::Read::read_to_end(&mut lease, &mut bytes).unwrap();
        assert_eq!(bytes, b"old");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn shared_legacy_record_can_be_removed_even_if_retirement_journal_is_invalid() {
        let root =
            std::env::temp_dir().join(format!("offline-shared-bad-journal-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let first = DownloadRecord {
            title: "My Film".into(),
            total: 3,
            ..Default::default()
        };
        let second = DownloadRecord {
            title: "My_Film".into(),
            ..first.clone()
        };
        let path = download::media_path(&root, &first.title).unwrap();
        fs::write(&path, b"old").unwrap();
        storage::save_downloads(&root, &[first.clone(), second.clone()]).unwrap();
        fs::write(root.join(LEGACY_RETIREMENTS), b"invalid").unwrap();
        assert_eq!(remove_record(&root, &first).unwrap(), vec![second.clone()]);
        assert_eq!(fs::read(&path).unwrap(), b"old");
        assert!(remove_record(&root, &second).is_err());
        assert_eq!(
            storage::read_downloads(&root).unwrap(),
            vec![second.clone()]
        );
        assert_eq!(fs::read(&path).unwrap(), b"old");
        fs::remove_file(root.join(LEGACY_RETIREMENTS)).unwrap();
        assert!(remove_record(&root, &second).unwrap().is_empty());
        assert!(!path.exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_replacement_retires_only_unreferenced_paths() {
        for shared in [false, true] {
            let root = std::env::temp_dir()
                .join(format!("offline-legacy-{}-{shared}", std::process::id()));
            fs::create_dir(&root).unwrap();
            let dir = prepare(&root).unwrap();
            let key = format!("dl_{}", "d".repeat(48));
            let legacy = DownloadRecord {
                title: key.clone(),
                total: 3,
                ..Default::default()
            };
            let path = download::media_path(&root, &key).unwrap();
            fs::write(&path, b"old").unwrap();
            let mut records = vec![legacy.clone()];
            if shared {
                let alias = key.replacen('_', " ", 1);
                assert_eq!(download::media_path(&root, &alias).unwrap(), path);
                records.push(DownloadRecord {
                    title: alias,
                    ..legacy.clone()
                });
            }
            storage::save_downloads(&root, &records).unwrap();
            let mut lease = open_verified_record(&root, &legacy).unwrap();
            fs::write(download::media_path(&dir, &key).unwrap(), b"new").unwrap();
            publish(
                &root,
                &dir,
                DownloadRecord {
                    storage_key: key.clone(),
                    ..legacy
                },
            )
            .unwrap();
            assert_eq!(path.exists(), shared);
            let mut bytes = Vec::new();
            std::io::Read::read_to_end(&mut lease, &mut bytes).unwrap();
            assert_eq!(bytes, b"old");
            let current = list(&root).unwrap();
            assert_eq!(current.len(), if shared { 2 } else { 1 });
            let new = current.iter().find(|r| r.storage_key == key).unwrap();
            assert_eq!(fs::read(open_record(&root, new).unwrap()).unwrap(), b"new");
            fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn damaged_legacy_journal_does_not_block_unrelated_publication() {
        let root =
            std::env::temp_dir().join(format!("offline-unrelated-journal-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let legacy = DownloadRecord {
            title: "Old video".into(),
            total: 3,
            ..Default::default()
        };
        let old = download::media_path(&root, &legacy.title).unwrap();
        fs::write(&old, b"old").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&legacy)).unwrap();
        let journal = root.join(LEGACY_RETIREMENTS);
        fs::write(&journal, b"[").unwrap();

        let new = DownloadRecord {
            title: "Unrelated".into(),
            storage_key: format!("dl_{}", "a".repeat(48)),
            total: 3,
            ..Default::default()
        };
        fs::write(
            download::media_path(&dir, &new.storage_key).unwrap(),
            b"new",
        )
        .unwrap();
        publish(&root, &dir, new.clone()).unwrap();

        let index = storage::read_downloads(&root).unwrap();
        assert_eq!(index.len(), 2);
        assert_eq!(index[0], legacy);
        assert_eq!(index[1].storage_key, new.storage_key);
        assert_eq!(
            fs::read(open_record(&root, &index[1]).unwrap()).unwrap(),
            b"new"
        );
        assert_eq!(fs::read(old).unwrap(), b"old");
        assert_eq!(fs::read(journal).unwrap(), b"[");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn capacity_eviction_requires_a_journal_only_when_last_legacy_path_is_removed() {
        for shared in [false, true] {
            let root = std::env::temp_dir().join(format!(
                "offline-capacity-journal-{}-{shared}",
                std::process::id()
            ));
            fs::create_dir(&root).unwrap();
            let dir = prepare(&root).unwrap();
            let legacy = DownloadRecord {
                title: "Old video".into(),
                total: 3,
                ..Default::default()
            };
            let old = download::media_path(&root, &legacy.title).unwrap();
            fs::write(&old, b"old").unwrap();
            let mut index = vec![legacy.clone()];
            for i in 1..200 {
                index.push(DownloadRecord {
                    storage_key: format!("dl_{i:048x}"),
                    generation: format!("g{i:032x}"),
                    ..Default::default()
                });
            }
            if shared {
                index[1] = DownloadRecord {
                    title: "Old_video".into(),
                    ..legacy.clone()
                };
                assert_eq!(download::media_path(&root, &index[1].title).unwrap(), old);
            }
            storage::save_downloads(&root, &index).unwrap();
            let new = DownloadRecord {
                storage_key: format!("dl_{}", "b".repeat(48)),
                total: 3,
                ..Default::default()
            };
            let staged = download::media_path(&dir, &new.storage_key).unwrap();
            let journal = root.join(LEGACY_RETIREMENTS);
            fs::write(&journal, b"[").unwrap();
            fs::write(&staged, b"new").unwrap();
            if shared {
                publish(&root, &dir, new.clone()).unwrap();
                assert_eq!(fs::read(&journal).unwrap(), b"[");
            } else {
                for invalid in [b"[".as_slice(), br#"["bad/path"]"#] {
                    fs::write(&journal, invalid).unwrap();
                    assert!(publish(&root, &dir, new.clone()).is_err());
                    assert_eq!(storage::read_downloads(&root).unwrap(), index);
                    assert_eq!(fs::read(&old).unwrap(), b"old");
                    assert_eq!(fs::read(&staged).unwrap(), b"new");
                    assert_eq!(fs::read(&journal).unwrap(), invalid);
                    assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
                }
                fs::remove_file(&journal).unwrap();
                publish_with(&root, &dir, new.clone(), |planned| {
                    let pending: BTreeSet<String> = storage::read_json(&journal).unwrap().unwrap();
                    assert_eq!(pending, BTreeSet::from([legacy_stem(&legacy.title)]));
                    storage::save_downloads(&root, planned)
                })
                .unwrap();
            }
            let current = storage::read_downloads(&root).unwrap();
            assert_eq!(current.len(), 200);
            assert!(!current.contains(&legacy));
            assert_eq!(current.last().unwrap().storage_key, new.storage_key);
            assert_eq!(old.exists(), shared);
            fs::remove_dir_all(root).unwrap();
        }
    }

    #[test]
    fn failed_cold_orphan_unlink_keeps_indexed_media_playable_and_retries_on_cold_open() {
        let root =
            std::env::temp_dir().join(format!("offline-orphan-unlink-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = directory(&root).unwrap();
        fs::create_dir(&dir).unwrap();
        let live = format!("g{}", "a".repeat(32));
        let orphan = dir.join(format!("g{}.mp4", "b".repeat(32)));
        let record = DownloadRecord {
            title: "Live".into(),
            storage_key: format!("dl_{}", "c".repeat(48)),
            total: 3,
            generation: live.clone(),
            ..Default::default()
        };
        fs::write(dir.join(format!("{live}.mp4")), b"old").unwrap();
        fs::write(&orphan, b"orphan").unwrap();
        storage::save_downloads(&root, std::slice::from_ref(&record)).unwrap();
        let mut attempts = 0;
        prepare_with_unlink(&root, |path| {
            assert_eq!(path.file_name(), orphan.file_name());
            attempts += 1;
            Err(std::io::ErrorKind::PermissionDenied.into())
        })
        .unwrap();
        assert_eq!(attempts, 1);
        assert_eq!(list(&root).unwrap(), vec![record.clone()]);
        let mut media = open_verified_record(&root, &record).unwrap();
        let mut body = Vec::new();
        std::io::Read::read_to_end(&mut media, &mut body).unwrap();
        assert_eq!(body, b"old");
        assert!(orphan.is_file());
        drop(media);

        assert!(PREPARED
            .lock()
            .unwrap()
            .remove(&root.canonicalize().unwrap()));
        assert_eq!(list(&root).unwrap(), vec![record]);
        assert!(!orphan.exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn cold_open_retries_failed_legacy_cleanup_after_publish() {
        let root =
            std::env::temp_dir().join(format!("offline-retire-retry-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let key = format!("dl_{}", "e".repeat(48));
        let old = DownloadRecord {
            title: key.clone(),
            total: 3,
            ..Default::default()
        };
        storage::save_downloads(&root, std::slice::from_ref(&old)).unwrap();
        let legacy = download::media_path(&root, &key).unwrap();
        fs::write(&legacy, b"old").unwrap();
        let unrelated = root.join("unrelated.mp4");
        fs::write(&unrelated, b"keep").unwrap();
        // A directory at the partial file path forces unlink to fail.
        let obstacle = root.join(format!("{key}.mp4.part"));
        fs::create_dir(&obstacle).unwrap();
        fs::write(download::media_path(&dir, &key).unwrap(), b"new").unwrap();
        publish(
            &root,
            &dir,
            DownloadRecord {
                storage_key: key,
                ..old
            },
        )
        .unwrap();
        assert!(legacy.exists());
        assert!(root.join(LEGACY_RETIREMENTS).exists());
        fs::remove_dir(obstacle).unwrap();
        PREPARED
            .lock()
            .unwrap()
            .remove(&root.canonicalize().unwrap());
        let records = list(&root).unwrap();
        assert_eq!(records.len(), 1);
        assert_eq!(
            fs::read(open_record(&root, &records[0]).unwrap()).unwrap(),
            b"new"
        );
        assert_eq!(fs::read(unrelated).unwrap(), b"keep");
        assert!(!legacy.exists());
        assert!(!root.join(LEGACY_RETIREMENTS).exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn reported_commit_failure_keeps_a_published_generation() {
        let root = std::env::temp_dir().join(format!("offline-ambiguous-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "b".repeat(48)),
            total: 3,
            ..Default::default()
        };
        fs::write(
            download::media_path(&dir, &record.storage_key).unwrap(),
            b"new",
        )
        .unwrap();
        let result = publish_with(&root, &dir, record, |records| {
            storage::save_downloads(&root, records)?;
            Err(invalid())
        });
        assert!(result.is_err());
        let current = storage::load_downloads(&root).unwrap().pop().unwrap();
        assert_eq!(
            fs::read(open_record(&root, &current).unwrap()).unwrap(),
            b"new"
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn failed_index_publish_preserves_old_generation_and_retries_new_one() {
        use std::io::{Read, Seek, SeekFrom};
        let root = std::env::temp_dir().join(format!("offline-generations-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "a".repeat(48)),
            title: "Film".into(),
            total: 3,
            ..Default::default()
        };
        let staged = download::media_path(&dir, &record.storage_key).unwrap();
        fs::write(&staged, b"old").unwrap();
        publish(&root, &dir, record.clone()).unwrap();
        let old = storage::load_downloads(&root).unwrap().pop().unwrap();
        fs::write(&staged, b"new").unwrap();
        assert!(publish_with(&root, &dir, record.clone(), |_| Err(invalid())).is_err());
        assert_eq!(fs::read(open_record(&root, &old).unwrap()).unwrap(), b"old");
        // The failed commit must keep BOTH generations: the old indexed one and
        // the complete new one, so the retry can republish without redownload.
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 2);
        let pending = read_unpublished(&unpublished_path(&root).unwrap()).unwrap();
        assert_eq!(pending.len(), 1);
        // An interrupted process can still leave a generation before commit.
        fs::write(dir.join(format!("g{}.mp4", "c".repeat(32))), b"orphan").unwrap();
        let mut first_session = open_verified_record(&root, &old).unwrap();
        let mut second_session = open_verified_record(&root, &old).unwrap();
        let stale_generation = verified_path(&root, &old).unwrap();
        PREPARED
            .lock()
            .unwrap()
            .remove(&root.canonicalize().unwrap());
        prepare(&root).unwrap();
        // Cold replay republished the new generation and swept the orphan and
        // the superseded old generation, leaving only the complete new file.
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
        assert!(read_unpublished(&unpublished_path(&root).unwrap())
            .unwrap()
            .is_empty());
        assert!(open_verified_record(&root, &old).is_err());
        let replayed = storage::load_downloads(&root).unwrap().pop().unwrap();
        assert_eq!(
            fs::read(open_record(&root, &replayed).unwrap()).unwrap(),
            b"new"
        );
        fs::write(&staged, b"two").unwrap();
        let mut first_session = open_verified_record(&root, &replayed).unwrap();
        let mut second_session = open_verified_record(&root, &replayed).unwrap();
        let stale_generation = verified_path(&root, &replayed).unwrap();
        publish(&root, &dir, record.clone()).unwrap();
        assert!(open_verified_record(&root, &replayed).is_err());
        assert!(!stale_generation.exists());
        let mut first_bytes = Vec::new();
        first_session.read_to_end(&mut first_bytes).unwrap();
        assert_eq!(first_bytes, b"new");
        first_session.seek(SeekFrom::Start(1)).unwrap();
        let mut seek_byte = [0u8; 1];
        first_session.read_exact(&mut seek_byte).unwrap();
        assert_eq!(seek_byte, [b'e']);
        drop(first_session);
        let mut second_bytes = Vec::new();
        second_session.read_to_end(&mut second_bytes).unwrap();
        assert_eq!(second_bytes, b"new");
        let new = storage::load_downloads(&root).unwrap().pop().unwrap();
        assert_eq!(fs::read(open_record(&root, &new).unwrap()).unwrap(), b"two");
        let mut open_reader = open_verified_record(&root, &new).unwrap();
        assert!(remove(&root, &record.storage_key).unwrap().is_empty());
        let mut opened_bytes = Vec::new();
        open_reader.read_to_end(&mut opened_bytes).unwrap();
        assert_eq!(opened_bytes, b"two");
        assert!(open_record(&root, &new).is_err());
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn cold_replay_merges_distinct_keys_and_ignores_superseded_entries() {
        let root = std::env::temp_dir().join(format!("offline-replay-keys-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let rows: Vec<_> = ['a', 'b', 'c']
            .iter()
            .map(|c| DownloadRecord {
                storage_key: format!("dl_{}", c.to_string().repeat(48)),
                total: 3,
                ..Default::default()
            })
            .collect();
        for row in &rows {
            fs::write(
                download::media_path(&dir, &row.storage_key).unwrap(),
                b"one",
            )
            .unwrap();
            assert!(publish_with(&root, &dir, row.clone(), |_| Err(invalid())).is_err());
        }
        fs::write(
            download::media_path(&dir, &rows[1].storage_key).unwrap(),
            b"two",
        )
        .unwrap();
        publish(&root, &dir, rows[1].clone()).unwrap();
        PREPARED
            .lock()
            .unwrap()
            .remove(&root.canonicalize().unwrap());
        let current = list(&root).unwrap();
        assert_eq!(current.len(), 3);
        for row in current {
            let expected = if row.storage_key == rows[1].storage_key {
                b"two"
            } else {
                b"one"
            };
            assert_eq!(
                fs::read(open_record(&root, &row).unwrap()).unwrap(),
                expected
            );
        }
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn precommit_index_read_failure_does_not_leave_new_generation() {
        let root =
            std::env::temp_dir().join(format!("offline-precommit-read-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "a".repeat(48)),
            title: "Film".into(),
            total: 3,
            ..Default::default()
        };
        let staged = download::media_path(&dir, &record.storage_key).unwrap();
        fs::write(&staged, b"old").unwrap();
        publish(&root, &dir, record.clone()).unwrap();
        let old = storage::load_downloads(&root).unwrap().pop().unwrap();
        let index = root.join("downloads.json");
        let saved = fs::read(&index).unwrap();
        fs::write(&index, b"[").unwrap();
        fs::write(&staged, b"new").unwrap();
        assert!(publish_with(&root, &dir, record, |_| panic!("commit must not run")).is_err());
        assert_eq!(
            fs::read_dir(&dir).unwrap().count(),
            2,
            "index read failure should preserve complete staging and the old generation"
        );
        assert_eq!(fs::read(&staged).unwrap(), b"new");
        fs::write(&index, saved).unwrap();
        assert_eq!(fs::read(open_record(&root, &old).unwrap()).unwrap(), b"old");
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn precommit_sync_failure_does_not_leave_new_generation() {
        let root =
            std::env::temp_dir().join(format!("offline-precommit-sync-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "b".repeat(48)),
            title: "Film".into(),
            total: 3,
            ..Default::default()
        };
        let staged = download::media_path(&dir, &record.storage_key).unwrap();
        fs::write(&staged, b"old").unwrap();
        publish(&root, &dir, record.clone()).unwrap();
        let old = storage::load_downloads(&root).unwrap().pop().unwrap();
        let lease = open_verified_record(&root, &old).unwrap();
        fs::write(&staged, b"new").unwrap();
        let result = publish_with_sync(
            &root,
            &dir,
            record,
            |_| panic!("commit must not run"),
            |_| Err(invalid()),
            |path| fs::remove_file(path),
        );
        assert!(result.is_err());
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
        assert_eq!(storage::load_downloads(&root).unwrap(), vec![old.clone()]);
        assert_eq!(fs::read(open_record(&root, &old).unwrap()).unwrap(), b"old");
        let mut bytes = Vec::new();
        std::io::Read::read_to_end(&mut &lease, &mut bytes).unwrap();
        assert_eq!(bytes, b"old");
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn failed_precommit_cleanup_is_reclaimed_by_cold_sweep() {
        let root =
            std::env::temp_dir().join(format!("offline-precommit-cleanup-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = prepare(&root).unwrap();
        let record = DownloadRecord {
            storage_key: format!("dl_{}", "c".repeat(48)),
            title: "Film".into(),
            total: 3,
            ..Default::default()
        };
        let staged = download::media_path(&dir, &record.storage_key).unwrap();
        fs::write(&staged, b"old").unwrap();
        publish(&root, &dir, record.clone()).unwrap();
        let old = storage::load_downloads(&root).unwrap().pop().unwrap();
        fs::write(&staged, b"new").unwrap();
        let result = publish_with_sync(
            &root,
            &dir,
            record,
            |_| panic!("commit must not run"),
            |_| Err(invalid()),
            |_| Err(std::io::Error::other("injected unlink failure")),
        );
        assert!(result.is_err());
        assert_eq!(
            fs::read_dir(&dir).unwrap().count(),
            2,
            "injected denial should retain the orphan"
        );
        assert_eq!(storage::load_downloads(&root).unwrap(), vec![old.clone()]);
        PREPARED
            .lock()
            .unwrap()
            .remove(&root.canonicalize().unwrap());
        prepare(&root).unwrap();
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
        assert_eq!(fs::read(open_record(&root, &old).unwrap()).unwrap(), b"old");
        fs::remove_dir_all(root).unwrap();
    }
}
