//! App-private storage. Every path is derived from a caller-supplied root and
//! checked to remain inside it, so a stored name can never escape the sandbox.

use crate::error::{CoreError, Result};
use crate::model::{InstalledPlugin, Settings};
use std::collections::BTreeSet;
use std::fs;
use std::path::{Component, Path, PathBuf};

/// Reject any relative path that tries to leave `root`. Absolute paths,
/// `..`, and prefix lookalikes are all denied before touching the filesystem.
pub fn confined_path(root: &Path, relative: &str) -> Result<PathBuf> {
    let rel = Path::new(relative);
    if rel.is_absolute() {
        return Err(CoreError::Storage("absolute path denied".into()));
    }
    let mut out = root.to_path_buf();
    for part in rel.components() {
        match part {
            Component::Normal(p) => out.push(p),
            Component::CurDir => {}
            _ => return Err(CoreError::Storage("path traversal denied".into())),
        }
    }
    let canonical_root = root
        .canonicalize()
        .unwrap_or_else(|_| root.to_path_buf());
    let canonical_out = out.canonicalize().unwrap_or_else(|_| out.clone());
    if !canonical_out.starts_with(&canonical_root) {
        return Err(CoreError::Storage("path escaped root".into()));
    }
    Ok(out)
}

fn read_json<T: serde::de::DeserializeOwned>(path: &Path) -> Result<Option<T>> {
    if !path.exists() {
        return Ok(None);
    }
    let raw = fs::read(path)?;
    serde_json::from_slice(&raw)
        .map(Some)
        .map_err(CoreError::Json)
}

fn write_json<T: serde::Serialize>(path: &Path, value: &T) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let raw = serde_json::to_vec_pretty(value)?;
    fs::write(path, raw)?;
    Ok(())
}

pub fn load_settings(root: &Path) -> Result<Settings> {
    Ok(read_json::<Settings>(&confined_path(root, "settings.json")?)?
        .unwrap_or_default())
}

pub fn save_settings(root: &Path, settings: &Settings) -> Result<()> {
    write_json(&confined_path(root, "settings.json")?, settings)
}

pub fn load_plugins(root: &Path) -> Result<Vec<InstalledPlugin>> {
    Ok(read_json::<Vec<InstalledPlugin>>(&confined_path(
        root,
        "plugins.json",
    )?)?
    .unwrap_or_default())
}

pub fn save_plugins(root: &Path, plugins: &[InstalledPlugin]) -> Result<()> {
    write_json(&confined_path(root, "plugins.json")?, &plugins)
}

pub fn watched_set(root: &Path) -> Result<BTreeSet<String>> {
    Ok(read_json::<BTreeSet<String>>(&confined_path(root, "watched.json")?)?
        .unwrap_or_default())
}

pub fn mark_watched(root: &Path, id: &str, watched: bool) -> Result<()> {
    let mut set = watched_set(root)?;
    if watched {
        set.insert(id.to_string());
    } else {
        set.remove(id);
    }
    write_json(&confined_path(root, "watched.json")?, &set)
}

pub fn favorite_set(root: &Path) -> Result<BTreeSet<String>> {
    Ok(read_json::<BTreeSet<String>>(&confined_path(root, "favorites.json")?)?
        .unwrap_or_default())
}

pub fn toggle_favorite(root: &Path, id: &str) -> Result<bool> {
    let mut set = favorite_set(root)?;
    let now = if set.remove(id) {
        false
    } else {
        set.insert(id.to_string());
        true
    };
    write_json(&confined_path(root, "favorites.json")?, &set)?;
    Ok(now)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn traversal_is_blocked_before_filesystem_access() {
        let root = Path::new("/tmp/secure-client-root");
        assert!(confined_path(root, "../secret").is_err());
        assert!(confined_path(root, "/etc/passwd").is_err());
        assert!(confined_path(root, "a/../../b").is_err());
        assert!(confined_path(root, "a/b.json").is_ok());
    }

    #[test]
    fn settings_round_trip_in_private_dir() {
        let root = std::env::temp_dir().join(format!("sc-test-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let mut s = Settings::default();
        s.quality = 1080;
        s.hide_watched = false;
        save_settings(&root, &s).unwrap();
        let loaded = load_settings(&root).unwrap();
        assert_eq!(loaded.quality, 1080);
        assert!(!loaded.hide_watched);
        let _ = fs::remove_dir_all(&root);
    }
}
