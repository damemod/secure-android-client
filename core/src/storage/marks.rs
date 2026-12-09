//! Independent watched and collection status libraries. Legacy status lives in
//! Android preferences, so it is requested only when its v2 file is absent.
use super::{
    confined_path,
    favorites_v2::{key, scoped_parts, split_scoped_tail},
    read_json, watched_set, write_json_with_format,
};
use crate::{CoreError, Result};
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, path::Path, sync::Mutex};

type Rows = BTreeMap<String, String>;
static WRITER: Mutex<()> = Mutex::new(());

#[derive(Deserialize, Copy, Clone)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    Watched,
    Status,
}
impl Kind {
    fn file(self) -> &'static str {
        match self {
            Self::Watched => "watched_v2.json",
            Self::Status => "favorite_status_v2.json",
        }
    }
}

#[derive(Default, Serialize, Deserialize, Debug, PartialEq)]
pub struct Marks {
    pub active: Rows,
    pub unresolved: Rows,
}

// A bare ID has the legacy interpretation. A single-element array is an
// explicitly active key, even if its unbound ID resembles a legacy scoped ID.
#[derive(Serialize, Deserialize)]
#[serde(untagged)]
enum WatchedRow<T> {
    Legacy(T),
    Active([T; 1]),
    // [source, id] is an explicitly scoped key. [UTF16 length, "source:id"]
    // is an explicitly *unbound* legacy-looking ID. Both take no more bytes
    // than the original JSON string "v1:<length>:<source>:<id>", even when
    // source or id need JSON escapes. Keep old one-element rows readable.
    Scoped([T; 2]),
    Unbound(usize, T),
}

#[derive(Deserialize)]
#[serde(untagged)]
enum WatchedFile {
    Compact(Vec<WatchedRow<String>>),
    Previous(Marks),
}

// Keep original rows compact even after the user starts making source-scoped
// edits. Only the rows whose identity needs clarification carry an explicit key.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct MixedStatus<T> {
    legacy_rows: T,
    explicit_rows: T,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum StatusFile {
    Pairs(Vec<WatchedRow<String>>),
    Mixed(MixedStatus<Rows>),
    Tagged(Marks),
    Flat(Rows),
}

fn explicit_status_target(target: &str) -> bool {
    if let Some(raw) = target.strip_prefix("u:") {
        scoped_parts(raw).is_some()
    } else {
        target
            .strip_prefix("s:")
            .and_then(split_scoped_tail)
            .is_some()
    }
}

fn load_status(file: StatusFile) -> Result<Marks> {
    let (legacy, explicit) = match file {
        StatusFile::Tagged(data) => return Ok(data),
        StatusFile::Mixed(mixed) => (mixed.legacy_rows, mixed.explicit_rows),
        StatusFile::Flat(rows) => (rows, Rows::new()),
        StatusFile::Pairs(rows) => {
            let mut data = Marks::default();
            let mut rows = rows.into_iter();
            while let Some(identity) = rows.next() {
                let Some(WatchedRow::Legacy(value)) = rows.next() else {
                    return Err(CoreError::Storage("invalid status pair".into()));
                };
                match identity {
                    WatchedRow::Legacy(raw) => data.insert_legacy(raw, value),
                    WatchedRow::Scoped([source, id]) if !source.is_empty() => {
                        data.active.insert(key(&source, &id), value);
                    }
                    WatchedRow::Active([target]) if explicit_status_target(&target) => {
                        data.active.insert(target, value);
                    }
                    _ => return Err(CoreError::Storage("invalid status identity".into())),
                }
            }
            return Ok(data);
        }
    };
    let mut data = Marks::default();
    for (raw, value) in legacy {
        data.insert_legacy(raw, value);
    }
    for (target, value) in explicit {
        if !explicit_status_target(&target) || data.active.insert(target, value).is_some() {
            return Err(CoreError::Storage("invalid explicit status target".into()));
        }
    }
    Ok(data)
}

