//! V1 used arbitrary unbound IDs and a prefixed encoding for bound IDs in
//! the same namespace. A snapshot describes a candidate, never ownership.
use super::{
    card_identity, confined_path, legacy_favorites, read_json, write_json_with_format,
    FAVORITES_LOCK,
};
use crate::{model::Card, CoreError, Result};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    io::{self, Write},
    path::Path,
};

const FILE: &str = "favorite_library_v2.json";

#[derive(Default, Serialize, Deserialize)]
pub struct Library {
    pub ids: BTreeSet<String>,
    pub cards: Vec<Card>,
    pub unresolved: BTreeMap<String, Vec<Card>>,
}

pub(super) fn key(source: &str, id: &str) -> String {
    if source.is_empty() {
        format!("u:{id}")
    } else {
        format!("s:{}:{source}:{id}", source.encode_utf16().count())
    }
}

pub(super) fn scoped_parts(raw: &str) -> Option<(&str, &str)> {
    split_scoped_tail(raw.strip_prefix("v1:")?)
}

pub(super) fn split_scoped_tail(tail: &str) -> Option<(&str, &str)> {
    let (length, rest) = tail.split_once(':')?;
    let target: usize = length.parse().ok()?;
    if target == 0 || length != target.to_string() {
        return None;
    }
    let mut units = 0;
    for (offset, ch) in rest.char_indices() {
        if units == target {
            return Some((&rest[..offset], rest[offset..].strip_prefix(':')?));
        }
        units += ch.len_utf16();
        if units > target {
            return None;
        }
    }
    None
}

pub fn load(root: &Path) -> Result<Library> {
    if let Some(saved) = read_json(&confined_path(root, FILE)?)? {
        return Ok(saved);
    }
    let old = legacy_favorites(root)?;
    let mut data = Library::default();
    for raw in old.ids {
        if scoped_parts(&raw).is_some() {
            data.unresolved.insert(raw, Vec::new());
        } else {
            data.ids.insert(key("", &raw));
        }
    }
    let mut seen = BTreeSet::new();
    for card in old.cards {
        let old_id = card_identity(&card);
        if let Some(candidates) = data.unresolved.get_mut(&old_id) {
            candidates.push(card);
        } else if data.ids.contains(&key("", &old_id)) && seen.insert(old_id) {
            data.cards.push(card);
        }
    }
    Ok(data)
}

fn edit(root: &Path, apply: impl FnOnce(&mut Library) -> Result<()>) -> Result<Library> {
    let _guard = FAVORITES_LOCK
        .lock()
        .map_err(|_| CoreError::Storage("favorites unavailable".into()))?;
    let mut state = load(root)?;
    apply(&mut state)?;
    // Keep the same disk schema and byte cap. Whitespace should not consume
    // the space a legacy library needs for explicit membership identities.
    write_json_with_format(&confined_path(root, FILE)?, &state, false)?;
    Ok(state)
}

