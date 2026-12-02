//! App-private storage. Every path is derived from a caller-supplied root and
//! checked to remain inside it, so a stored name can never escape the sandbox.

use crate::error::{CoreError, Result};
use crate::model::{Card, InstalledPlugin, Settings};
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
    let canonical_root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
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
    fn card_cache_round_trip_and_cap() {
        let root = std::env::temp_dir().join(format!("sc-cards-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let cards: Vec<Card> = (0..250)
            .map(|i| Card {
                id: format!("id{i}"),
                title: format!("title {i}"),
                ..Default::default()
            })
            .collect();
        save_cards(&root, "history", &cards).unwrap();
        let loaded = load_cards(&root, "history").unwrap();
        assert_eq!(loaded.len(), 200, "card cache must be capped");
        assert_eq!(loaded.first().unwrap().id, "id50");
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
}