impl Marks {
    fn insert_legacy(&mut self, raw: String, value: String) {
        if scoped_parts(&raw).is_some() {
            self.unresolved.insert(raw, value);
        } else {
            self.active.insert(key("", &raw), value);
        }
    }
}

fn load(path: &Path, kind: Kind) -> Result<Option<Marks>> {
    if matches!(kind, Kind::Status) {
        return read_json::<StatusFile>(path)?.map(load_status).transpose();
    }
    let Some(file) = read_json::<WatchedFile>(path)? else {
        return Ok(None);
    };
    Ok(Some(match file {
        WatchedFile::Previous(data) => data,
        WatchedFile::Compact(rows) => {
            let mut data = Marks::default();
            for row in rows {
                match row {
                    WatchedRow::Legacy(raw) => data.insert_legacy(raw, "1".into()),
                    WatchedRow::Scoped([source, id]) => {
                        if source.is_empty() {
                            return Err(CoreError::Storage("invalid scoped watched mark".into()));
                        }
                        data.active.insert(key(&source, &id), "1".into());
                    }
                    WatchedRow::Unbound(length, rest) => {
                        let raw = format!("v1:{length}:{rest}");
                        if scoped_parts(&raw).is_none() {
                            return Err(CoreError::Storage("invalid unbound watched mark".into()));
                        }
                        data.active.insert(key("", &raw), "1".into());
                    }
                    WatchedRow::Active([target]) => {
                        data.active.insert(target, "1".into());
                    }
                }
            }
            data
        }
    }))
}

fn save(path: &Path, kind: Kind, data: &Marks) -> Result<()> {
    if matches!(kind, Kind::Status) {
        let mut legacy_rows = BTreeMap::new();
        let mut explicit_rows = BTreeMap::new();
        for (raw, value) in &data.unresolved {
            if scoped_parts(raw).is_none() {
                return Err(CoreError::Storage("invalid unresolved status".into()));
            }
            legacy_rows.insert(raw.as_str(), value);
        }
        for (target, value) in &data.active {
            if let Some(raw) = target
                .strip_prefix("u:")
                .filter(|raw| scoped_parts(raw).is_none())
            {
                legacy_rows.insert(raw, value);
            } else if explicit_status_target(target) {
                explicit_rows.insert(target.as_str(), value);
            } else {
                return Err(CoreError::Storage("invalid explicit status target".into()));
            }
        }
        if explicit_rows.is_empty() {
            return write_json_with_format(path, &legacy_rows, false);
        }
        // Alternating identity/value pairs need no object wrapper. A scoped
        // [source,id] costs no more than its legacy "v1:length:source:id".
        let mut pairs = Vec::new();
        for (raw, value) in legacy_rows {
            pairs.extend([WatchedRow::Legacy(raw), WatchedRow::Legacy(value.as_str())]);
        }
        for (target, value) in explicit_rows {
            let identity = match target.strip_prefix("s:").and_then(split_scoped_tail) {
                Some((source, id)) => WatchedRow::Scoped([source, id]),
                None => WatchedRow::Active([target]),
            };
            pairs.extend([identity, WatchedRow::Legacy(value.as_str())]);
        }
        return write_json_with_format(path, &pairs, false);
    }
    let mut rows = Vec::with_capacity(data.active.len() + data.unresolved.len());
    for (target, value) in &data.active {
        if value != "1" {
            return Err(CoreError::Storage("invalid watched mark".into()));
        }
        rows.push(match target.strip_prefix("u:") {
            Some(raw) => match scoped_parts(raw) {
                None => WatchedRow::Legacy(raw),
                Some((source, _)) => {
                    let (_, rest) = raw["v1:".len()..]
                        .split_once(':')
                        .ok_or_else(|| CoreError::Storage("invalid watched identity".into()))?;
                    WatchedRow::Unbound(source.encode_utf16().count(), rest)
                }
            },
            None if target.starts_with("s:") => match split_scoped_tail(&target[2..]) {
                Some((source, id)) => WatchedRow::Scoped([source, id]),
                None => WatchedRow::Active([target.as_str()]),
            },
            _ => WatchedRow::Active([target.as_str()]),
        });
    }
    for (raw, value) in &data.unresolved {
        if value != "1" || scoped_parts(raw).is_none() {
            return Err(CoreError::Storage("invalid unresolved watched mark".into()));
        }
        rows.push(WatchedRow::Legacy(raw));
    }
    write_json_with_format(path, &rows, false)
}

