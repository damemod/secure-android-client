use std::{
    fs::{File, OpenOptions},
    path::Path,
};

pub fn open_regular(path: &Path) -> Result<File, &'static str> {
    if !std::fs::metadata(path)
        .map_err(|_| "input unavailable")?
        .is_file()
    {
        return Err("expected regular file");
    }
    open_checked(path)
}

fn open_checked(path: &Path) -> Result<File, &'static str> {
    let mut options = OpenOptions::new();
    options.read(true);
    // The path can change after the initial metadata check. On supported
    // targets, do not wait for a FIFO writer before validating the descriptor.
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NONBLOCK);
    }
    let file = options.open(path).map_err(|_| "input unavailable")?;
    if !file.metadata().map_err(|_| "input unavailable")?.is_file() {
        return Err("expected regular file");
    }
    Ok(file)
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;
    use std::{ffi::CString, os::unix::ffi::OsStrExt, time::SystemTime};

    #[test]
    fn descriptor_check_rejects_a_fifo_without_waiting_for_a_writer() {
        let root = std::env::temp_dir().join(format!(
            "plugin-check-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(SystemTime::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&root).unwrap();
        let path = root.join("input");
        let encoded = CString::new(path.as_os_str().as_bytes()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(encoded.as_ptr(), 0o600) }, 0);
        let error = open_checked(&path).unwrap_err();
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(root).unwrap();
        assert_eq!(error, "expected regular file");
    }
}