pub fn set(root: &Path, card: Card, wanted: bool) -> Result<Library> {
    edit(root, |state| {
        let id = key(&card.source_id, &card.id);
        if wanted && !state.ids.contains(&id) && state.ids.len() + state.unresolved.len() >= 200 {
            return Err(CoreError::Storage("favorite capacity reached".into()));
        }
        state.cards.retain(|c| key(&c.source_id, &c.id) != id);
        if wanted {
            state.ids.insert(id);
            state.cards.push(card);
        } else {
            state.ids.remove(&id);
        }
        Ok(())
    })
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Action {
    RemoveMissing,
    RemoveLegacy,
    UseSource,
    UseUnbound,
}

/// Retire only explicitly selected unresolved or missing entries. Validate
/// all selections against one locked snapshot before publishing any change.
pub fn remove_unavailable(
    root: &Path,
    missing: &[String],
    unresolved: &[String],
) -> Result<Library> {
    let invalid = || CoreError::Storage("invalid favorite recovery selection".into());
    let count = missing.len().saturating_add(unresolved.len());
    let bytes = missing
        .iter()
        .chain(unresolved)
        .fold(0usize, |bytes, key| bytes.saturating_add(key.len()));
    if !(1..=200).contains(&count) || bytes > super::LOCAL_JSON_BYTES as usize {
        return Err(invalid());
    }
    let missing_keys: BTreeSet<_> = missing.iter().map(String::as_str).collect();
    let unresolved_keys: BTreeSet<_> = unresolved.iter().map(String::as_str).collect();
    if missing_keys.len() != missing.len() || unresolved_keys.len() != unresolved.len() {
        return Err(invalid());
    }
    edit(root, |state| {
        if missing_keys.iter().any(|key| !state.ids.contains(*key))
            || unresolved_keys
                .iter()
                .any(|key| !state.unresolved.contains_key(*key))
            || state
                .cards
                .iter()
                .any(|card| missing_keys.contains(key(&card.source_id, &card.id).as_str()))
        {
            return Err(invalid());
        }
        for key in missing_keys {
            state.ids.remove(key);
        }
        for key in unresolved_keys {
            state.unresolved.remove(key);
        }
        Ok(())
    })
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum RecoveryScope {
    Missing,
    Unresolved,
    Both,
}
impl RecoveryScope {
    fn missing(self) -> bool {
        matches!(self, Self::Missing | Self::Both)
    }
    fn unresolved(self) -> bool {
        matches!(self, Self::Unresolved | Self::Both)
    }
}

#[derive(Serialize)]
pub struct RecoveryPreview {
    pub snapshot: String,
    pub missing: usize,
    pub unresolved: usize,
}

struct DigestWriter(Sha256);
impl Write for DigestWriter {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        self.0.update(data);
        Ok(data.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn recovery_fingerprint(state: &Library, scope: RecoveryScope) -> Result<String> {
    let mut out = DigestWriter(Sha256::new());
    out.0.update(b"secureclient.favorite-recovery.v1");
    serde_json::to_writer(&mut out, &(scope, state))?;
    Ok(hex::encode(out.0.finalize()))
}

fn displayed_favorites(state: &Library) -> BTreeSet<String> {
    state
        .cards
        .iter()
        .map(|card| key(&card.source_id, &card.id))
        .collect()
}

/// Produce the exact counts needed for one explicit user confirmation.
/// Preview never persists or retires anything, even from an oversized legacy store.
pub fn preview_bulk_recovery(root: &Path, scope: RecoveryScope) -> Result<RecoveryPreview> {
    let _guard = FAVORITES_LOCK
        .lock()
        .map_err(|_| CoreError::Storage("favorites unavailable".into()))?;
    let state = load(root)?;
    let missing = if scope.missing() {
        state.ids.difference(&displayed_favorites(&state)).count()
    } else {
        0
    };
    Ok(RecoveryPreview {
        snapshot: recovery_fingerprint(&state, scope)?,
        missing,
        unresolved: if scope.unresolved() {
            state.unresolved.len()
        } else {
            0
        },
    })
}

/// Remove only the category or categories explicitly previewed. Counts, records
/// and the chosen scope are all bound to the snapshot checked under the writer.
pub fn apply_bulk_recovery(root: &Path, scope: RecoveryScope, snapshot: &str) -> Result<Library> {
    edit(root, |state| {
        if snapshot.len() != 64 || recovery_fingerprint(state, scope)? != snapshot {
            return Err(CoreError::Storage(
                "favorite recovery snapshot changed".into(),
            ));
        }
        let before = state.ids.len() + state.unresolved.len();
        if scope.missing() {
            let visible = displayed_favorites(state);
            state.ids.retain(|id| visible.contains(id));
        }
        if scope.unresolved() {
            state.unresolved.clear();
        }
        if before == state.ids.len() + state.unresolved.len() {
            return Err(CoreError::Storage(
                "favorite recovery selection is empty".into(),
            ));
        }
        Ok(())
    })
}

pub fn resolve(root: &Path, raw: &str, action: Action) -> Result<Library> {
    edit(root, |state| {
        if matches!(action, Action::RemoveMissing) {
            if !state.cards.iter().any(|c| key(&c.source_id, &c.id) == raw) {
                state.ids.remove(raw);
            }
            return Ok(());
        }
        let Some(candidates) = state.unresolved.remove(raw) else {
            return Ok(());
        };
        let (source, id) = match action {
            Action::UseSource => scoped_parts(raw)
                .ok_or_else(|| CoreError::Storage("invalid unresolved key".into()))?,
            Action::UseUnbound => ("", raw),
            Action::RemoveLegacy => return Ok(()),
            Action::RemoveMissing => unreachable!(),
        };
        let id_key = key(source, id);
        state.ids.insert(id_key.clone());
        // Existing v2 snapshots win; absent or conflicting old snapshots
        // leave membership without display data until the user re-finds it.
        if !state
            .cards
            .iter()
            .any(|c| key(&c.source_id, &c.id) == id_key)
        {
            let mut matches = candidates
                .into_iter()
                .filter(|c| c.source_id == source && c.id == id);
            if let Some(card) = matches.next() {
                if matches.next().is_none() {
                    state.cards.push(card);
                }
            }
        }
        Ok(())
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::{save_cards, write_json, LegacyFavorites};
    use std::fs;
    fn card(s: &str, id: &str) -> Card {
        Card {
            source_id: s.into(),
            id: id.into(),
            ..Default::default()
        }
    }

    #[test]
    fn near_limit_legacy_edit_succeeds_without_changing_schema_or_original() {
        let root =
            std::env::temp_dir().join(format!("favorites-byte-limit-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let raw = "v1:1:a:b";
        let mut old = LegacyFavorites {
            ids: (0..150).map(|i| format!("key-{i}")).collect(),
            cards: Vec::new(),
        };
        old.ids.insert(raw.into());
        let old_overhead = serde_json::to_vec_pretty(&old).unwrap().len() + 8;
        old.ids
            .insert("x".repeat(super::super::LOCAL_JSON_BYTES as usize - old_overhead - 20));
        let old_path = root.join("favorite_library.json");
        write_json(&old_path, &old).unwrap();
        let original = fs::read(&old_path).unwrap();
        assert!(original.len() <= super::super::LOCAL_JSON_BYTES as usize);
        let migrated = load(&root).unwrap();
        assert!(
            serde_json::to_vec_pretty(&migrated).unwrap().len()
                > super::super::LOCAL_JSON_BYTES as usize
        );

        let edited = resolve(&root, raw, Action::UseUnbound).unwrap();
        assert!(edited.ids.contains("u:v1:1:a:b"));
        assert!(edited.unresolved.is_empty());
        let reread = load(&root).unwrap();
        assert_eq!(reread.ids, edited.ids);
        assert_eq!(fs::read(old_path).unwrap(), original);
        assert!(fs::metadata(root.join(FILE)).unwrap().len() <= super::super::LOCAL_JSON_BYTES);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn split_legacy_can_recover_only_the_explicitly_selected_missing_entries() {
        let root = std::env::temp_dir().join(format!(
            "favorite-recovery-selection-{}",
            std::process::id()
        ));
        fs::create_dir_all(&root).unwrap();
        let missing = "x".repeat(4_200_000);
        let present = Card {
            id: "present".into(),
            thumb: "y".repeat(4_200_000),
            ..Default::default()
        };
        let legacy_ids = root.join("favorites.json");
        let legacy_cards = root.join("favorite_cards.json");
        write_json(
            &legacy_ids,
            &BTreeSet::from(["present".to_owned(), "small".into(), missing.clone()]),
        )
        .unwrap();
        write_json(&legacy_cards, std::slice::from_ref(&present)).unwrap();
        let before = (
            fs::read(&legacy_ids).unwrap(),
            fs::read(&legacy_cards).unwrap(),
        );

        assert!(remove_unavailable(&root, &["u:small".into()], &[]).is_err());
        assert!(remove_unavailable(&root, &["u:small".into(), "u:present".into()], &[]).is_err());
        assert!(!root.join(FILE).exists());

        let recovered =
            remove_unavailable(&root, &[key("", &missing), "u:small".into()], &[]).unwrap();
        assert_eq!(recovered.ids, BTreeSet::from(["u:present".into()]));
        assert_eq!(recovered.cards.as_slice(), std::slice::from_ref(&present));
        assert_eq!(load(&root).unwrap().cards, [present]);
        assert_eq!(
            (
                fs::read(legacy_ids).unwrap(),
                fs::read(legacy_cards).unwrap()
            ),
            before
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn bulk_recovery_revalidates_preview_and_keeps_old_split_files() {
        let root = std::env::temp_dir().join(format!("favorite-bulk-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let unresolved = "v1:1:s:ambiguous";
        let missing: BTreeSet<_> = (0..1_001)
            .map(|i| format!("{}-{i}", "x".repeat(6_000)))
            .collect();
        let mut legacy_ids = missing.clone();
        legacy_ids.extend(["present".to_owned(), unresolved.into()]);
        let mut present = card("", "present");
        present.thumb = "y".repeat(5_000_000);
        let id_path = root.join("favorites.json");
        let card_path = root.join("favorite_cards.json");
        write_json(&id_path, &legacy_ids).unwrap();
        write_json(&card_path, std::slice::from_ref(&present)).unwrap();

        let too_small: Vec<_> = missing.iter().take(200).map(|id| key("", id)).collect();
        assert!(remove_unavailable(&root, &too_small, &[]).is_err());
        assert!(!root.join(FILE).exists());

        let plan = preview_bulk_recovery(&root, RecoveryScope::Missing).unwrap();
        assert_eq!(plan.missing, 1_001);
        assert_eq!(plan.unresolved, 0);
        assert!(apply_bulk_recovery(&root, RecoveryScope::Both, &plan.snapshot).is_err());

        present.title = "A newer snapshot".into();
        write_json(&card_path, std::slice::from_ref(&present)).unwrap();
        assert!(apply_bulk_recovery(&root, RecoveryScope::Missing, &plan.snapshot).is_err());
        assert!(!root.join(FILE).exists());
        let before = (fs::read(&id_path).unwrap(), fs::read(&card_path).unwrap());
        let confirmed = preview_bulk_recovery(&root, RecoveryScope::Missing).unwrap();
        let saved =
            apply_bulk_recovery(&root, RecoveryScope::Missing, &confirmed.snapshot).unwrap();
        assert_eq!(saved.ids, BTreeSet::from(["u:present".to_owned()]));
        assert_eq!(saved.cards.as_slice(), std::slice::from_ref(&present));
        assert!(saved.unresolved.contains_key(unresolved));
        assert!(apply_bulk_recovery(&root, RecoveryScope::Missing, &confirmed.snapshot).is_err());
        let reopen = load(&root).unwrap();
        assert_eq!(reopen.cards.as_slice(), std::slice::from_ref(&present));
        assert_eq!(
            (fs::read(id_path).unwrap(), fs::read(card_path).unwrap()),
            before
        );

        let plan = preview_bulk_recovery(&root, RecoveryScope::Unresolved).unwrap();
        assert_eq!(plan.unresolved, 1);
        assert!(
            apply_bulk_recovery(&root, RecoveryScope::Unresolved, &plan.snapshot)
                .unwrap()
                .unresolved
                .is_empty()
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn collision_vectors_match_android_and_preserve_old_files() {
        let root = std::env::temp_dir().join(format!("favorites-v2-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let raw = "v1:1:a:1";
        let source = card("a", "1");
        let unbound = card("", raw);
        assert_eq!(key("a", "1"), "s:1:a:1");
        assert_eq!(key("", raw), "u:v1:1:a:1");
        assert_eq!(key("a:😀", "x:y"), "s:4:a:😀:x:y");
        assert_eq!(key(" ", "x"), "s:1: :x");
        assert_eq!(scoped_parts("v1:4:a:😀:x:y"), Some(("a:😀", "x:y")));
        for invalid in ["v1:2:😀x:q", "v1:1:😀:x", "v1:01:a:x", "v1:0::x", "v1:0"] {
            assert!(scoped_parts(invalid).is_none());
        }
        for candidates in [
            vec![],
            vec![source.clone()],
            vec![source.clone(), unbound.clone()],
        ] {
            let old = LegacyFavorites {
                ids: BTreeSet::from([raw.to_string(), "plain".into()]),
                cards: candidates.clone(),
            };
            write_json(
                &confined_path(&root, "favorite_library.json").unwrap(),
                &old,
            )
            .unwrap();
            let before = fs::read(root.join("favorite_library.json")).unwrap();
            let migrated = load(&root).unwrap();
            assert_eq!(migrated.ids, BTreeSet::from(["u:plain".into()]));
            assert_eq!(migrated.unresolved.get(raw), Some(&candidates));
            assert!(migrated.cards.is_empty());
            set(&root, source.clone(), true).unwrap();
            set(&root, unbound.clone(), true).unwrap();
            resolve(&root, raw, Action::RemoveLegacy).unwrap();
            resolve(&root, "s:1:a:1", Action::RemoveMissing).unwrap();
            assert_eq!(load(&root).unwrap().cards.len(), 2);
            assert_eq!(
                set(&root, unbound.clone(), false).unwrap().cards,
                vec![source.clone()]
            );
            assert_eq!(
                fs::read(root.join("favorite_library.json")).unwrap(),
                before
            );
            fs::remove_file(root.join(FILE)).unwrap();
            for (action, target) in [(Action::UseSource, &source), (Action::UseUnbound, &unbound)] {
                let resolved = resolve(&root, raw, action).unwrap();
                assert!(resolved.ids.contains(&key(&target.source_id, &target.id)));
                assert_eq!(resolved.cards.contains(target), candidates.contains(target));
                assert!(resolved.unresolved.is_empty());
                assert_eq!(load(&root).unwrap().ids, resolved.ids);
                fs::remove_file(root.join(FILE)).unwrap();
            }
        }
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn simultaneous_conflicting_legacy_spellings_remain_distinct() {
        let root = std::env::temp_dir().join(format!("favorite-v2-race-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let gate = std::sync::Barrier::new(2);
        std::thread::scope(|scope| {
            for card in [card("a", "1"), card("", "v1:1:a:1")] {
                let (root, gate) = (&root, &gate);
                scope.spawn(move || {
                    gate.wait();
                    set(root, card, true).unwrap();
                });
            }
        });
        let saved = load(&root).unwrap();
        assert_eq!(saved.cards.len(), 2);
        assert_eq!(
            saved.ids,
            BTreeSet::from(["s:1:a:1".into(), "u:v1:1:a:1".into()])
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn split_legacy_rebind_without_snapshot_and_overcapacity_survive_restart() {
        let root = std::env::temp_dir().join(format!("favorites-v2-full-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let raw = "v1:1:a:1";
        let mut ids: BTreeSet<String> = (0..200).map(|i| format!("plain-{i}")).collect();
        ids.insert(raw.into());
        write_json(&confined_path(&root, "favorites.json").unwrap(), &ids).unwrap();
        save_cards(&root, "favorites", &[card("", "plain-0")]).unwrap();
        assert!(set(&root, card("", "new"), true).is_err());
        assert!(!root.join(FILE).exists());
        let rebound = resolve(&root, raw, Action::UseSource).unwrap();
        assert_eq!(rebound.ids.len(), 201);
        assert!(rebound.ids.contains("s:1:a:1"));
        assert_eq!(rebound.cards, vec![card("", "plain-0")]);
        resolve(&root, "s:1:a:1", Action::RemoveMissing).unwrap();
        resolve(&root, "u:plain-1", Action::RemoveMissing).unwrap();
        assert_eq!(set(&root, card("", "new"), true).unwrap().ids.len(), 200);
        // Corrupt v2 must fail closed rather than resurrect deleted v1 rows.
        fs::write(root.join(FILE), b"{").unwrap();
        assert!(load(&root).is_err());
        assert!(set(&root, card("", "x"), true).is_err());
        assert_eq!(fs::read(root.join(FILE)).unwrap(), b"{");
        fs::remove_dir_all(root).unwrap();
    }
}
