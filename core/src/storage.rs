//! App-private storage. Every path is derived from a caller-supplied root and
//! checked to remain inside it, so a stored name can never escape the sandbox.

use crate::error::{CoreError, Result};
use crate::model::{Card, DownloadRecord, InstalledPlugin, Settings};
use std::collections::BTreeSet;
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

/// Reject any relative path that tries to leave `root`. Absolute paths,
/// `..`, and prefix lookalikes are all denied before touching the filesystem.
///
/// Android's app-private root (`getFilesDir()` -> `/data/user/0/<pkg>/files`)
/// is a symlink to `/data/data/<pkg>/files`. A file that has not been created
/// yet cannot be canonicalised, so comparing its unresolved path against a
/// canonicalised root spans two namespaces and rejects every first write.
/// Resolve the root once, then validate the target through its nearest
/// existing ancestor and build the final path inside the canonical root.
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

    // Enforce canonical containment only when the root exists. On Android the
    // app-private root always does; when it is absent (pure-lexical callers)
    // there is no symlink to traverse, so the Component check above is the
    // complete boundary.
    if let Ok(canonical_root) = root.canonicalize() {
        // Walk up to the nearest existing ancestor. `symlink_metadata` (unlike
        // `exists`) also reports a dangling symlink, so a symlink at any level
        // is canonicalised and checked rather than silently traversed.
        let mut ancestor = out.as_path();
        let mut suffix: Vec<OsString> = Vec::new();
        while ancestor.symlink_metadata().is_err() {
            match ancestor.file_name() {
                Some(name) => suffix.push(name.to_os_string()),
                None => return Err(CoreError::Storage("path escaped root".into())),
            }
            ancestor = ancestor
                .parent()
                .ok_or_else(|| CoreError::Storage("path escaped root".into()))?;
        }
        let canonical_ancestor = ancestor
            .canonicalize()
            .map_err(|_| CoreError::Storage("path unavailable".into()))?;
        if !canonical_ancestor.starts_with(&canonical_root) {
            return Err(CoreError::Storage("path escaped root".into()));
        }
        let mut resolved = canonical_ancestor;
        for name in suffix.into_iter().rev() {
            resolved.push(name);
        }
        return Ok(resolved);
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

/// Remove only the temporary file owned by this write on failure or unwind.
struct TempPath {
    path: PathBuf,
    published: bool,
}

impl Drop for TempPath {
    fn drop(&mut self) {
        if !self.published {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// Write beside the destination, then atomically publish the complete file.
fn atomic_write_with(
    path: &Path,
    write: impl FnOnce(&mut File) -> io::Result<()>,
) -> io::Result<()> {
    let parent = path
        .parent()
        .ok_or_else(|| io::Error::other("missing parent directory"))?;
    fs::create_dir_all(parent)?;
    static NEXT_TEMP: AtomicU64 = AtomicU64::new(0);
    let mut opened = None;
    for _ in 0..32 {
        let name = format!(
            ".secure-write-{}-{}.tmp",
            std::process::id(),
            NEXT_TEMP.fetch_add(1, Ordering::Relaxed)
        );
        let candidate = parent.join(name);
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&candidate)
        {
            Ok(file) => {
                opened = Some((
                    TempPath {
                        path: candidate,
                        published: false,
                    },
                    file,
                ));
                break;
            }
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(error),
        }
    }
    let (mut temp, mut file) = opened.ok_or_else(|| {
        io::Error::new(io::ErrorKind::AlreadyExists, "temporary file unavailable")
    })?;
    write(&mut file)?;
    file.sync_all()?;
    drop(file);
    fs::rename(&temp.path, path)?;
    temp.published = true;
    Ok(())
}

fn write_json<T: serde::Serialize + ?Sized>(path: &Path, value: &T) -> Result<()> {
    let raw = serde_json::to_vec_pretty(value)?;
    atomic_write_with(path, |file| file.write_all(&raw))?;
    Ok(())
}

pub fn load_settings(root: &Path) -> Result<Settings> {
    Ok(read_json::<Settings>(&confined_path(root, "settings.json")?)?.unwrap_or_default())
}

pub fn save_settings(root: &Path, settings: &Settings) -> Result<()> {
    write_json(&confined_path(root, "settings.json")?, settings)
}

pub fn load_plugins(root: &Path) -> Result<Vec<InstalledPlugin>> {
    let plugins = read_json::<Vec<InstalledPlugin>>(&confined_path(root, "plugins.json")?)?
        .unwrap_or_default();
    // plugins.json lives in app-private storage, but a tampered or partially
    // written file must never reach the runtime allowlist. Re-validate every
    // manifest and drop entries whose stored checksum no longer matches the
    // canonical manifest bytes.
    let mut verified = Vec::with_capacity(plugins.len());
    for plugin in plugins {
        if crate::plugin::validate_manifest(&plugin.manifest).is_err() {
            continue;
        }
        let canonical = serde_json::to_vec(&plugin.manifest)?;
        let expected = crate::plugin::checksum(&canonical);
        if expected != plugin.checksum {
            continue;
        }
        verified.push(plugin);
    }
    Ok(verified)
}

pub fn save_plugins(root: &Path, plugins: &[InstalledPlugin]) -> Result<()> {
    write_json(&confined_path(root, "plugins.json")?, &plugins)
}

pub fn watched_set(root: &Path) -> Result<BTreeSet<String>> {
    Ok(read_json::<BTreeSet<String>>(&confined_path(root, "watched.json")?)?.unwrap_or_default())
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
    Ok(read_json::<BTreeSet<String>>(&confined_path(root, "favorites.json")?)?.unwrap_or_default())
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

/// Cached card snapshots keep favorites/history usable after a restart. The
/// id sets above remain the authority; these are display payloads only and are
/// never used as a network or capability source.
pub fn load_cards(root: &Path, name: &str) -> Result<Vec<Card>> {
    let file = match name {
        "favorites" => "favorite_cards.json",
        "history" => "history_cards.json",
        _ => return Err(CoreError::Storage("unknown card store".into())),
    };
    Ok(read_json::<Vec<Card>>(&confined_path(root, file)?)?.unwrap_or_default())
}

pub fn save_cards(root: &Path, name: &str, cards: &[Card]) -> Result<()> {
    let file = match name {
        "favorites" => "favorite_cards.json",
        "history" => "history_cards.json",
        _ => return Err(CoreError::Storage("unknown card store".into())),
    };
    // Bound the cache so a long-lived install cannot grow without limit.
    let capped = if cards.len() > 200 {
        &cards[cards.len() - 200..]
    } else {
        cards
    };
    write_json(&confined_path(root, file)?, &capped)
}

fn read_downloads(root: &Path) -> Result<Vec<DownloadRecord>> {
    Ok(
        read_json::<Vec<DownloadRecord>>(&confined_path(root, "downloads.json")?)?
            .unwrap_or_default(),
    )
}

pub fn save_downloads(root: &Path, records: &[DownloadRecord]) -> Result<()> {
    write_json(&confined_path(root, "downloads.json")?, records)
}

/// Offline library records. Each entry is re-verified on load so a record
/// whose media file was removed or truncated never reaches the UI as playable.
pub fn load_downloads(root: &Path) -> Result<Vec<DownloadRecord>> {
    let mut verified = Vec::new();
    for record in read_downloads(root)? {
        if let Some(key) = download_storage_name(&record) {
            if crate::download::verify_file(root, key).unwrap_or(0) > 0 {
                verified.push(record);
            }
        }
    }
    Ok(verified)
}

pub(crate) fn download_storage_name(record: &DownloadRecord) -> Option<&str> {
    if record.storage_key.is_empty() {
        return Some(&record.title);
    }
    let hex = record.storage_key.strip_prefix("dl_")?;
    (hex.len() == 48
        && hex
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)))
    .then_some(record.storage_key.as_str())
}

/// Add or replace one record keyed by storage identity, bounded to the newest 200. Uses
/// the raw store, not the UI-filtered view, so in-progress entries survive.
pub fn upsert_download(root: &Path, record: DownloadRecord) -> Result<Vec<DownloadRecord>> {
    let key = download_storage_name(&record)
        .ok_or_else(|| CoreError::Storage("invalid download storage key".into()))?;
    let mut records = read_downloads(root)?;
    records.retain(|r| download_storage_name(r) != Some(key));
    records.push(record);
    if records.len() > 200 {
        let excess = records.len() - 200;
        records.drain(..excess);
    }
    save_downloads(root, &records)?;
    Ok(records)
}

/// Remove a record and its app-private media file. Deletion goes through the
/// same confined path used by the downloader, so a title cannot escape root.
pub fn remove_download(root: &Path, key: &str) -> Result<Vec<DownloadRecord>> {
    crate::download::remove_files(root, key)?;
    let mut records = read_downloads(root)?;
    records.retain(|r| download_storage_name(r) != Some(key));
    save_downloads(root, &records)?;
    Ok(records)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn interrupted_write_keeps_existing_json_and_removes_temporary_file() {
        let root = std::env::temp_dir().join(format!("sc-atomic-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.join("settings.json");
        fs::write(&path, br#"{"previous":true}"#).unwrap();
        let result = atomic_write_with(&path, |file| {
            file.write_all(br#"{"partial":"#)?;
            Err(io::Error::other("simulated write failure"))
        });
        assert!(result.is_err());
        let existing: serde_json::Value = read_json(&path).unwrap().unwrap();
        assert_eq!(existing, serde_json::json!({"previous": true}));
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn simultaneous_writes_only_publish_complete_json() {
        let root = std::env::temp_dir().join(format!("sc-atomic-parallel-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.join("settings.json");
        write_json(
            &path,
            &serde_json::json!({"writer": 0, "payload": "initial"}),
        )
        .unwrap();
        let mut workers = Vec::new();
        for writer in 1..=3 {
            let path = path.clone();
            workers.push(std::thread::spawn(move || {
                for _ in 0..10 {
                    write_json(
                        &path,
                        &serde_json::json!({"writer": writer, "payload": "x".repeat(4096)}),
                    )
                    .unwrap();
                }
            }));
        }
        for _ in 0..100 {
            let value: serde_json::Value = read_json(&path).unwrap().unwrap();
            assert!(value["writer"].as_i64().is_some());
            assert!(value["payload"].as_str().is_some());
        }
        for worker in workers {
            worker.join().unwrap();
        }
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn settings_deserialize_with_missing_fields_uses_defaults() {
        // Kotlin's serializer omits fields equal to their default value.
        // A payload containing only a subset must still deserialize.
        let partial = r#"{"bridge_url":"","autoplay":false,"quality":720,"hide_watched":true,"download_dir":"","enabled_plugins":[],"confirmed_domains":[]}"#;
        let s: Settings = serde_json::from_str(partial).expect("partial settings must parse");
        assert_eq!(s.bridge_url, "");
        assert_eq!(s.quality, 720);
        assert!(s.hide_watched);
        assert_eq!(s.theme_mode, "system");
        assert_eq!(s.palette, "dynamic");
        assert_eq!(s.connection_mode, "direct");

        // Even an empty object falls back entirely to defaults.
        let empty: Settings = serde_json::from_str("{}").expect("empty settings must parse");
        assert_eq!(empty, Settings::default());
    }

    #[test]
    fn traversal_is_blocked_before_filesystem_access() {
        let root = Path::new("/tmp/secure-client-root");
        assert!(confined_path(root, "../secret").is_err());
        assert!(confined_path(root, "/etc/passwd").is_err());
        assert!(confined_path(root, "a/../../b").is_err());
        assert!(confined_path(root, "a/b.json").is_ok());
    }

    #[test]
    fn card_cache_round_trip_and_cap() {
        let root = std::env::temp_dir().join(format!("sc-cards-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let cards: Vec<Card> = (0..250)
            .map(|i| Card {
                id: format!("id{i}"),
                title: format!("title {i}"),
                source_id: "source-a".into(),
                source_checksum: "checksum-a".into(),
                ..Default::default()
            })
            .collect();
        save_cards(&root, "history", &cards).unwrap();
        let loaded = load_cards(&root, "history").unwrap();
        assert_eq!(loaded.len(), 200, "card cache must be capped");
        assert_eq!(loaded.first().unwrap().id, "id50");
        assert_eq!(loaded.first().unwrap().source_id, "source-a");
        assert_eq!(loaded.first().unwrap().source_checksum, "checksum-a");
        assert!(load_cards(&root, "favorites").unwrap().is_empty());
        assert!(save_cards(&root, "unknown", &cards).is_err());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn tampered_plugin_checksum_is_dropped_on_load() {
        let root = std::env::temp_dir().join(format!("sc-plugin-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let raw = r#"{
          "schema":"1","id":"com.example.plugin.v1","name":"Example","version":"1.0.0",
          "kind":"site","permissions":["network:example.invalid","media:media.example.invalid"],
          "site":{
            "domains":["example.invalid"],"media_hosts":["media.example.invalid"],
            "endpoints":{"home":"https://{domain}/"},
            "selectors":{
              "card":{"selector":".item","extract":"text","multiple":true},
              "cardTitle":{"selector":".title","extract":"text","multiple":false},
              "cardLink":{"selector":"a","extract":"attr:href","multiple":false},
              "detailTitle":{"selector":"h1","extract":"text","multiple":false},
              "playerSource":{"selector":"source","extract":"attr:src","multiple":true}
            }
          }
        }"#;
        let mut plugin = crate::plugin::import_manifest(raw.as_bytes()).unwrap();
        save_plugins(&root, &[plugin.clone()]).unwrap();
        assert_eq!(load_plugins(&root).unwrap().len(), 1, "valid plugin loads");

        // A stored plugin whose checksum no longer matches its manifest must
        // never reach the runtime allowlist.
        plugin.checksum = "deadbeef".into();
        save_plugins(&root, &[plugin]).unwrap();
        assert!(
            load_plugins(&root).unwrap().is_empty(),
            "tampered plugin dropped"
        );
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn download_records_only_load_when_media_file_exists() {
        let root = std::env::temp_dir().join(format!("sc-dl-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let good = DownloadRecord {
            title: "video one".into(),
            storage_key: String::new(),
            quality: 720,
            total: 100,
            created_at: 1,
        };
        let ghost = DownloadRecord {
            title: "never downloaded".into(),
            ..Default::default()
        };
        // Seed records directly: load must drop the one without a media file.
        save_downloads(&root, &[good.clone(), ghost]).unwrap();
        let loaded = load_downloads(&root).unwrap();
        assert_eq!(loaded.len(), 0, "no media files exist yet");

        // Creating a real media file makes exactly that record playable again.
        let path = crate::download::media_path(&root, &good.title).unwrap();
        fs::write(&path, b"video bytes").unwrap();
        let loaded = load_downloads(&root).unwrap();
        assert_eq!(loaded.len(), 1);
        assert_eq!(loaded[0].title, "video one");

        // upsert replaces by title and bounds the newest 200.
        for i in 0..205 {
            upsert_download(
                &root,
                DownloadRecord {
                    title: format!("n{i}"),
                    ..Default::default()
                },
            )
            .unwrap();
        }
        // upsert bounds the raw store; load filters out records with no media
        // file, so verify the cap against the raw records, not the UI view.
        assert_eq!(read_downloads(&root).unwrap().len(), 200);

        // remove deletes both the record and its app-private file.
        let remaining = remove_download(&root, "video one").unwrap();
        assert!(remaining.iter().all(|r| r.title != "video one"));
        assert!(!path.exists(), "media file removed with the record");
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn same_title_downloads_are_independent_by_storage_key() {
        let root = std::env::temp_dir().join(format!("sc-dl-identity-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let a = DownloadRecord {
            title: "same title".into(),
            storage_key: format!("dl_{}", "a".repeat(48)),
            ..Default::default()
        };
        let b = DownloadRecord {
            title: "same title".into(),
            storage_key: format!("dl_{}", "b".repeat(48)),
            ..Default::default()
        };
        fs::write(
            crate::download::media_path(&root, &a.storage_key).unwrap(),
            b"one",
        )
        .unwrap();
        fs::write(
            crate::download::media_path(&root, &b.storage_key).unwrap(),
            b"two",
        )
        .unwrap();
        upsert_download(&root, a.clone()).unwrap();
        upsert_download(&root, b.clone()).unwrap();
        assert_eq!(load_downloads(&root).unwrap(), vec![a.clone(), b.clone()]);
        assert_eq!(
            remove_download(&root, &a.storage_key).unwrap(),
            vec![b.clone()]
        );
        assert_eq!(
            fs::read(crate::download::media_path(&root, &b.storage_key).unwrap()).unwrap(),
            b"two"
        );
        assert!(upsert_download(
            &root,
            DownloadRecord {
                storage_key: "../unsafe".into(),
                ..b
            }
        )
        .is_err());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn settings_round_trip_in_private_dir() {
        let root = std::env::temp_dir().join(format!("sc-test-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let s = Settings {
            quality: 1080,
            hide_watched: false,
            ..Default::default()
        };
        save_settings(&root, &s).unwrap();
        let loaded = load_settings(&root).unwrap();
        assert_eq!(loaded.quality, 1080);
        assert!(!loaded.hide_watched);
        let _ = fs::remove_dir_all(&root);
    }

    /// A first write creates a file that does not exist yet. On Android the
    /// app-private root (/data/user/0/<pkg>/files) is a symlinked path, so
    /// canonicalising it yields /data/data/<pkg>/files. If confinement
    /// canonicalises the *file* (which cannot resolve while absent) and
    /// compares it to the canonical root, the prefixes differ and every
    /// first write is rejected as "path escaped root". This reproduces
    /// settings/plugins failing to persist for the lifetime of the install.
    #[test]
    fn save_settings_through_nested_user_symlink() {
        // Android filesDir.absolutePath is /data/user/0/<pkg>/files, where
        // /data/user/0/<pkg> is a symlink to /data/data/<pkg>. Reproduce that
        // exact shape: the root's PARENT is the symlink, root itself is real.
        use std::os::unix::fs::symlink;
        let base = std::env::temp_dir().join(format!("sc-nested-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        let real_files = base.join("data/data/com.ygsandbox.secureclient/files");
        fs::create_dir_all(&real_files).unwrap();
        let real_pkg = base.join("data/data/com.ygsandbox.secureclient");
        let user_pkg = base.join("user/0/com.ygsandbox.secureclient");
        fs::create_dir_all(user_pkg.parent().unwrap()).unwrap();
        symlink(&real_pkg, &user_pkg).unwrap();
        let root = user_pkg.join("files"); // == filesDir.absolutePath

        let s = crate::model::Settings::default();
        save_settings(&root, &s).expect("save_settings must succeed through nested symlink");
        let loaded = load_settings(&root).expect("load_settings must read it back");
        assert_eq!(loaded.quality, s.quality);
        assert!(real_files.join("settings.json").exists());
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn confined_path_allows_new_file_under_symlinked_root() {
        use std::os::unix::fs::symlink;
        let base = std::env::temp_dir().join(format!("sc-confine-{}", std::process::id()));
        let real = base.join("real");
        let link = base.join("link");
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&real).unwrap();
        symlink(&real, &link).unwrap();

        let target = confined_path(&link, "settings.json").unwrap();
        let real_target = real.join("settings.json");
        assert_eq!(
            target, real_target,
            "target must resolve through the symlink"
        );
        fs::write(&target, b"{}").unwrap();
        assert!(real_target.exists(), "write must land in real dir");

        let _ = fs::remove_dir_all(&base);
    }

    /// A freshly imported plugin must survive save/load through the symlinked
    /// Android root. This is the end-to-end form of the "imported plugin
    /// disappears after restart" report: the first plugins.json write used to
    /// be rejected as "path escaped root", so the plugin never reached disk.
    #[test]
    fn plugin_survives_save_load_under_symlinked_root() {
        use std::os::unix::fs::symlink;
        let base = std::env::temp_dir().join(format!("sc-plugin-link-{}", std::process::id()));
        let real = base.join("real");
        let link = base.join("link");
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&real).unwrap();
        symlink(&real, &link).unwrap();

        let raw = r#"{
          "schema":"1","id":"com.example.plugin.v1","name":"Example","version":"1.0.0",
          "kind":"site","permissions":["network:example.invalid","media:media.example.invalid"],
          "site":{
            "domains":["example.invalid"],"media_hosts":["media.example.invalid"],
            "endpoints":{"home":"https://{domain}/"},
            "selectors":{
              "card":{"selector":".item","extract":"text","multiple":true},
              "cardTitle":{"selector":".title","extract":"text","multiple":false},
              "cardLink":{"selector":"a","extract":"attr:href","multiple":false},
              "detailTitle":{"selector":"h1","extract":"text","multiple":false},
              "playerSource":{"selector":"source","extract":"attr:src","multiple":true}
            }
          }
        }"#;
        let plugin = crate::plugin::import_manifest(raw.as_bytes()).unwrap();
        save_plugins(&link, std::slice::from_ref(&plugin)).unwrap();
        let loaded = load_plugins(&link).unwrap();
        assert_eq!(loaded.len(), 1, "plugin must load back from symlinked root");
        assert_eq!(loaded[0].manifest.id, plugin.manifest.id);
        assert_eq!(loaded[0].checksum, plugin.checksum);

        let _ = fs::remove_dir_all(&base);
    }

    /// A file that already exists but is a symlink pointing outside the root
    /// must still be rejected — the first-write fix must not weaken this.
    #[test]
    fn confined_path_rejects_existing_symlink_escaping_root() {
        use std::os::unix::fs::symlink;
        let base = std::env::temp_dir().join(format!("sc-escape-{}", std::process::id()));
        let root = base.join("root");
        let outside = base.join("outside.json");
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&root).unwrap();
        fs::write(&outside, b"secret").unwrap();
        symlink(&outside, root.join("evil.json")).unwrap();

        assert!(confined_path(&root, "evil.json").is_err());

        let _ = fs::remove_dir_all(&base);
    }
}
