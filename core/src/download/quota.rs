//! The managed quota counts named media and partial payload bytes only in
//! offline-media. f_bavail also reflects open, unlinked files and other users
//! of this filesystem. Neither check evicts content or makes an OS reservation.
use crate::{CoreError, Result};
use std::{
    fs,
    path::Path,
    sync::{Mutex, MutexGuard},
};

// Cumulative upper bound on named bytes added by managed writers. A failed or
// short write may overcharge; only a fresh directory scan can grant that space back.
static GROWTH: Mutex<u128> = Mutex::new(0);
type GrowthGuard = MutexGuard<'static, u128>;

#[derive(Default)]
pub(super) struct StreamBudget {
    // Largest cumulative charge this stream can admit against its last scan.
    ceiling: Option<u128>,
    #[cfg(test)]
    scans: usize,
}
pub(super) struct Quota<'a> {
    pub dir: &'a Path,
    pub limit: u64,
    pub floor: u64,
    // Filesystem allocation unit. A short write still consumes a whole block,
    // and the checkpoint sidecar is itself a separate small file. Tests set
    // this to 1 so byte-exact ledger boundaries stay meaningful; managed
    // quotas use 4 KiB.
    pub block_size: u64,
    pub free: fn(&Path) -> Result<u64>,
}
impl<'a> Quota<'a> {
    #[cfg(any(test, feature = "jni-bridge"))]
    pub fn managed(dir: &'a Path) -> Self {
        Self {
            dir,
            limit: 4 * 1024 * 1024 * 1024,
            floor: 64 * 1024 * 1024,
            block_size: 4096,
            free: available,
        }
    }
    // Minimum free bytes this write must leave above the floor. The payload is
    // rounded up to whole allocation units and one block is reserved for the
    // checkpoint sidecar, so a 1-byte range cannot pass when a single block is
    // all that remains. Zero-length probes require nothing.
    fn disk_needed(&self, write_bytes: u64, checkpoint_bytes: u64) -> Result<u64> {
        if write_bytes == 0 {
            return Ok(0);
        }
        let block = self.block_size.max(1);
        let payload_blocks = write_bytes.div_ceil(block);
        // The checkpoint carries the complete ETag and is allocated separately.
        let checkpoint_blocks = checkpoint_bytes.div_ceil(block);
        payload_blocks
            .checked_add(checkpoint_blocks)
            .and_then(|blocks| blocks.checked_mul(block))
            .ok_or(CoreError::DownloadStorageLimit)
    }
    pub fn lock(&self) -> Result<GrowthGuard> {
        GROWTH
            .lock()
            .map_err(|_| CoreError::Storage("download accounting unavailable".into()))
    }
    // The caller already holds this destination's DownloadGuard and an
    // authorization permit. Only the next attempt for this same key may
    // discard its scratch output. Indexed media uses generation names (or
    // lives outside this directory), so it cannot occupy this staging name.
    pub(super) fn reclaim_complete_staging(
        &self,
        _locked: &GrowthGuard,
        final_path: &Path,
    ) -> Result<()> {
        if final_path.parent() != Some(self.dir)
            || !final_path
                .file_name()
                .and_then(|name| name.to_str())
                .and_then(|name| name.strip_suffix(".mp4"))
                .is_some_and(super::managed_staging_key)
        {
            return Ok(());
        }
        match final_path.symlink_metadata() {
            Ok(metadata) if metadata.is_file() => fs::remove_file(final_path)?,
            Ok(_) => return Err(CoreError::Storage("invalid completed staging file".into())),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
            Err(error) => return Err(error.into()),
        }
        Ok(())
    }

    // Guard all managed payload growth AND publication renames while scanning.
    pub fn admit(&self, locked: &mut GrowthGuard, growth: u64) -> Result<()> {
        self.admit_block(locked, &mut StreamBudget::default(), growth, growth)
    }

    pub(super) fn admit_block(
        &self,
        locked: &mut GrowthGuard,
        budget: &mut StreamBudget,
        required: u64,
        write_bytes: u64,
    ) -> Result<()> {
        debug_assert!(write_bytes <= required);
        self.admit_with_checkpoint(locked, budget, required, write_bytes, 1)
    }

