//! Offline export from a copy of the app-private legacy plugins.json.
mod shared;

use std::{
    fs,
    io::{self, Write},
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
};

struct PendingFile {
    path: PathBuf,
    published: bool,
}
impl Drop for PendingFile {
    fn drop(&mut self) {
        if !self.published {
            let _ = fs::remove_file(&self.path);
        }
    }
}
static NEXT: AtomicU64 = AtomicU64::new(0);

fn publish_manifest(
    path: &Path,
    write: impl FnOnce(&mut fs::File) -> io::Result<()>,
) -> io::Result<()> {
    let dir = path
        .parent()
        .ok_or_else(|| io::Error::other("missing destination directory"))?;
    let mut file = None;
    for _ in 0..32 {
        let temp = dir.join(format!(
            ".recover-{}-{}.tmp",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        let mut options = fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        match options.open(&temp) {
            Ok(f) => {
                file = Some((
                    PendingFile {
                        path: temp,
                        published: false,
                    },
                    f,
                ));
                break;
            }
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    let (mut temp, mut file) = file.ok_or_else(|| {
        io::Error::new(io::ErrorKind::AlreadyExists, "temporary path unavailable")
    })?;
    write(&mut file)?;
    file.sync_all()?;
    drop(file);
    publish_without_replacing(&temp.path, path)?;
    // After rename the source path is no longer ours; do not unlink a new file
    // that a concurrent writer might place at that name.
    temp.published = cfg!(any(target_os = "linux", target_os = "android"));
    #[cfg(any(target_os = "linux", target_os = "android"))]
    fs::File::open(dir)?.sync_all()?;
    Ok(())
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn sync_export_parent(destination: &Path) -> io::Result<()> {
    let parent = destination
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    fs::File::open(parent)?.sync_all()
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn sync_export_parent(_: &Path) -> io::Result<()> {
    Ok(())
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn publish_without_replacing(source: &Path, target: &Path) -> io::Result<()> {
    use std::{ffi::CString, os::unix::ffi::OsStrExt};
    let from = CString::new(source.as_os_str().as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "NUL in path"))?;
    let to = CString::new(target.as_os_str().as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "NUL in path"))?;
    #[cfg(target_os = "linux")]
    let flags: libc::c_uint = libc::RENAME_NOREPLACE;
    #[cfg(target_os = "android")]
    let flags: libc::c_uint = libc::RENAME_NOREPLACE as libc::c_uint;
    // RENAME_NOREPLACE is atomic and cannot overwrite an existing output.
    #[cfg(target_os = "linux")]
    let r = unsafe {
        libc::renameat2(
            libc::AT_FDCWD,
            from.as_ptr(),
            libc::AT_FDCWD,
            to.as_ptr(),
            flags,
        )
    };
    // Android's libc exposes the wrapper only from API 30, whereas the
    // repository's cargo-ndk invocation links the binary against API 21.
    // The kernel syscall preserves the same no-replace semantics; an older
    // kernel or a denied syscall fails rather than falling back to overwrite.
    #[cfg(target_os = "android")]
    let r = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            libc::AT_FDCWD,
            from.as_ptr(),
            libc::AT_FDCWD,
            to.as_ptr(),
            flags,
        )
    };
    if r != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn publish_without_replacing(source: &Path, target: &Path) -> io::Result<()> {
    // A link is created only if the target name does not already exist. The
    // PendingFile removes our temporary name afterward.
    fs::hard_link(source, target)
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let [source, destination] = args.as_slice() else {
        return Err("usage: recover-plugins plugins.json NEW_DIRECTORY".into());
    };
    let source = shared::open_regular(Path::new(source))?;
    let destination = Path::new(destination);
    // Mutable only on Unix, where the mode is narrowed before create().
    #[allow(unused_mut)]
    let mut directory = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        directory.mode(0o700);
    }
    directory.create(destination)?;
    let mut count: usize = 0;
    let mut needs_review = 0;
    secure_core::storage::visit_legacy_plugins(source, |plugin, compatible| {
        let prefix = if compatible {
            "manifest"
        } else {
            needs_review += 1;
            "needs-review"
        };
        let path = destination.join(format!("{prefix}-{count:06}.json"));
        let bytes = serde_json::to_vec(&plugin.manifest)?;
        publish_manifest(&path, |file| file.write_all(&bytes))?;
        count += 1;
        Ok(())
    })
    .map_err(|error| {
        io::Error::other(format!("export failed after {count} completed files; current file may also have been published; preserved outputs in {}; retry with a new directory: {error}", destination.display()))
    })?;
    sync_export_parent(destination).map_err(|error| {
        io::Error::other(format!(
            "export directory parent sync failed; preserved outputs in {}: {error}",
            destination.display()
        ))
    })?;
    println!("Exported {count} checksum-matched manifests ({needs_review} require review); original library unchanged.");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn export_parent_sync_handles_single_component_and_missing_parent() {
        assert!(sync_export_parent(Path::new("relative-export")).is_ok());
        let root =
            std::env::temp_dir().join(format!("missing-export-parent-{}", std::process::id()));
        assert!(sync_export_parent(&root.join("export")).is_err());
    }

    #[test]
    fn failed_write_preserves_completed_output_and_removes_temporary_file() {
        let root =
            std::env::temp_dir().join(format!("recovery-atomic-failure-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let previous = root.join("manifest-000000.json");
        fs::write(&previous, b"finished").unwrap();
        let dest = root.join("manifest-000001.json");
        assert!(publish_manifest(&dest, |f| {
            f.write_all(b"partial")?;
            Err(io::Error::other("disk full"))
        })
        .is_err());
        assert!(!dest.exists());
        assert_eq!(fs::read(&previous).unwrap(), b"finished");
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn collision_preserves_existing_destination() {
        let root =
            std::env::temp_dir().join(format!("recovery-atomic-collision-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dest = root.join("manifest-000000.json");
        fs::write(&dest, b"existing").unwrap();
        let error = publish_manifest(&dest, |f| f.write_all(b"new")).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(fs::read(&dest).unwrap(), b"existing");
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }
}
