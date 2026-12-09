use super::{invalid, StagingCleanup, INDEX, PREPARED};
use crate::{download, storage, Result};
use std::{
    collections::{BTreeSet, HashSet},
    ffi::{CStr, CString},
    fs::{File, Metadata, OpenOptions},
    io::{self, ErrorKind},
    mem::MaybeUninit,
    os::{
        fd::{AsRawFd, FromRawFd, IntoRawFd},
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
    path::Path,
};

const MAX_ENTRIES: usize = 4096;
const DIRECTORY_FLAGS: libc::c_int = libc::O_DIRECTORY | libc::O_NOFOLLOW;
const FILE_FLAGS: libc::c_int = libc::O_NOFOLLOW | libc::O_NONBLOCK;
const NAMES: [(&str, &str); 4] = [
    (".", ".mp4.part.resume"),
    (".", ".mp4.resume"),
    ("", ".mp4.part"),
    ("", ".mp4"),
];

fn staging_key(name: &str) -> Option<&str> {
    NAMES.iter().find_map(|(prefix, suffix)| {
        name.strip_prefix(prefix)?
            .strip_suffix(suffix)
            .filter(|key| download::managed_staging_key(key))
    })
}

fn open_at(dir: &File, name: &CStr, flags: libc::c_int) -> io::Result<Option<File>> {
    // The directory and the NUL-terminated basename remain live for the call.
    let fd = unsafe {
        libc::openat(
            dir.as_raw_fd(),
            name.as_ptr(),
            flags | libc::O_RDONLY | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return optional_entry(io::Error::last_os_error());
    }
    // openat returned a fresh descriptor; transfer ownership to File.
    Ok(Some(unsafe { File::from_raw_fd(fd) }))
}

fn optional_entry<T>(error: io::Error) -> io::Result<Option<T>> {
    if error.kind() == ErrorKind::NotFound {
        Ok(None)
    } else {
        Err(error)
    }
}

#[derive(Debug, PartialEq, Eq)]
struct Revision {
    device: u64,
    inode: u64,
    size: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}

impl Revision {
    fn read(metadata: &Metadata) -> Self {
        Self {
            device: metadata.dev(),
            inode: metadata.ino(),
            size: metadata.len(),
            modified: (metadata.mtime(), metadata.mtime_nsec()),
            changed: (metadata.ctime(), metadata.ctime_nsec()),
        }
    }
}

#[allow(clippy::unnecessary_cast)] // Field widths differ on Linux and Android ABIs.
fn entry_at(dir: &File, name: &CStr) -> io::Result<Option<Revision>> {
    let mut stat = MaybeUninit::<libc::stat>::uninit();
    // fstatat initializes stat on success and inspects the link itself.
    let result = unsafe {
        libc::fstatat(
            dir.as_raw_fd(),
            name.as_ptr(),
            stat.as_mut_ptr(),
            libc::AT_SYMLINK_NOFOLLOW,
        )
    };
    if result != 0 {
        return optional_entry(io::Error::last_os_error());
    }
    let stat = unsafe { stat.assume_init() };
    if stat.st_mode & libc::S_IFMT != libc::S_IFREG || stat.st_nlink != 1 {
        return Err(io::Error::new(
            ErrorKind::InvalidData,
            "unexpected staging entry",
        ));
    }
    Ok(Some(Revision {
        device: stat.st_dev as u64,
        inode: stat.st_ino as u64,
        size: stat.st_size as u64,
        modified: (stat.st_mtime as i64, stat.st_mtime_nsec as i64),
        changed: (stat.st_ctime as i64, stat.st_ctime_nsec as i64),
    }))
}

struct DirStream(*mut libc::DIR);

impl DirStream {
    fn open(directory: &File) -> io::Result<Self> {
        // Open an independent descriptor relative to the pinned directory.
        let stream_fd = open_at(directory, c".", DIRECTORY_FLAGS)?
            .ok_or_else(|| io::Error::from(ErrorKind::NotFound))?;
        let stream = unsafe { libc::fdopendir(stream_fd.as_raw_fd()) };
        if stream.is_null() {
            return Err(io::Error::last_os_error());
        }
        let _ = stream_fd.into_raw_fd(); // fdopendir takes ownership on success.
        Ok(Self(stream))
    }

    fn next(&mut self) -> io::Result<Option<&CStr>> {
        // readdir returns NULL on both error and EOF. errno is thread-local,
        // and the entry pointer is valid until the next read or the stream closes.
        unsafe {
            #[cfg(target_os = "android")]
            let errno = libc::__errno();
            #[cfg(target_os = "linux")]
            let errno = libc::__errno_location();
            *errno = 0;
            let entry = libc::readdir(self.0);
            if entry.is_null() {
                let errno = *errno;
                return if errno == 0 {
                    Ok(None)
                } else {
                    Err(io::Error::from_raw_os_error(errno))
                };
            }
            Ok(Some(CStr::from_ptr((*entry).d_name.as_ptr())))
        }
    }
}

impl Drop for DirStream {
    fn drop(&mut self) {
        // The stream owns the dedicated descriptor.
        unsafe { libc::closedir(self.0) };
    }
}

fn scan(
    directory: &File,
    indexed: &HashSet<&str>,
    limit: usize,
) -> io::Result<(BTreeSet<String>, bool)> {
    let mut stream = DirStream::open(directory)?;
    let mut candidates = BTreeSet::new();
    let mut entries = 0;
    loop {
        let name = match stream.next() {
            Ok(Some(name)) => name,
            Ok(None) => return Ok((candidates, false)),
            Err(_) => return Ok((candidates, true)),
        };
        if matches!(name.to_bytes(), b"." | b"..") {
            continue;
        }
        if entries == limit {
            return Ok((candidates, true));
        }
        entries += 1;
        if let Some(key) = name.to_str().ok().and_then(staging_key) {
            if !indexed.contains(key) {
                candidates.insert(key.to_owned());
            }
        }
    }
}

struct BoundEntry {
    name: CString,
    // Keep an open descriptor so a replacement cannot reuse the inode while
    // validating the complete set and unlinking it.
    pin: Option<File>,
    revision: Option<Revision>,
}

impl BoundEntry {
    fn capture(directory: &File, name: CString) -> Result<Self> {
        let revision = entry_at(directory, &name)?;
        let pin = match &revision {
            Some(expected) => {
                let file = open_at(directory, &name, FILE_FLAGS)?.ok_or_else(invalid)?;
                let metadata = file.metadata()?;
                if !metadata.is_file()
                    || metadata.nlink() != 1
                    || Revision::read(&metadata) != *expected
                {
                    return Err(invalid());
                }
                Some(file)
            }
            None => None,
        };
        Ok(Self {
            name,
            pin,
            revision,
        })
    }

    fn verify(&self, directory: &File) -> Result<()> {
        if entry_at(directory, &self.name)? != self.revision {
            return Err(invalid());
        }
        Ok(())
    }
}

fn discard_key(
    path: &Path,
    directory: &File,
    key: &str,
    still_bound: impl Fn() -> Result<()>,
) -> Result<()> {
    let target = path.join(format!("{key}.mp4"));
    // The writer holds the same guard through publication. A busy key
    // returns an error immediately, including a writer waiting for INDEX.
    let _owner = download::DownloadGuard::acquire(&target)?;
    let group = NAMES
        .iter()
        .map(|(prefix, suffix)| {
            let name = CString::new(format!("{prefix}{key}{suffix}")).map_err(|_| invalid())?;
            BoundEntry::capture(directory, name)
        })
        .collect::<Result<Vec<_>>>()?;
    if group.iter().all(|entry| entry.pin.is_none()) {
        return Err(invalid());
    }
    still_bound()?;
    for entry in &group {
        entry.verify(directory)?;
    }
    for entry in &group {
        if entry.pin.is_some() {
            entry.verify(directory)?;
            // POSIX has no conditional unlink by inode. The app guard
            // serializes writers; using the bound FD also keeps a directory
            // pathname replacement from redirecting the unlink.
            if unsafe { libc::unlinkat(directory.as_raw_fd(), entry.name.as_ptr(), 0) } != 0 {
                return Err(io::Error::last_os_error().into());
            }
        }
    }
    Ok(())
}

fn directory_identity(file: &File) -> io::Result<(u64, u64)> {
    let metadata = file.metadata()?;
    Ok((metadata.dev(), metadata.ino()))
}

fn open_root(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(DIRECTORY_FLAGS)
        .open(path)
}

/// Explicit host cleanup for exact managed scratch groups. Read the raw index
/// without preparing the library, replaying retirements, or mutating its index.
pub fn discard_unindexed_staging(root: &Path) -> Result<StagingCleanup> {
    discard_unindexed_staging_with_sync(root, File::sync_all)
}

fn discard_unindexed_staging_with_sync(
    root: &Path,
    sync: impl FnOnce(&File) -> io::Result<()>,
) -> Result<StagingCleanup> {
    let root = root.canonicalize()?;
    // Exclude the cold sweep and index changes for the duration of cleanup.
    let _prepared = PREPARED.lock().map_err(|_| invalid())?;
    let _index = INDEX.lock().map_err(|_| invalid())?;
    let root_fd = open_root(&root)?;
    let root_identity = directory_identity(&root_fd)?;
    let Some(directory) = open_at(&root_fd, c"offline-media", DIRECTORY_FLAGS)? else {
        return Ok(StagingCleanup::default());
    };
    let dir_identity = directory_identity(&directory)?;
    // openat(O_NOFOLLOW) treats a dangling or in-root symlink as an error.
    // A corrupt or unreadable raw index is also a hard stop before any unlink.
    let index_name = c"downloads.json";
    let records = match entry_at(&root_fd, index_name)? {
        Some(expected) => {
            let file = open_at(&root_fd, index_name, FILE_FLAGS)?.ok_or_else(invalid)?;
            if Revision::read(&file.metadata()?) != expected {
                return Err(invalid());
            }
            let records = storage::read_download_index_file(file)?;
            if entry_at(&root_fd, index_name)?.as_ref() != Some(&expected) {
                return Err(invalid());
            }
            records
        }
        None => Vec::new(),
    };
    let indexed = records
        .iter()
        .map(|record| record.storage_key.as_str())
        .collect();
    let (candidates, scan_incomplete) = scan(&directory, &indexed, MAX_ENTRIES)?;
    let mut result = StagingCleanup {
        scan_incomplete,
        ..StagingCleanup::default()
    };
    let path = root.join("offline-media");
    let still_bound = || {
        let current_root = open_root(&root)?;
        let current_dir =
            open_at(&current_root, c"offline-media", DIRECTORY_FLAGS)?.ok_or_else(invalid)?;
        if directory_identity(&current_root)? != root_identity
            || directory_identity(&current_dir)? != dir_identity
        {
            return Err(invalid());
        }
        Ok(())
    };
    for key in candidates {
        if discard_key(&path, &directory, &key, still_bound).is_ok() {
            result.keys_cleared += 1;
        } else {
            result.keys_not_cleared += 1;
        }
    }
    // Failed keys may have been partially unlinked too. Attempt to sync all
    // mutations, and never report successful cleanup without a durable unlink.
    still_bound()?;
    if let Err(error) = sync(&directory) {
        // A previous call may have unlinked its last candidate before its
        // directory sync failed. A zero-candidate retry must still sync and
        // cannot report success if durability remains unknown.
        if result.keys_cleared + result.keys_not_cleared == 0 {
            return Err(error.into());
        }
        result.keys_not_cleared += result.keys_cleared;
        result.keys_cleared = 0;
    }
    still_bound()?;
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::DownloadRecord;
    use std::{fs, os::unix::fs::symlink, path::PathBuf};

    struct Fixture {
        root: PathBuf,
        dir: PathBuf,
    }

    impl Fixture {
        fn create(case: &str) -> Self {
            let root = std::env::temp_dir()
                .join(format!("aggregate-staging-{case}-{}", std::process::id()));
            let dir = root.join("offline-media");
            fs::create_dir_all(&dir).unwrap();
            Self {
                root: root.canonicalize().unwrap(),
                dir: dir.canonicalize().unwrap(),
            }
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            fs::remove_dir_all(&self.root).unwrap();
        }
    }

    fn key(character: char) -> String {
        format!("dl_{}", character.to_string().repeat(48))
    }

    #[test]
    fn only_unindexed_inactive_scratch_groups_are_cleared() {
        let case = Fixture::create("groups");
        let cleared = key('a');
        let all: Vec<_> = NAMES
            .iter()
            .map(|(prefix, suffix)| case.dir.join(format!("{prefix}{cleared}{suffix}")))
            .collect();
        for path in &all {
            fs::write(path, "scratch").unwrap();
        }
        let indexed = key('b');
        let busy = key('c');
        let conflict = key('d');
        let indexed_part = case.dir.join(format!("{indexed}.mp4.part"));
        let busy_part = case.dir.join(format!("{busy}.mp4.part"));
        let conflict_part = case.dir.join(format!("{conflict}.mp4.part"));
        let generation = case.dir.join(format!("g{}.mp4", "a".repeat(32)));
        let provisional = case.dir.join(format!("p{}.mp4", "a".repeat(32)));
        let unrelated = case.dir.join("dl_ABC.mp4.part");
        let unrelated_root = case.root.join(format!("{cleared}.mp4"));
        let retirement = case.root.join("offline-retirements.json");
        for path in [
            &indexed_part,
            &busy_part,
            &conflict_part,
            &generation,
            &provisional,
            &unrelated,
            &unrelated_root,
            &retirement,
        ] {
            fs::write(path, "keep").unwrap();
        }
        let link = case.dir.join(format!(".{conflict}.mp4.resume"));
        symlink(&unrelated_root, &link).unwrap();
        // The recorded generation is absent. The raw record still owns its key.
        storage::save_downloads(
            &case.root,
            &[DownloadRecord {
                storage_key: indexed,
                generation: format!("g{}", "e".repeat(32)),
                total: 42,
                ..Default::default()
            }],
        )
        .unwrap();
        let index = case.root.join("downloads.json");
        let index_before = fs::read(&index).unwrap();
        let target = case.dir.join(format!("{busy}.mp4"));
        let _busy = download::DownloadGuard::acquire(&target).unwrap();

        assert_eq!(
            discard_unindexed_staging(&case.root).unwrap(),
            StagingCleanup {
                keys_cleared: 1,
                keys_not_cleared: 2,
                scan_incomplete: false,
            },
        );
        assert!(all.iter().all(|path| !path.exists()));
        for path in [
            &indexed_part,
            &busy_part,
            &conflict_part,
            &generation,
            &provisional,
            &unrelated,
            &unrelated_root,
            &retirement,
        ] {
            assert_eq!(fs::read(path).unwrap(), b"keep");
        }
        assert_eq!(fs::read_link(link).unwrap(), unrelated_root);
        assert_eq!(fs::read(index).unwrap(), index_before);
    }

    #[test]
    fn retry_syncs_even_after_all_staging_names_are_gone() {
        let case = Fixture::create("retry-sync");
        let path = case.dir.join(format!("{}.mp4.part", key('a')));
        fs::write(&path, b"scratch").unwrap();
        let fail = |_: &File| Err(io::Error::other("injected sync failure"));
        let first = discard_unindexed_staging_with_sync(&case.root, fail).unwrap();
        assert_eq!(first.keys_cleared, 0);
        assert_eq!(first.keys_not_cleared, 1);
        assert!(!path.exists());
        assert!(discard_unindexed_staging_with_sync(&case.root, fail).is_err());
        assert_eq!(
            discard_unindexed_staging(&case.root).unwrap(),
            StagingCleanup::default()
        );
    }

    #[test]
    fn empty_cleanup_rejects_directory_replaced_during_sync() {
        let case = Fixture::create("sync-swapped");
        let old = case.root.join("old-directory");
        let result = discard_unindexed_staging_with_sync(&case.root, |dir| {
            fs::rename(&case.dir, &old)?;
            fs::create_dir(&case.dir)?;
            dir.sync_all()
        });
        assert!(result.is_err());
        assert!(old.is_dir());
        assert!(case.dir.is_dir());
    }

    #[test]
    fn malformed_and_symlinked_indexes_fail_before_unlink() {
        let case = Fixture::create("bad-index");
        let stage = case.dir.join(format!("{}.mp4", key('a')));
        let index = case.root.join("downloads.json");
        fs::write(&stage, "keep").unwrap();
        fs::write(&index, "{").unwrap();
        assert!(discard_unindexed_staging(&case.root).is_err());
        fs::remove_file(&index).unwrap();
        let other = case.root.join("alternate.json");
        fs::write(&other, "[]").unwrap();
        symlink(&other, &index).unwrap();
        assert!(discard_unindexed_staging(&case.root).is_err());
        assert_eq!(fs::read(stage).unwrap(), b"keep");
    }

    #[test]
    fn symlinked_media_directory_is_preserved() {
        let case = Fixture::create("directory-link");
        let other = case.root.join("other");
        fs::rename(&case.dir, &other).unwrap();
        symlink(&other, &case.dir).unwrap();
        let stage = other.join(format!("{}.mp4", key('a')));
        fs::write(&stage, "keep").unwrap();
        assert!(discard_unindexed_staging(&case.root).is_err());
        assert_eq!(fs::read(stage).unwrap(), b"keep");
    }

    #[test]
    fn replacement_file_with_same_size_is_never_unlinked() {
        let case = Fixture::create("replacement");
        let key = key('a');
        let first = case.dir.join(format!(".{key}.mp4.resume"));
        let changed = case.dir.join(format!("{key}.mp4"));
        fs::write(&first, "keep").unwrap();
        fs::write(&changed, "old!").unwrap();
        let directory = open_root(&case.dir).unwrap();
        let result = discard_key(&case.dir, &directory, &key, || {
            fs::remove_file(&changed)?;
            fs::write(&changed, "new!")?;
            Ok(())
        });
        assert!(result.is_err());
        assert_eq!(fs::read(first).unwrap(), b"keep");
        assert_eq!(fs::read(changed).unwrap(), b"new!");
    }

    #[test]
    fn scanning_is_bounded_and_keeps_the_original_directory_identity() {
        let case = Fixture::create("bounded");
        let original = open_root(&case.dir).unwrap();
        fs::write(case.dir.join(format!("{}.mp4", key('a'))), "one").unwrap();
        fs::write(case.dir.join(format!("{}.mp4", key('b'))), "two").unwrap();
        let old = case.root.join("replaced");
        fs::rename(&case.dir, &old).unwrap();
        fs::create_dir(&case.dir).unwrap();
        fs::write(case.dir.join(format!("{}.mp4", key('c'))), "new").unwrap();
        let (subset, incomplete) = scan(&original, &HashSet::new(), 1).unwrap();
        assert_eq!(subset.len(), 1);
        assert!(incomplete);
        let (all, incomplete) = scan(&original, &HashSet::new(), 2).unwrap();
        assert_eq!(all, BTreeSet::from([key('a'), key('b')]));
        assert!(!incomplete);
    }
}