    pub(super) fn admit_with_checkpoint(
        &self,
        locked: &mut GrowthGuard,
        budget: &mut StreamBudget,
        required: u64,
        write_bytes: u64,
        checkpoint_bytes: u64,
    ) -> Result<()> {
        let needed = self.disk_needed(write_bytes, checkpoint_bytes)?;
        if (self.free)(self.dir)?
            .checked_sub(self.floor)
            .is_none_or(|free| free < needed)
        {
            return Err(CoreError::DownloadStorageLimit);
        }
        let demand = (**locked)
            .checked_add(required.into())
            .ok_or(CoreError::DownloadStorageLimit)?;
        if budget.ceiling.is_none_or(|ceiling| demand > ceiling) {
            let used = self.named_bytes()?;
            let remaining = self
                .limit
                .checked_sub(used)
                .ok_or(CoreError::DownloadStorageLimit)?;
            if remaining < required {
                return Err(CoreError::DownloadStorageLimit);
            }
            budget.ceiling = Some((**locked).saturating_add(remaining.into()));
            #[cfg(test)]
            {
                budget.scans += 1;
            }
        }
        **locked += u128::from(write_bytes);
        Ok(())
    }

    fn named_bytes(&self) -> Result<u64> {
        let mut demand = 0u64;
        for item in fs::read_dir(self.dir)? {
            let item = item?;
            let name = item.file_name();
            if !name
                .to_str()
                .is_some_and(|s| s.ends_with(".mp4") || s.ends_with(".mp4.part"))
            {
                continue;
            }
            let meta = match item.path().symlink_metadata() {
                Ok(meta) => meta,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e.into()),
            };
            if meta.is_file() {
                demand = demand.saturating_add(meta.len());
            }
            if demand > self.limit {
                return Err(CoreError::DownloadStorageLimit);
            }
        }
        Ok(demand)
    }
}

#[cfg(all(
    any(test, feature = "jni-bridge"),
    any(target_os = "android", target_os = "linux")
))]
fn available(dir: &Path) -> Result<u64> {
    use std::{mem::MaybeUninit, os::fd::AsRawFd};
    let file = fs::File::open(dir)?;
    let mut info = MaybeUninit::<libc::statvfs>::uninit();
    // fstatvfs initializes the entire output on success; the fd remains open.
    if unsafe { libc::fstatvfs(file.as_raw_fd(), info.as_mut_ptr()) } != 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    let info = unsafe { info.assume_init() };
    #[allow(clippy::unnecessary_cast)]
    Ok((info.f_bavail as u64).saturating_mul(info.f_frsize as u64))
}
#[cfg(all(
    any(test, feature = "jni-bridge"),
    not(any(target_os = "android", target_os = "linux"))
))]
fn available(_: &Path) -> Result<u64> {
    Err(CoreError::Storage(
        "filesystem free space unavailable".into(),
    ))
}

// p-prefixed immutable names are already recognized by cold-start cleanup.
// Never overwrite a previous generation, even if random name generation collides.
pub(super) struct FullStaging(std::path::PathBuf);

impl FullStaging {
    pub(super) fn run<T>(
        self,
        file: fs::File,
        run: impl FnOnce(&Path, fs::File) -> Result<T>,
    ) -> Result<T> {
        let result = run(&self.0, file);
        if result.is_err() {
            let _ = fs::remove_file(&self.0);
        }
        result
    }
}

pub(super) fn open_full_staging(final_path: &Path) -> Result<(FullStaging, fs::File)> {
    use std::io::Read;
    let dir = final_path
        .parent()
        .ok_or_else(|| CoreError::Storage("invalid download path".into()))?;
    let mut random = [0; 16];
    fs::File::open("/dev/urandom")?.read_exact(&mut random)?;
    let temp = dir.join(format!("p{}.mp4", hex::encode(random)));
    let file = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(&temp)?;
    Ok((FullStaging(temp), file))
}