#[derive(Deserialize)]
#[serde(tag = "operation", rename_all = "snake_case", deny_unknown_fields)]
pub enum Change {
    Read { legacy: Option<Rows> },
    Set { key: String, value: String },
    RemoveLegacy { key: String },
    UseSource { key: String },
    UseUnbound { key: String },
}

pub fn access(root: &Path, kind: Kind, change: Change) -> Result<Option<Marks>> {
    let _guard = WRITER
        .lock()
        .map_err(|_| CoreError::Storage("mark library unavailable".into()))?;
    let dest = confined_path(root, kind.file())?;
    let previous = load(&dest, kind)?;
    let oversized = if previous.is_none() && matches!(kind, Kind::Watched) {
        super::oversized_legacy_ids(root, "watched.json")?.map(|ids| {
            let mut data = Marks::default();
            for id in ids {
                data.insert_legacy(id, "1".into());
            }
            data
        })
    } else {
        None
    };
    if let Change::Read { legacy } = change {
        if previous.is_some() {
            return Ok(previous);
        }
        if oversized.is_some() {
            return Ok(oversized);
        }
        let rows = match kind {
            Kind::Watched => watched_set(root)?
                .into_iter()
                .map(|k| (k, "1".into()))
                .collect(),
            Kind::Status => match legacy {
                Some(m) => m,
                None => return Ok(None),
            },
        };
        let mut data = Marks::default();
        for (raw, value) in rows {
            data.insert_legacy(raw, value);
        }
        save(&dest, kind, &data)?;
        return Ok(Some(data));
    }
    let mut data = previous
        .or(oversized)
        .ok_or_else(|| CoreError::Storage("mark library not initialized".into()))?;
    match change {
        Change::Set { key: target, value } => {
            let is_scoped = target
                .strip_prefix("s:")
                .is_some_and(|s| scoped_parts(&format!("v1:{s}")).is_some());
            if !target.starts_with("u:") && !is_scoped {
                return Err(CoreError::Storage("invalid mark identity".into()));
            }
            if value.is_empty() {
                data.active.remove(&target);
            } else {
                if !(match kind {
                    Kind::Watched => value == "1",
                    Kind::Status => matches!(
                        value.as_str(),
                        "watching" | "planned" | "finished" | "shelved"
                    ),
                }) {
                    return Err(CoreError::Storage("invalid mark".into()));
                }
                data.active.insert(target, value);
            }
        }
        Change::RemoveLegacy { key } => {
            data.unresolved.remove(&key);
        }
        Change::UseSource { ref key } | Change::UseUnbound { ref key } => {
            if let Some(value) = data.unresolved.get(key) {
                let (source, id) = if matches!(change, Change::UseSource { .. }) {
                    scoped_parts(key)
                        .ok_or_else(|| CoreError::Storage("invalid legacy mark".into()))?
                } else {
                    ("", key.as_str())
                };
                let target = super::favorites_v2::key(source, id);
                if data.active.get(&target).is_some_and(|old| old != value) {
                    return Err(CoreError::Storage("conflicting mark".into()));
                }
                data.active.insert(target, value.clone());
                data.unresolved.remove(key);
            }
        }
        Change::Read { .. } => unreachable!(),
    }
    save(&dest, kind, &data)?;
    Ok(Some(data))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::{write_json, LOCAL_JSON_BYTES};

    #[test]
    fn valid_legacy_status_near_cap_initializes_without_growing_keys() {
        let root = std::env::temp_dir().join(format!("status-key-cap-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let prefix = "x".repeat(240);
        let mut legacy: Rows = (0..32_000)
            .map(|i| (format!("{prefix}{i:08}"), "planned".to_string()))
            .collect();
        legacy.insert("v1:1:s:shared".into(), "watching".into());
        let expected = Marks {
            active: legacy
                .iter()
                .filter(|(raw, _)| scoped_parts(raw).is_none())
                .map(|(raw, value)| (key("", raw), value.clone()))
                .collect(),
            unresolved: Rows::from([("v1:1:s:shared".into(), "watching".into())]),
        };
        assert!(serde_json::to_vec(&legacy).unwrap().len() as u64 <= LOCAL_JSON_BYTES);
        assert!(serde_json::to_vec(&expected).unwrap().len() as u64 > LOCAL_JSON_BYTES);
        assert_eq!(
            access(
                &root,
                Kind::Status,
                Change::Read {
                    legacy: Some(legacy)
                }
            )
            .unwrap()
            .as_ref(),
            Some(&expected),
        );
        assert_eq!(
            access(&root, Kind::Status, Change::Read { legacy: None })
                .unwrap()
                .as_ref(),
            Some(&expected),
        );
        let mut expected = expected;
        let edited = access(
            &root,
            Kind::Status,
            Change::Set {
                key: "s:1:s:shared".into(),
                value: "finished".into(),
            },
        )
        .unwrap()
        .unwrap();
        expected
            .active
            .insert("s:1:s:shared".into(), "finished".into());
        assert_eq!(edited, expected);
        assert_eq!(edited.unresolved["v1:1:s:shared"], "watching");
        let reopened = access(&root, Kind::Status, Change::Read { legacy: None })
            .unwrap()
            .unwrap();
        assert_eq!(reopened, expected);
        assert!(
            std::fs::metadata(root.join(Kind::Status.file()))
                .unwrap()
                .len()
                <= LOCAL_JSON_BYTES
        );
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn status_migration_does_not_spend_its_budget_on_indentation() {
        let root = std::env::temp_dir().join(format!("status-compact-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let prefix = "x".repeat(240);
        let legacy: Rows = (0..32_000)
            .map(|i| (format!("{prefix}{i:08}"), "1".to_string()))
            .collect();
        let expected = Marks {
            active: legacy
                .iter()
                .map(|(id, value)| (key("", id), value.clone()))
                .collect(),
            unresolved: Rows::new(),
        };
        assert!(serde_json::to_vec(&legacy).unwrap().len() as u64 <= LOCAL_JSON_BYTES);
        assert!(serde_json::to_vec_pretty(&expected).unwrap().len() as u64 > LOCAL_JSON_BYTES);
        assert_eq!(
            access(
                &root,
                Kind::Status,
                Change::Read {
                    legacy: Some(legacy)
                }
            )
            .unwrap()
            .as_ref(),
            Some(&expected),
        );
        assert_eq!(
            load(&root.join(Kind::Status.file()), Kind::Status).unwrap(),
            Some(expected)
        );
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn compact_watched_rows_fit_without_changing_schema_or_legacy_bytes() {
        let root = std::env::temp_dir().join(format!("mark-compact-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let legacy_path = root.join("watched.json");
        let new_path = root.join("watched_v2.json");
        let prefix = "x".repeat(240);
        let mut rows: Vec<_> = (0..31_300)
            .map(|i| format!("v1:2:📚:{prefix}{i:08}"))
            .collect();
        rows.push("plain".into());
        let raw = serde_json::to_vec(&rows).unwrap();
        assert!(raw.len() as u64 <= LOCAL_JSON_BYTES);
        std::fs::write(&legacy_path, &raw).unwrap();
        let snapshot = access(&root, Kind::Watched, Change::Read { legacy: None })
            .unwrap()
            .unwrap();
        assert_eq!(snapshot.unresolved.len(), 31_300);
        assert!(snapshot.unresolved.contains_key(&rows[0]));
        assert!(snapshot.active.contains_key("u:plain"));
        assert!(serde_json::to_vec_pretty(&snapshot).unwrap().len() as u64 > LOCAL_JSON_BYTES);
        assert!(std::fs::metadata(&new_path).unwrap().len() <= LOCAL_JSON_BYTES);
        assert_eq!(load(&new_path, Kind::Watched).unwrap(), Some(snapshot));
        let next = access(
            &root,
            Kind::Watched,
            Change::RemoveLegacy {
                key: rows[0].clone(),
            },
        )
        .unwrap()
        .unwrap();
        assert_eq!(next.unresolved.len(), 31_299);
        assert!(!next.unresolved.contains_key(&rows[0]));
        assert_eq!(std::fs::read(&legacy_path).unwrap(), raw);
        std::fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn watched_compaction_migrates_at_disk_limit_and_reopens_after_edit() {
        let root = std::env::temp_dir().join(format!("mark-still-oversize-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let legacy_path = root.join("watched.json");
        let new_path = root.join("watched_v2.json");
        let prefix = "x".repeat(250);
        let mut rows: Vec<_> = (0..32_000).map(|i| format!("{prefix}{i:08}")).collect();
        rows.push(
            "y".repeat(LOCAL_JSON_BYTES as usize - serde_json::to_vec(&rows).unwrap().len() - 3),
        );
        let raw = serde_json::to_vec(&rows).unwrap();
        assert_eq!(raw.len() as u64, LOCAL_JSON_BYTES);
        std::fs::write(&legacy_path, &raw).unwrap();

        let snapshot = access(&root, Kind::Watched, Change::Read { legacy: None })
            .unwrap()
            .unwrap();
        assert_eq!(
            std::fs::metadata(&new_path).unwrap().len(),
            LOCAL_JSON_BYTES
        );
        assert_eq!(snapshot.active.len(), rows.len());
        assert!(access(
            &root,
            Kind::Watched,
            Change::Set {
                key: "u:new".into(),
                value: "1".into()
            }
        )
        .is_err());
        assert_eq!(load(&new_path, Kind::Watched).unwrap(), Some(snapshot));
        let removed = format!("u:{}", rows[0]);
        access(
            &root,
            Kind::Watched,
            Change::Set {
                key: removed.clone(),
                value: "".into(),
            },
        )
        .unwrap();
        access(
            &root,
            Kind::Watched,
            Change::Set {
                key: "s:1:a:1".into(),
                value: "1".into(),
            },
        )
        .unwrap();
        let reopened = access(&root, Kind::Watched, Change::Read { legacy: None })
            .unwrap()
            .unwrap();
        assert!(!reopened.active.contains_key(&removed));
        assert_eq!(reopened.active["s:1:a:1"], "1");
        assert_eq!(std::fs::read(&legacy_path).unwrap(), raw);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn watched_compact_rows_keep_three_meanings_and_reject_bad_lengths() {
        let root = std::env::temp_dir().join(format!("mark-three-meanings-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join(Kind::Watched.file());
        let raw = "v1:2:📚:01";
        let active = Rows::from([(key("📚", "01"), "1".into()), (key("", raw), "1".into())]);
        let marks = Marks {
            active,
            unresolved: Rows::from([(raw.into(), "1".into())]),
        };
        save(&path, Kind::Watched, &marks).unwrap();
        assert_eq!(load(&path, Kind::Watched).unwrap(), Some(marks));
        for bad in [r#"[[1,"📚:01"]]"#, r#"[[0,":id"]]"#, r#"[["","id"]]"#] {
            std::fs::write(&path, bad).unwrap();
            assert!(access(&root, Kind::Watched, Change::Read { legacy: None }).is_err());
            assert_eq!(std::fs::read_to_string(&path).unwrap(), bad);
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn resolving_at_disk_limit_needs_no_space_and_preserves_both_identities() {
        let root = std::env::temp_dir().join(format!("mark-resolve-limit-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let legacy_path = confined_path(&root, "watched.json").unwrap();
        let new_path = root.join(Kind::Watched.file());
        let source = "a:📚";
        let raw = format!("v1:4:{source}:quoted\"id");
        let mut legacy = vec![raw.clone(), String::new()];
        legacy[1] =
            "x".repeat(LOCAL_JSON_BYTES as usize - serde_json::to_vec(&legacy).unwrap().len());
        let legacy_bytes = serde_json::to_vec(&legacy).unwrap();
        assert_eq!(legacy_bytes.len() as u64, LOCAL_JSON_BYTES);
        std::fs::write(&legacy_path, &legacy_bytes).unwrap();
        for (change, expected) in [
            (Change::UseUnbound { key: raw.clone() }, key("", &raw)),
            (
                Change::UseSource { key: raw.clone() },
                key(source, "quoted\"id"),
            ),
        ] {
            let snapshot = access(&root, Kind::Watched, Change::Read { legacy: None })
                .unwrap()
                .unwrap();
            assert!(snapshot.unresolved.contains_key(&raw));
            let updated = access(&root, Kind::Watched, change).unwrap().unwrap();
            assert!(updated.unresolved.is_empty());
            assert_eq!(updated.active.len(), 2);
            assert!(updated.active.contains_key(&expected));
            assert_eq!(load(&new_path, Kind::Watched).unwrap(), Some(updated));
            assert!(std::fs::metadata(&new_path).unwrap().len() <= LOCAL_JSON_BYTES);
            std::fs::remove_file(&new_path).unwrap();
        }
        assert_eq!(std::fs::read(&legacy_path).unwrap(), legacy_bytes);
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn scoped_and_unbound_status_round_trip_independently() {
        let path = std::env::temp_dir().join(format!("status-pair-{}", std::process::id()));
        let data = Marks {
            active: Rows::from([
                ("u:s:1:a:1".into(), "one".into()),
                ("s:1:a:1".into(), "two".into()),
            ]),
            ..Default::default()
        };
        save(&path, Kind::Status, &data).unwrap();
        assert_eq!(load(&path, Kind::Status).unwrap().unwrap(), data);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn bound_status_at_exact_disk_limit_can_be_reassigned_and_reopened() {
        let root =
            std::env::temp_dir().join(format!("status-reassign-limit-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join(Kind::Status.file());
        let raw = "v1:1:a:1";
        // One unresolved legacy row; pad its JSON value so the encoded legacy
        // table is exactly at the 8 MiB cap.
        let mut legacy = Rows::new();
        legacy.insert(raw.into(), "planned".into());
        legacy.insert("padding".into(), String::new());
        // The second object member is already present; growing only its value
        // makes the encoded table land exactly on the cap.
        let base = serde_json::to_vec(&legacy).unwrap().len();
        legacy.insert(
            "padding".into(),
            "x".repeat(LOCAL_JSON_BYTES as usize - base),
        );
        let legacy_bytes = serde_json::to_vec(&legacy).unwrap();
        assert_eq!(legacy_bytes.len() as u64, LOCAL_JSON_BYTES);
        std::fs::write(&path, &legacy_bytes).unwrap();

        let loaded = access(&root, Kind::Status, Change::Read { legacy: None })
            .unwrap()
            .unwrap();
        assert_eq!(loaded.unresolved[raw], "planned");
        let reassigned = access(&root, Kind::Status, Change::UseSource { key: raw.into() })
            .unwrap()
            .unwrap();
        assert!(reassigned.unresolved.is_empty());
        assert_eq!(reassigned.active["s:1:a:1"], "planned");
        let bytes = std::fs::read(&path).unwrap();
        assert!(bytes.len() as u64 <= LOCAL_JSON_BYTES);
        // A restart must preserve the explicit `s:` identity: the compact flat
        // save must not round-trip it as a new `u:s:...` legacy ID.
        let reopened = load(&path, Kind::Status).unwrap().unwrap();
        assert_eq!(reopened, reassigned);
        assert_eq!(reopened.active["s:1:a:1"], "planned");
        assert!(!reopened.active.contains_key("u:s:1:a:1"));
    }

    #[test]
    fn previous_watched_object_reopens_and_keeps_explicit_unbound_resolution() {
        let root = std::env::temp_dir().join(format!("mark-prev-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let raw = "v1:1:a:1";
        let original = Marks {
            active: Rows::from([("s:1:a:2".into(), "1".into())]),
            unresolved: Rows::from([(raw.into(), "1".into())]),
        };
        let path = root.join(Kind::Watched.file());
        write_json(&path, &original).unwrap();
        assert_eq!(
            access(&root, Kind::Watched, Change::Read { legacy: None }).unwrap(),
            Some(original)
        );
        let resolved = access(&root, Kind::Watched, Change::UseUnbound { key: raw.into() })
            .unwrap()
            .unwrap();
        assert!(resolved.unresolved.is_empty());
        assert!(resolved.active.contains_key(&format!("u:{raw}")));
        assert!(resolved.active.contains_key("s:1:a:2"));
        assert_eq!(load(&path, Kind::Watched).unwrap(), Some(resolved));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn watched_and_status_resolve_independently_without_overwriting_labels() {
        let root = std::env::temp_dir().join(format!("mark-migration-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let raw = "v1:1:a:1";
        write_json(
            &confined_path(&root, "watched.json").unwrap(),
            &[raw, "plain"],
        )
        .unwrap();
        let inspect = || Change::Read { legacy: None };
        assert_eq!(access(&root, Kind::Status, inspect()).unwrap(), None);
        let legacy = Rows::from([
            (raw.into(), "planned".into()),
            ("plain".into(), "shelved".into()),
        ]);
        let status = access(
            &root,
            Kind::Status,
            Change::Read {
                legacy: Some(legacy.clone()),
            },
        )
        .unwrap()
        .unwrap();
        assert_eq!(
            status.active,
            Rows::from([("u:plain".into(), "shelved".into())])
        );
        assert_eq!(status.unresolved[raw], "planned");
        let watched = access(&root, Kind::Watched, inspect()).unwrap().unwrap();
        assert_eq!(watched.active.len(), 1);
        assert_eq!(watched.unresolved[raw], "1");
        access(
            &root,
            Kind::Status,
            Change::Set {
                key: "s:1:a:1".into(),
                value: "finished".into(),
            },
        )
        .unwrap();
        assert!(access(&root, Kind::Status, Change::UseSource { key: raw.into() }).is_err());
        let unchanged = access(&root, Kind::Status, inspect()).unwrap().unwrap();
        assert_eq!(unchanged.unresolved[raw], "planned");
        assert_eq!(unchanged.active["s:1:a:1"], "finished");
        access(
            &root,
            Kind::Watched,
            Change::RemoveLegacy { key: raw.into() },
        )
        .unwrap();
        assert!(access(&root, Kind::Watched, inspect())
            .unwrap()
            .unwrap()
            .unresolved
            .is_empty());
        let bound = access(&root, Kind::Status, Change::UseUnbound { key: raw.into() })
            .unwrap()
            .unwrap();
        assert_eq!(bound.active["u:v1:1:a:1"], "planned");
        assert!(bound.unresolved.is_empty());
        assert!(watched_set(&root).unwrap().contains(raw));
        std::fs::write(root.join(Kind::Status.file()), "{").unwrap();
        assert!(access(
            &root,
            Kind::Status,
            Change::Read {
                legacy: Some(legacy)
            }
        )
        .is_err());
        std::fs::remove_dir_all(root).unwrap();
    }
}