pub(super) fn stage_full(
    final_path: &Path,
    bytes: &[u8],
    publish: impl FnOnce(u64) -> Result<()>,
) -> Result<u64> {
    use std::io::Write;
    let (stage, file) = open_full_staging(final_path)?;
    stage.run(file, |temp, mut file| {
        file.write_all(bytes)?;
        super::finalize_download(file, temp, final_path, bytes.len() as u64, publish)
    })
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;
    #[test]
    fn admission_reserves_payload_and_checkpoint_blocks() {
        let dir = std::env::temp_dir().join(format!("quota-blocks-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let quota = Quota {
            dir: &dir,
            limit: u64::MAX,
            floor: 64 * 1024,
            block_size: 4 * 1024,
            free: |_| Ok(64 * 1024 + 4 * 1024),
        };
        let mut locked = quota.lock().unwrap();
        // One free block above the floor cannot hold both a 1-byte range and a
        // checkpoint sidecar, even though the response body itself is tiny.
        assert!(matches!(
            quota.admit(&mut locked, 1),
            Err(CoreError::DownloadStorageLimit)
        ));
        fs::remove_dir(&dir).unwrap();

        let dir = std::env::temp_dir().join(format!("quota-blocks-ok-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let quota = Quota {
            dir: &dir,
            limit: u64::MAX,
            floor: 64 * 1024,
            block_size: 4 * 1024,
            free: |_| Ok(64 * 1024 + 3 * 4 * 1024),
        };
        quota.admit(&mut locked, 1).unwrap();
        assert!(quota
            .admit_with_checkpoint(&mut locked, &mut StreamBudget::default(), 1, 1, 8193)
            .is_err());
        quota
            .admit_with_checkpoint(&mut locked, &mut StreamBudget::default(), 1, 1, 8192)
            .unwrap();
        fs::remove_dir(&dir).unwrap();
    }

    #[test]
    fn stream_counts_competing_writes_without_rescanning_each_block() {
        let dir = std::env::temp_dir().join(format!("quota-stream-ledger-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let quota = Quota {
            dir: &dir,
            floor: 0,
            limit: 10,
            block_size: 1,
            free: |_| Ok(100),
        };
        let mut locked = quota.lock().unwrap();
        let mut first = StreamBudget::default();
        let mut second = StreamBudget::default();
        let a = dir.join("a.mp4.part");
        let b = dir.join("b.mp4.part");

        quota.admit_block(&mut locked, &mut first, 8, 2).unwrap();
        fs::write(&a, [0; 2]).unwrap();
        quota.admit_block(&mut locked, &mut second, 3, 3).unwrap();
        fs::write(&b, [0; 3]).unwrap();
        // Only five more bytes fit, even though the streams opened separately.
        assert!(matches!(
            quota.admit_block(&mut locked, &mut first, 6, 2),
            Err(CoreError::DownloadStorageLimit)
        ));
        fs::remove_file(&b).unwrap();
        // A full scan recovers the space freed by deletion.
        quota.admit_block(&mut locked, &mut first, 6, 2).unwrap();
        fs::write(&a, [0; 4]).unwrap();
        for len in 5..=10 {
            quota.admit_block(&mut locked, &mut first, 1, 1).unwrap();
            fs::write(&a, vec![0; len]).unwrap();
        }
        assert_eq!(first.scans, 2);
        assert!(matches!(
            quota.admit_block(&mut locked, &mut second, 1, 1),
            Err(CoreError::DownloadStorageLimit)
        ));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn completed_staging_reclamation_rejects_and_preserves_symlinks() {
        let root = std::env::temp_dir().join(format!("quota-stage-link-{}", std::process::id()));
        let dir = root.join("offline-media");
        fs::create_dir_all(&dir).unwrap();
        let unrelated = root.join("outside-media-directory.mp4");
        fs::write(&unrelated, b"keep").unwrap();
        let staging = dir.join(format!("dl_{}.mp4", "d".repeat(48)));
        std::os::unix::fs::symlink(&unrelated, &staging).unwrap();
        let quota = Quota::managed(&dir);
        let disk = quota.lock().unwrap();

        assert!(matches!(
            quota.reclaim_complete_staging(&disk, &staging),
            Err(CoreError::Storage(_))
        ));
        assert_eq!(fs::read_link(staging).unwrap(), unrelated);
        assert_eq!(fs::read(unrelated).unwrap(), b"keep");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn usage_counts_named_payloads_without_following_external_links_or_directories() {
        let root = std::env::temp_dir().join(format!("quota-scope-{}", std::process::id()));
        let dir = root.join("offline-media");
        fs::create_dir_all(dir.join("nested")).unwrap();
        fs::write(root.join("legacy.mp4"), [0; 20]).unwrap();
        std::os::unix::fs::symlink(root.join("legacy.mp4"), dir.join("alias.mp4")).unwrap();
        fs::write(dir.join("nested/file.mp4"), [0; 20]).unwrap();
        fs::write(dir.join("generation.mp4"), [0; 4]).unwrap();
        fs::write(dir.join("stage.mp4.part"), [0; 3]).unwrap();
        let measured = Quota::managed(&dir);
        assert!((measured.free)(&dir).unwrap() > 0);
        let quota = Quota {
            limit: 10,
            floor: 0,
            block_size: 1,
            free: |_| Ok(100),
            ..measured
        };
        let mut lock = quota.lock().unwrap();
        quota.admit(&mut lock, 3).unwrap();
        assert!(matches!(
            quota.admit(&mut lock, 4),
            Err(CoreError::DownloadStorageLimit)
        ));
        fs::remove_dir_all(root).unwrap();
    }
}
