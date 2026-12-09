use super::{matching_checksum, CoreError, InstalledPlugin, Result, REGISTRY_BYTES};
use serde::Serialize;
use serde::{
    de::{self, SeqAccess, Visitor},
    Deserialize, Deserializer,
};
use serde_json::value::RawValue;
use std::collections::BTreeMap;

// Each canonical InstalledPlugin with its 64-character checksum occupies
// at least 132 bytes, even before counting the required manifest fields.
// Keep small malformed rows inspectable without letting an array of nulls
// amplify an 8 MiB input into millions of preview/identity allocations.
const SMALL_ROW_BYTES: usize = 128;
const MAX_SMALL_ROWS: usize = 4096;
const MAX_SELECTED_ROWS: usize = REGISTRY_BYTES as usize / SMALL_ROW_BYTES;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Envelope<'a> {
    version: u8,
    #[serde(borrow, deserialize_with = "bounded_rows")]
    plugins: Vec<&'a RawValue>,
}

fn bounded_rows<'de, D>(decoder: D) -> std::result::Result<Vec<&'de RawValue>, D::Error>
where
    D: Deserializer<'de>,
{
    struct Bounded;
    impl<'de> Visitor<'de> for Bounded {
        type Value = Vec<&'de RawValue>;

        fn expecting(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            formatter.write_str("a bounded source row array")
        }

        fn visit_seq<A: SeqAccess<'de>>(
            self,
            mut input: A,
        ) -> std::result::Result<Self::Value, A::Error> {
            let mut rows = Vec::new();
            let mut small = 0;
            while let Some(row) = input.next_element::<&'de RawValue>()? {
                small += usize::from(row.get().len() < SMALL_ROW_BYTES);
                if small > MAX_SMALL_ROWS {
                    return Err(de::Error::custom("too many source rows"));
                }
                rows.push(row);
            }
            Ok(rows)
        }
    }
    decoder.deserialize_seq(Bounded)
}

#[derive(Deserialize)]
#[serde(transparent)]
struct LegacyRows<'a>(#[serde(borrow, deserialize_with = "bounded_rows")] Vec<&'a RawValue>);

#[derive(Deserialize)]
struct Identity {
    manifest: ManifestIdentity,
}

#[derive(Deserialize)]
struct ManifestIdentity {
    id: String,
}

#[derive(Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
enum Status {
    Review,
    RemoveInvalidBadge,
    RemoveInvalidPoster,
    ReplaceInvalidAuthor,
    Conflict,
    Incompatible,
    Unrecognized,
    IdentityUncertain,
}

#[derive(Debug)]
struct Row<'a> {
    original: &'a RawValue,
    status: Status,
}

fn inspect(raw: &[u8]) -> Result<Vec<Row<'_>>> {
    if raw.len() as u64 > REGISTRY_BYTES {
        return Err(CoreError::Storage("recovery exceeds byte limit".into()));
    }
    let first = raw
        .iter()
        .copied()
        .find(|b| !matches!(b, b' ' | b'\n' | b'\r' | b'\t'));
    let plugins = match first {
        Some(b'{') => {
            let envelope: Envelope<'_> = serde_json::from_slice(raw)?;
            if envelope.version != 1 {
                return Err(CoreError::Storage("unsupported recovery envelope".into()));
            }
            envelope.plugins
        }
        Some(b'[') => serde_json::from_slice::<LegacyRows<'_>>(raw)?.0,
        _ => return Err(CoreError::Storage("unknown recovery format".into())),
    };
    let ids: Vec<_> = plugins
        .iter()
        .map(|raw| {
            serde_json::from_str::<Identity>(raw.get())
                .ok()
                .map(|id| id.manifest.id)
        })
        .collect();
    let mut counts = BTreeMap::new();
    for id in ids.iter().flatten() {
        *counts.entry(id).or_insert(0usize) += 1;
    }
    let uncertain = ids.iter().any(Option::is_none);
    Ok(plugins
        .into_iter()
        .zip(&ids)
        .map(|(original, id)| {
            let status = match id {
                None => Status::Unrecognized,
                Some(id) if counts[id] > 1 => Status::Conflict,
                Some(_) if uncertain => Status::IdentityUncertain,
                Some(_) if import_row(original).is_ok() => Status::Review,
                Some(_) => Status::Incompatible,
            };
            Row { original, status }
        })
        .collect())
}

#[test]
fn registry_preview_keeps_exact_row_and_never_returns_approval() {
    let input = include_str!("../../../examples/plugins/site-template.json");
    let p = crate::plugin::import_manifest(input.as_bytes()).unwrap();
    let mut p = serde_json::to_value(p).unwrap();
    p["enabled"] = true.into();
    p["domain_confirmed"] = true.into();
    let good = serde_json::to_string_pretty(&p).unwrap();
    let bad = r#"{ "manifest" : { "id" : "example.incompatible" } }"#;
    let raw = format!(r#"{{"version":1,"plugins":[{good},{bad},false]}}"#);
    let rows = inspect(raw.as_bytes()).unwrap();
    assert_eq!(rows[0].status, Status::IdentityUncertain);
    assert_eq!(rows[0].original.get(), good);
    assert_eq!(rows[1].status, Status::IdentityUncertain);
    assert_eq!(rows[1].original.get(), bad);
    assert_eq!(rows[2].status, Status::Unrecognized);
}

#[test]
fn registry_preview_marks_all_known_id_conflicts() {
    let a = r#"{"manifest":{"id":"same.id"},"checksum":"first"}"#;
    let b = r#"{"manifest":{"id":"same.id"},"checksum":"second"}"#;
    let raw = format!(r#"{{"version":1,"plugins":[{a},{b}]}}"#);
    let rows = inspect(raw.as_bytes()).unwrap();
    assert!(rows.iter().all(|r| r.status == Status::Conflict));
}

#[test]
fn registry_preview_rejects_duplicate_envelope_fields_and_bad_versions() {
    for raw in [
        r#"{"version":1,"version":1,"plugins":[]}"#,
        r#"{"version":2,"plugins":[]}"#,
        r#"{"version":1,"plugins":[{}"#,
    ] {
        assert!(inspect(raw.as_bytes()).is_err());
    }
}

#[test]
fn registry_preview_rejects_rows_beyond_budget() {
    let rows = vec!["null"; MAX_SMALL_ROWS + 1].join(",");
    let raw = format!(r#"{{"version":1,"plugins":[{rows}]}}"#);
    assert!(inspect(raw.as_bytes())
        .unwrap_err()
        .to_string()
        .contains("too many source rows"));
}

#[test]
fn legacy_preview_includes_unchanged_invalid_checksum_rows_and_defaults_to_review() {
    let p = crate::plugin::import_manifest(include_bytes!(
        "../../../examples/plugins/site-template.json"
    ))
    .unwrap();
    let good = serde_json::to_string(&p).unwrap();
    let mut bad = serde_json::to_value(&p).unwrap();
    bad["manifest"]["id"] = "other.source".into();
    let invalid = serde_json::to_string(&bad).unwrap();
    let input = format!("[{good},{invalid}]");
    let rows = inspect(input.as_bytes()).unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].status, Status::Review);
    assert_eq!(rows[1].status, Status::Incompatible);
    assert_eq!(rows[1].original.get(), invalid);
}

#[test]
fn ambiguous_id_never_causes_another_row_to_be_automatically_reviewable() {
    let p = crate::plugin::import_manifest(include_bytes!(
        "../../../examples/plugins/site-template.json"
    ))
    .unwrap();
    let good = serde_json::to_string(&p).unwrap();
    let raw = format!(r#"[{{"manifest":{{"id":"a","id":"b"}}}},{good}]"#);
    let rows = inspect(raw.as_bytes()).unwrap();
    assert_eq!(rows[0].status, Status::Unrecognized);
    assert_eq!(rows[1].status, Status::IdentityUncertain);
}

#[test]
fn malformed_and_over_limit_legacy_input_refuse_all_results() {
    for raw in ["[", "[{},]", "[{}] trailing"] {
        assert!(inspect(raw.as_bytes()).is_err());
    }
    let oversized = format!("[{}]", " ".repeat(REGISTRY_BYTES as usize));
    assert!(inspect(oversized.as_bytes()).is_err());
}

fn import_row(row: &RawValue) -> Result<InstalledPlugin> {
    let old: InstalledPlugin = serde_json::from_str(row.get())?;
    if !matching_checksum(&old) {
        return Err(CoreError::Storage("manifest checksum mismatch".into()));
    }
    let candidate = crate::plugin::revalidate_stored_manifest(old.manifest)?;
    if candidate.checksum != old.checksum {
        return Err(CoreError::Storage("manifest sanitization changed".into()));
    }
    Ok(candidate)
}

// Only an explicit legacy repair may drop this optional display field. The
// original must verify, and the remaining manifest must round-trip unchanged.
fn without_invalid_badge(row: &RawValue) -> Result<InstalledPlugin> {
    without_invalid_optional(row, "cardBadge")
}

fn without_invalid_poster(row: &RawValue) -> Result<InstalledPlugin> {
    without_invalid_optional(row, "detailPoster")
}

fn without_invalid_optional(row: &RawValue, field: &'static str) -> Result<InstalledPlugin> {
    let mut old: InstalledPlugin = serde_json::from_str(row.get())?;
    let reject = || CoreError::Storage("optional selector repair unavailable".into());
    if !matching_checksum(&old) {
        return Err(reject());
    }
    let site = old.manifest.site.as_mut().ok_or_else(reject)?;
    if site.document_format != "html" {
        return Err(reject());
    }
    let rule = site.selectors.remove(field).ok_or_else(reject)?;
    if rule.selector.len() > 160 || scraper::Selector::parse(&rule.selector).is_ok() {
        return Err(reject());
    }
    let wanted = crate::plugin::checksum(&serde_json::to_vec(&old.manifest)?);
    let candidate = crate::plugin::revalidate_stored_manifest(old.manifest)?;
    if candidate.checksum != wanted {
        return Err(reject());
    }
    Ok(candidate)
}

// Preview substitutes a known valid selector only to check eligibility. A
// commit always takes its replacement from the explicitly selected edit.
fn replace_author(row: &RawValue, replacement: &str) -> Result<InstalledPlugin> {
    crate::plugin::validate_selector(replacement)?;
    let mut old: InstalledPlugin = serde_json::from_str(row.get())?;
    let reject = || CoreError::Storage("author selector repair unavailable".into());
    if !matching_checksum(&old) {
        return Err(reject());
    }
    let selector = &mut old
        .manifest
        .site
        .as_mut()
        .filter(|s| s.document_format == "html")
        .and_then(|s| s.selectors.get_mut("cardAuthor"))
        .ok_or_else(reject)?
        .selector;
    if crate::plugin::validate_selector(selector).is_ok() {
        return Err(reject());
    }
    *selector = replacement.to_owned();
    let wanted = crate::plugin::checksum(&serde_json::to_vec(&old.manifest)?);
    let candidate = crate::plugin::revalidate_stored_manifest(old.manifest)?;
    if candidate.checksum != wanted {
        return Err(reject());
    }
    Ok(candidate)
}

#[cfg(test)]
fn candidates(raw: &[u8], expected: &str, selected: &[usize]) -> Result<Vec<InstalledPlugin>> {
    if crate::plugin::checksum(raw) != expected {
        return Err(CoreError::Storage("recovery snapshot changed".into()));
    }
    import_selection(&inspect(raw)?, selected)
}

#[cfg(test)]
fn import_selection(rows: &[Row<'_>], selected: &[usize]) -> Result<Vec<InstalledPlugin>> {
    import_rows(rows, selected, &[], &[], &[])
}

fn import_rows(
    rows: &[Row<'_>],
    selected: &[usize],
    repairs: &[usize],
    authors: &[AuthorEdit],
    posters: &[usize],
) -> Result<Vec<InstalledPlugin>> {
    let mut allowed: std::collections::BTreeSet<_> = repairs.iter().copied().collect();
    let mut author_rows: BTreeMap<_, _> = authors
        .iter()
        .map(|e| (e.row, e.selector.as_str()))
        .collect();
    let mut poster_rows: std::collections::BTreeSet<_> = posters.iter().copied().collect();
    if poster_rows.len() != posters.len()
        || poster_rows
            .iter()
            .any(|i| allowed.contains(i) || author_rows.contains_key(i))
        || author_rows.len() != authors.len()
        || allowed.len() != repairs.len()
        || author_rows.keys().any(|i| allowed.contains(i))
    {
        return Err(CoreError::Storage("duplicate repair".into()));
    }
    let mut unique = std::collections::BTreeSet::new();
    let mut result = Vec::new();
    for index in selected {
        let row = rows
            .get(*index)
            .ok_or_else(|| CoreError::Storage("invalid row".into()))?;
        if !unique.insert(index) {
            return Err(CoreError::Storage("duplicate selected row".into()));
        }
        result.push(
            match (
                &row.status,
                allowed.remove(index),
                author_rows.remove(index),
                poster_rows.remove(index),
            ) {
                (Status::Review, false, None, false) => import_row(row.original)?,
                (Status::RemoveInvalidBadge, true, None, false) => {
                    without_invalid_badge(row.original)?
                }
                (Status::RemoveInvalidPoster, false, None, true) => {
                    without_invalid_poster(row.original)?
                }
                (Status::ReplaceInvalidAuthor, false, Some(value), false) => {
                    replace_author(row.original, value)?
                }
                _ => return Err(CoreError::Storage("row requires manual review".into())),
            },
        );
    }
    if !allowed.is_empty() || !author_rows.is_empty() || !poster_rows.is_empty() {
        return Err(CoreError::Storage("unselected repair".into()));
    }
    Ok(result)
}

#[test]
fn recovery_candidates_reset_all_authority_and_require_fresh_snapshot() {
    let mut plugin = crate::plugin::import_manifest(include_bytes!(
        "../../../examples/plugins/site-template.json"
    ))
    .unwrap();
    plugin.enabled = true;
    plugin.domain_confirmed = true;
    plugin.installation_id = "old-approved-instance".into();
    let registry = serde_json::json!({"version":1,"plugins":[plugin]});
    let raw = serde_json::to_vec(&registry).unwrap();
    let snapshot = crate::plugin::checksum(&raw);
    let result = candidates(&raw, &snapshot, &[0]).unwrap();
    assert_eq!(result.len(), 1);
    assert!(
        !result[0].enabled && !result[0].domain_confirmed && result[0].installation_id.is_empty()
    );
    let mut changed = raw.clone();
    changed.push(b' ');
    assert!(candidates(&changed, &snapshot, &[0]).is_err());
    assert!(candidates(&raw, &snapshot, &[0, 0]).is_err());
    assert!(candidates(&raw, &snapshot, &[1]).is_err());
}

#[test]
fn recovery_rejects_conflicts_and_unknown_rows_even_when_selected() {
    let mut plugin = crate::plugin::import_manifest(include_bytes!(
        "../../../examples/plugins/site-template.json"
    ))
    .unwrap();
    plugin.enabled = true;
    plugin.domain_confirmed = true;
    let registry = serde_json::json!({"version":1,"plugins":[plugin,plugin]});
    let raw = serde_json::to_vec(&registry).unwrap();
    assert!(candidates(&raw, &crate::plugin::checksum(&raw), &[0]).is_err());
    let unknown = format!("[{{}},{}]", serde_json::to_string(&plugin).unwrap());
    assert!(candidates(
        unknown.as_bytes(),
        &crate::plugin::checksum(unknown.as_bytes()),
        &[1]
    )
    .is_err());
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum SourceKind {
    Registry,
    Legacy,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
struct Snapshot {
    kind: SourceKind,
    digest: String,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum FailurePoint {
    BackupFileSync,
    BackupFileSynced,
    BackupDirectorySync,
    BackupDirectorySynced,
    RegistryWrite,
    RegistryRenamed,
}

fn open_private_source(root: &std::path::Path, name: &str) -> std::io::Result<std::fs::File> {
    let path = root.canonicalize()?.join(name);
    let mut options = std::fs::OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = options.open(path)?;
    if !file.metadata()?.is_file() {
        return Err(std::io::Error::other("source is not a regular file"));
    }
    Ok(file)
}

fn selected_source(root: &std::path::Path) -> Result<(SourceKind, Vec<u8>)> {
    use std::io::Read;
    let (kind, mut file) = match open_private_source(root, super::SOURCE_REGISTRY) {
        Ok(file) => (SourceKind::Registry, file),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => (
            SourceKind::Legacy,
            open_private_source(root, "plugins.json")?,
        ),
        Err(error) => return Err(error.into()),
    };
    let mut data = Vec::new();
    (&mut file)
        .take(REGISTRY_BYTES + 1)
        .read_to_end(&mut data)?;
    if data.len() as u64 > REGISTRY_BYTES {
        return Err(CoreError::Storage(
            "snapshot exceeds 8 MiB recovery limit".into(),
        ));
    }
    Ok((kind, data))
}

fn inspect_source(kind: SourceKind, raw: &[u8]) -> Result<Vec<Row<'_>>> {
    let first = raw
        .iter()
        .copied()
        .find(|b| !matches!(b, b' ' | b'\n' | b'\r' | b'\t'));
    if !matches!(
        (kind, first),
        (SourceKind::Registry, Some(b'{')) | (SourceKind::Legacy, Some(b'['))
    ) {
        return Err(CoreError::Storage("unknown source format".into()));
    }
    let mut rows = inspect(raw)?;
    for row in &mut rows {
        if row.status == Status::Incompatible && without_invalid_badge(row.original).is_ok() {
            row.status = Status::RemoveInvalidBadge;
        }
    }
    for row in &mut rows {
        if row.status == Status::Incompatible && without_invalid_poster(row.original).is_ok() {
            row.status = Status::RemoveInvalidPoster;
        }
        if row.status == Status::Incompatible && replace_author(row.original, ".author").is_ok() {
            row.status = Status::ReplaceInvalidAuthor;
        }
    }
    Ok(rows)
}

#[derive(Serialize)]
pub struct Preview {
    snapshot: Snapshot,
    rows: Vec<Summary>,
}

#[derive(Serialize)]
struct Summary {
    label: String,
    status: Status,
}

pub fn inspect_registry(root: &std::path::Path) -> Result<Preview> {
    let _guard = super::source_lock()?;
    let (kind, data) = selected_source(root)?;
    let rows = inspect_source(kind, &data)?
        .into_iter()
        .map(|row| {
            let label = serde_json::from_str::<Identity>(row.original.get())
                .ok()
                .map(|id| crate::sanitize::clean_text(&id.manifest.id, 80))
                .unwrap_or_default();
            Summary {
                label,
                status: row.status,
            }
        })
        .collect();
    Ok(Preview {
        snapshot: Snapshot {
            kind,
            digest: crate::plugin::checksum(&data),
        },
        rows,
    })
}

#[cfg(test)]
fn preview(root: &std::path::Path) -> Result<Snapshot> {
    Ok(inspect_registry(root)?.snapshot)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AuthorEdit {
    row: usize,
    selector: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Selection {
    snapshot: Snapshot,
    indices: Vec<usize>,
    #[serde(default, rename = "remove_invalid_badges")]
    repairs: Vec<usize>,
    #[serde(default)]
    author_edits: Vec<AuthorEdit>,
    #[serde(default)]
    remove_invalid_posters: Vec<usize>,
}

pub fn restore_registry(root: &std::path::Path, selection: Selection) -> Result<()> {
    if selection.indices.len() > MAX_SELECTED_ROWS
        || selection
            .repairs
            .len()
            .saturating_add(selection.author_edits.len())
            .saturating_add(selection.remove_invalid_posters.len())
            > selection.indices.len()
    {
        return Err(CoreError::Storage("too many selected rows".into()));
    }
    commit_rows(
        root,
        &selection.snapshot,
        &selection.indices,
        &selection.repairs,
        &selection.author_edits,
        &selection.remove_invalid_posters,
        |_| Ok(()),
    )
    .map(|_| ())
}

fn secure_id() -> Result<String> {
    use std::io::Read;
    let mut bytes = [0u8; 16];
    std::fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let h = hex::encode(bytes);
    Ok(format!(
        "{}-{}-{}-{}-{}",
        &h[..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..]
    ))
}

const BACKUP: &str = "source-registry-recovery-backup.json";
const SECOND_BACKUP: &str = "source-registry-recovery-backup-2.json";
const RECEIPT: &str = "source-registry-recovery-backup.sha256";
const TRANSACTION: &str = ".source-registry-recovery-transaction";
const DIGEST_BYTES: usize = 64;
const STAGING: &str = ".source-registry-recovery-backup.pending";

// Android's app storage can disallow hard links. Atomically reserve the final
// name without ever replacing another writer's backup. Fail closed if the
// filesystem cannot provide this operation.
#[cfg(any(target_os = "android", target_os = "linux"))]
fn publish_backup(from: &std::path::Path, to: &std::path::Path) -> std::io::Result<()> {
    use std::{ffi::CString, os::unix::ffi::OsStrExt};
    let from = CString::new(from.as_os_str().as_bytes())?;
    let to = CString::new(to.as_os_str().as_bytes())?;
    // Both C strings remain valid for the syscall. AT_FDCWD addresses our
    // absolute app-private paths; RENAME_NOREPLACE fails for any existing name.
    let result = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            libc::AT_FDCWD,
            from.as_ptr(),
            libc::AT_FDCWD,
            to.as_ptr(),
            libc::RENAME_NOREPLACE,
        )
    };
    if result == 0 {
        Ok(())
    } else {
        Err(std::io::Error::last_os_error())
    }
}
#[cfg(not(any(target_os = "android", target_os = "linux")))]
fn publish_backup(_: &std::path::Path, _: &std::path::Path) -> std::io::Result<()> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "no exclusive backup publication",
    ))
}

// The source registry lock serializes staging in the app process. Only this
// reserved staging entry is disposable, including after a crashed process.
fn stage_backup(
    root: &std::path::Path,
    target: &str,
    write: impl FnOnce(&mut std::fs::File) -> std::io::Result<()>,
) -> std::io::Result<()> {
    let base = root.canonicalize()?;
    let temp = base.join(STAGING);
    match std::fs::remove_file(&temp) {
        Ok(()) => (),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
        Err(e) => return Err(e),
    }
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let mut file = options.open(&temp)?;
    let result = write(&mut file)
        .and_then(|()| file.sync_all())
        .and_then(|()| publish_backup(&temp, &base.join(target)));
    if result.is_err() {
        let _ = std::fs::remove_file(&temp);
    }
    result
}

fn read_archive(root: &std::path::Path, name: &str, limit: u64) -> Result<Option<Vec<u8>>> {
    use std::io::Read;
    let file = match open_private_source(root, name) {
        Ok(file) => file,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    let mut bytes = Vec::new();
    file.take(limit + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > limit {
        return Err(CoreError::Storage("recovery archive exceeds budget".into()));
    }
    Ok(Some(bytes))
}

fn complete_primary(root: &std::path::Path, digest: &[u8]) -> Result<()> {
    use std::io::Write;
    match read_archive(root, RECEIPT, DIGEST_BYTES as u64)? {
        None => stage_backup(root, RECEIPT, |file| file.write_all(digest))?,
        Some(existing) if existing == digest => (),
        Some(_) => return Err(CoreError::Storage("recovery receipt differs".into())),
    }
    std::fs::File::open(root)?.sync_all()?;
    match std::fs::remove_file(root.join(TRANSACTION)) {
        Ok(()) => (),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
        Err(e) => return Err(e.into()),
    }
    Ok(())
}

// Call with SOURCE_LOCK held. A surviving archive alone proves nothing about
// publication; the pending record must match both immutable input and output.
pub(super) fn settle_primary(root: &std::path::Path) -> Result<()> {
    let Some(record) = read_archive(root, TRANSACTION, (2 * DIGEST_BYTES) as u64)? else {
        return Ok(());
    };
    if record.len() != 2 * DIGEST_BYTES {
        return Ok(());
    }
    let (input, output) = record.split_at(DIGEST_BYTES);
    let Some(active) = read_archive(root, super::SOURCE_REGISTRY, REGISTRY_BYTES)? else {
        return Ok(());
    };
    if crate::plugin::checksum(&active).as_bytes() != output {
        return Ok(());
    }
    let Some(backup) = read_archive(root, BACKUP, REGISTRY_BYTES)? else {
        return Ok(());
    };
    if crate::plugin::checksum(&backup).as_bytes() != input {
        return Ok(());
    }
    // Commit may have returned an error after rename and before this sync.
    std::fs::File::open(root)?.sync_all()?;
    complete_primary(root, input)
}

fn backup_slot(root: &std::path::Path, raw: &[u8]) -> Result<(&'static str, bool)> {
    let primary = read_archive(root, BACKUP, REGISTRY_BYTES)?;
    let receipt = read_archive(root, RECEIPT, 64)?;
    if let Some(digest) = &receipt {
        if primary
            .as_ref()
            .is_none_or(|p| crate::plugin::checksum(p).as_bytes() != digest)
        {
            return Err(CoreError::Storage(
                "unverified recovery archive; preserve and inspect".into(),
            ));
        }
    }
    match primary {
        None => Ok((BACKUP, true)),
        Some(p) if p == raw => Ok((BACKUP, receipt.is_none())),
        Some(_) if receipt.is_some() => Ok((SECOND_BACKUP, false)),
        Some(_) => Err(CoreError::Storage(
            "recovery backup differs; preserve and inspect".into(),
        )),
    }
}

#[cfg(test)]
fn commit_with_hook(
    root: &std::path::Path,
    snapshot: &Snapshot,
    selection: &[usize],
    hook: impl FnMut(FailurePoint) -> std::io::Result<()>,
) -> Result<Vec<InstalledPlugin>> {
    commit_rows(root, snapshot, selection, &[], &[], &[], hook)
}

fn commit_rows(
    root: &std::path::Path,
    snapshot: &Snapshot,
    selection: &[usize],
    repairs: &[usize],
    authors: &[AuthorEdit],
    posters: &[usize],
    mut hook: impl FnMut(FailurePoint) -> std::io::Result<()>,
) -> Result<Vec<InstalledPlugin>> {
    use std::io::Write;
    if selection.is_empty() {
        return Err(CoreError::Storage("empty recovery selection".into()));
    }
    let _guard = super::source_lock()?;
    let (kind, raw) = selected_source(root)?;
    if kind != snapshot.kind || crate::plugin::checksum(&raw) != snapshot.digest {
        return Err(CoreError::Storage("recovery snapshot changed".into()));
    }
    let rows = inspect_source(kind, &raw)?;
    // A valid active registry cannot be replaced via this recovery flow.
    if kind == SourceKind::Registry {
        if let Ok(registry) = serde_json::from_slice::<super::SourceRegistry>(&raw) {
            if registry.version == 1 && super::check_registry(&registry.plugins).is_ok() {
                return Err(CoreError::Storage("registry is healthy".into()));
            }
        }
    }
    let mut candidates = import_rows(&rows, selection, repairs, authors, posters)?;
    let old_ids: std::collections::HashSet<String> = rows
        .iter()
        .filter_map(|row| serde_json::from_str::<InstalledPlugin>(row.original.get()).ok())
        .filter_map(|p| (!p.installation_id.is_empty()).then_some(p.installation_id))
        .collect();
    let mut generated = std::collections::HashSet::new();
    for p in &mut candidates {
        let mut assigned = false;
        for _ in 0..32 {
            let id = secure_id()?;
            if !old_ids.contains(&id) && generated.insert(id.clone()) {
                p.installation_id = id;
                assigned = true;
                break;
            }
        }
        if !assigned {
            return Err(CoreError::Storage("unable to allocate identity".into()));
        }
        if p.enabled || p.domain_confirmed {
            return Err(CoreError::Storage("recovery attempted authority".into()));
        }
    }
    super::check_registry(&candidates)?;
    let registry = super::SourceRegistry {
        version: 1,
        plugins: candidates.clone(),
    };
    let proposed = serde_json::to_vec(&registry)?;
    if proposed.len() as u64 > REGISTRY_BYTES {
        return Err(CoreError::Storage(
            "recovered registry exceeds budget".into(),
        ));
    }

    // An existing completed backup is immutable; only a byte-identical backup
    // can satisfy this transaction. Never follow symlinks or open special files.
    let (slot, record_primary) = backup_slot(root, &raw)?;
    let mut backup = match open_private_source(root, slot) {
        Ok(file) => file,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            stage_backup(root, slot, |file| {
                file.write_all(&raw)?;
                hook(FailurePoint::BackupFileSync)
            })?;
            open_private_source(root, slot)?
        }
        Err(e) => return Err(e.into()),
    };
    use std::io::Read;
    if backup.metadata()?.len() != raw.len() as u64 {
        return Err(CoreError::Storage(
            "recovery backup differs; preserve and inspect".into(),
        ));
    }
    let mut existing = Vec::new();
    (&mut backup)
        .take(REGISTRY_BYTES + 1)
        .read_to_end(&mut existing)?;
    if existing != raw {
        return Err(CoreError::Storage(
            "recovery backup differs; preserve and inspect".into(),
        ));
    }
    backup.sync_all()?;
    hook(FailurePoint::BackupFileSynced)?;
    hook(FailurePoint::BackupDirectorySync)?;
    std::fs::File::open(root)?.sync_all()?;
    hook(FailurePoint::BackupDirectorySynced)?;
    let base = root.canonicalize()?;
    if record_primary {
        let output = crate::plugin::checksum(&proposed);
        super::atomic_write_with(&base.join(TRANSACTION), |file| {
            file.write_all(snapshot.digest.as_bytes())?;
            file.write_all(output.as_bytes())
        })?;
    }
    let path = base.join(super::SOURCE_REGISTRY);
    let hook = std::cell::RefCell::new(hook);
    super::publish_with_directory_sync(
        &path,
        |file| {
            (hook.borrow_mut())(FailurePoint::RegistryWrite)?;
            file.write_all(&proposed)
        },
        |parent| {
            (hook.borrow_mut())(FailurePoint::RegistryRenamed)?;
            std::fs::File::open(parent)?.sync_all()
        },
    )?;
    if record_primary {
        // Only a completed, directory-synced publication can authorize using
        // the secondary slot for different bytes in a later incident.
        complete_primary(root, snapshot.digest.as_bytes())?;
    }
    Ok(candidates)
}

#[cfg(test)]
mod transaction_tests {
    use super::*;
    use std::{
        fs,
        path::PathBuf,
        sync::atomic::{AtomicUsize, Ordering},
    };
    static NEXT: AtomicUsize = AtomicUsize::new(0);
    struct Root(PathBuf);
    impl Root {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!(
                "recover-txn-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            fs::create_dir(&path).unwrap();
            Self(path)
        }
    }
    impl Drop for Root {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    fn fixture(root: &std::path::Path) -> (Vec<u8>, InstalledPlugin) {
        let mut good = crate::plugin::import_manifest(include_bytes!(
            "../../../examples/plugins/site-template.json"
        ))
        .unwrap();
        good.enabled = true;
        good.domain_confirmed = true;
        good.installation_id = "f31247aa-7b7e-4be3-bf13-4df690c44f0f".into();
        let mut bad = good.clone();
        bad.manifest.id = "incompatible.example".into();
        bad.checksum = "tampered".into();
        let raw =
            serde_json::to_vec(&serde_json::json!({"version":1,"plugins":[good,bad]})).unwrap();
        fs::write(root.join("source-registry.json"), &raw).unwrap();
        let previous: InstalledPlugin = serde_json::from_value(
            serde_json::from_slice::<serde_json::Value>(&raw).unwrap()["plugins"][0].clone(),
        )
        .unwrap();
        (raw, previous)
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn legacy_badge_repair_requires_verified_content_and_explicit_row_consent() {
        let root = Root::new();
        let mut old = crate::plugin::import_manifest(include_bytes!(
            "../../../examples/plugins/site-template.json"
        ))
        .unwrap();
        old.enabled = true;
        old.domain_confirmed = true;
        old.installation_id = "prior".into();
        let site = old.manifest.site.as_mut().unwrap();
        // Legacy unquoted integers are compatible; use an invalid fractional value.
        site.selectors.get_mut("cardBadge").unwrap().selector = "[data-size=1.5]".into();
        old.checksum = crate::plugin::checksum(&serde_json::to_vec(&old.manifest).unwrap());
        let raw = serde_json::to_vec(&[&old]).unwrap();
        fs::write(root.0.join("plugins.json"), &raw).unwrap();
        let p = inspect_registry(&root.0).unwrap();
        assert_eq!(p.rows[0].status, Status::RemoveInvalidBadge);
        assert!(commit_with_hook(&root.0, &p.snapshot, &[0], |_| Ok(())).is_err());
        let restored = commit_rows(&root.0, &p.snapshot, &[0], &[0], &[], &[], |_| Ok(())).unwrap();
        let new = &restored[0];
        assert!(!new.enabled && !new.domain_confirmed);
        assert!(!new.installation_id.is_empty() && new.installation_id != old.installation_id);
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), raw);
        assert_eq!(fs::read(root.0.join("plugins.json")).unwrap(), raw);
        let mut expected = old.manifest.clone();
        expected
            .site
            .as_mut()
            .unwrap()
            .selectors
            .remove("cardBadge");
        assert_eq!(new.manifest, expected);
        let mut damaged = old.clone();
        damaged.checksum = "unknown".into();
        let bad = serde_json::to_vec(&[&damaged]).unwrap();
        assert_eq!(
            inspect_source(SourceKind::Legacy, &bad).unwrap()[0].status,
            Status::Incompatible
        );
        let active = serde_json::to_vec(&serde_json::json!({"version":1,"plugins":[old]})).unwrap();
        let primary = Root::new();
        fs::write(primary.0.join("source-registry.json"), &active).unwrap();
        assert!(super::super::load_plugins(&primary.0).is_err());
        let inspected = inspect_registry(&primary.0).unwrap();
        assert_eq!(inspected.rows[0].status, Status::RemoveInvalidBadge);
        assert!(commit_with_hook(&primary.0, &inspected.snapshot, &[0], |_| Ok(())).is_err());
        let recovered = commit_rows(
            &primary.0,
            &inspected.snapshot,
            &[0],
            &[0],
            &[],
            &[],
            |_| Ok(()),
        )
        .unwrap();
        assert_eq!(recovered[0].manifest, expected);
        assert!(!recovered[0].enabled && !recovered[0].domain_confirmed);
        assert_ne!(recovered[0].installation_id, old.installation_id);
        assert_eq!(fs::read(primary.0.join(BACKUP)).unwrap(), active);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn incompatible_optional_poster_can_be_explicitly_removed_without_restoring_authority() {
        let root = Root::new();
        let (_, mut old) = fixture(&root.0);
        old.domain_confirmed = true;
        old.enabled = true;
        let mut poster = old.manifest.site.as_ref().unwrap().selectors["cardTitle"].clone();
        poster.selector = "a[data-id=123]".into();
        old.manifest
            .site
            .as_mut()
            .unwrap()
            .selectors
            .insert("detailPoster".into(), poster);
        old.checksum = crate::plugin::checksum(&serde_json::to_vec(&old.manifest).unwrap());
        let raw = serde_json::to_vec(&serde_json::json!({"version":1,"plugins":[old]})).unwrap();
        let source = root.0.join("source-registry.json");
        fs::write(&source, &raw).unwrap();
        assert!(super::super::load_plugins(&root.0).is_err());
        let preview = inspect_registry(&root.0).unwrap();
        assert_eq!(preview.rows[0].status, Status::RemoveInvalidPoster);
        let select = |extra: serde_json::Value| {
            let mut choice = serde_json::json!({"snapshot": preview.snapshot, "indices":[0]});
            choice
                .as_object_mut()
                .unwrap()
                .extend(extra.as_object().unwrap().clone());
            serde_json::from_value(choice).unwrap()
        };
        assert!(restore_registry(&root.0, select(serde_json::json!({}))).is_err());
        assert!(restore_registry(
            &root.0,
            select(serde_json::json!({
                "remove_invalid_badges":[0],
            }))
        )
        .is_err());
        assert_eq!(fs::read(&source).unwrap(), raw);
        restore_registry(
            &root.0,
            select(serde_json::json!({
                "remove_invalid_posters":[0],
            })),
        )
        .unwrap();
        let restored = super::super::load_plugins(&root.0).unwrap();
        let mut expected = old.manifest;
        expected
            .site
            .as_mut()
            .unwrap()
            .selectors
            .remove("detailPoster");
        assert_eq!(restored[0].manifest, expected);
        assert_ne!(restored[0].installation_id, old.installation_id);
        assert!(!restored[0].enabled && !restored[0].domain_confirmed);
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), raw);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn primary_author_repair_binds_snapshot_row_and_exact_edit() {
        let root = Root::new();
        let (_, mut old) = fixture(&root.0);
        let site = old.manifest.site.as_mut().unwrap();
        let mut author = site.selectors["cardTitle"].clone();
        author.selector = "div[data-order=1.5]".into();
        site.selectors.insert("cardAuthor".into(), author);
        old.checksum = crate::plugin::checksum(&serde_json::to_vec(&old.manifest).unwrap());
        let raw = serde_json::to_vec(&serde_json::json!({"version":1,"plugins":[old]})).unwrap();
        let path = root.0.join("source-registry.json");
        fs::write(&path, &raw).unwrap();
        let p = inspect_registry(&root.0).unwrap();
        assert_eq!(p.rows[0].status, Status::ReplaceInvalidAuthor);
        let select = |key: &str| {
            serde_json::from_value::<Selection>(serde_json::json!({
                "snapshot":p.snapshot,"indices":[0],(key):[0]
            }))
            .unwrap()
        };
        assert!(restore_registry(&root.0, select("remove_invalid_badges")).is_err());
        assert_eq!(fs::read(&path).unwrap(), raw);
        let edit = |selector: &str| {
            serde_json::from_value::<Selection>(serde_json::json!({
                "snapshot":p.snapshot, "indices":[0], "author_edits":[{"row":0,"selector":selector}]
            }))
            .unwrap()
        };
        assert!(restore_registry(&root.0, edit("div[data-order=1.5]")).is_err());
        assert_eq!(fs::read(&path).unwrap(), raw);
        restore_registry(&root.0, edit(".creator")).unwrap();
        let recovered = super::super::load_plugins(&root.0).unwrap();
        let mut expected = old.manifest.clone();
        expected
            .site
            .as_mut()
            .unwrap()
            .selectors
            .get_mut("cardAuthor")
            .unwrap()
            .selector = ".creator".into();
        assert_eq!(recovered.len(), 1);
        assert_eq!(recovered[0].manifest, expected);
        assert!(!recovered[0].enabled && !recovered[0].domain_confirmed);
        assert_ne!(recovered[0].installation_id, old.installation_id);
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), raw);
        assert!(restore_registry(&root.0, edit(".creator")).is_err());
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn recovery_accepts_previously_imported_manifest_expanded_by_defaults() {
        let root = Root::new();
        let mut value: serde_json::Value = serde_json::from_slice(include_bytes!(
            "../../../examples/plugins/site-template.json"
        ))
        .unwrap();
        value.as_object_mut().unwrap().remove("description");
        let base_size = serde_json::to_vec(&value).unwrap().len();
        let extra = (crate::plugin::MANIFEST_BYTES - base_size) / 16;
        value["permissions"]
            .as_array_mut()
            .unwrap()
            .extend((0..extra).map(|_| serde_json::json!("storage:local")));
        let mut input = serde_json::to_vec(&value).unwrap();
        assert!(input.len() <= crate::plugin::MANIFEST_BYTES);
        input.resize(crate::plugin::MANIFEST_BYTES, b' ');
        let mut old = crate::plugin::import_manifest(&input).unwrap();
        input.push(b' ');
        assert!(crate::plugin::import_manifest(&input).is_err());
        let canonical = serde_json::to_vec(&old.manifest).unwrap();
        assert!(
            canonical.len() > crate::plugin::MANIFEST_BYTES,
            "canonical size {}",
            canonical.len()
        );
        old.enabled = true;
        old.domain_confirmed = true;
        old.installation_id = "old-installed-instance".into();
        let mut bad = old.clone();
        bad.manifest.id = "bad-source".into();
        bad.checksum = "tampered".into();
        let mut unclean = old.clone();
        unclean.manifest.id = "unclean-source".into();
        unclean.manifest.name = "unsafe\u{202e}name".into();
        unclean.checksum = crate::plugin::checksum(&serde_json::to_vec(&unclean.manifest).unwrap());
        let raw = serde_json::to_vec(&serde_json::json!({
            "version":1,"plugins":[old, bad, unclean]
        }))
        .unwrap();
        fs::write(root.0.join("source-registry.json"), &raw).unwrap();
        let snapshot = preview(&root.0).unwrap();
        let rows = inspect_source(SourceKind::Registry, &raw).unwrap();
        assert_eq!(rows[0].status, Status::Review);
        assert_eq!(rows[1].status, Status::Incompatible);
        assert_eq!(rows[2].status, Status::Incompatible);
        let result = commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).unwrap();
        assert_eq!(result.len(), 1);
        assert_eq!(result[0].checksum, old.checksum);
        assert!(!result[0].enabled && !result[0].domain_confirmed);
        assert_ne!(result[0].installation_id, old.installation_id);
        assert_eq!(
            fs::read(root.0.join("source-registry-recovery-backup.json")).unwrap(),
            raw
        );
        assert_eq!(super::super::load_plugins(&root.0).unwrap(), result);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn checksum_valid_noncanonical_registry_is_recoverable_without_granting_authority() {
        let root = Root::new();
        let (_, old) = fixture(&root.0);
        let mut unclean = old.clone();
        unclean.manifest.id = "unclean-source".into();
        unclean.manifest.name = "unsafe\u{202e}name".into();
        unclean.checksum = crate::plugin::checksum(&serde_json::to_vec(&unclean.manifest).unwrap());
        let raw = serde_json::to_vec(&serde_json::json!({
            "version": 1, "plugins": [old, unclean]
        }))
        .unwrap();
        let path = root.0.join("source-registry.json");
        fs::write(&path, &raw).unwrap();

        // Neither loading nor an ordinary save may authorize or erase this
        // registry; only the explicitly selected, canonical row is recoverable.
        assert!(super::super::load_plugins(&root.0).is_err());
        assert!(super::super::save_plugins(&root.0, &[]).is_err());
        assert_eq!(fs::read(&path).unwrap(), raw);
        let snapshot = preview(&root.0).unwrap();
        let rows = inspect_source(SourceKind::Registry, &raw).unwrap();
        assert_eq!(rows[0].status, Status::Review);
        assert_eq!(rows[1].status, Status::Incompatible);
        assert!(commit_with_hook(&root.0, &snapshot, &[1], |_| Ok(())).is_err());
        assert_eq!(fs::read(&path).unwrap(), raw);

        let restored = commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).unwrap();
        assert_eq!(restored.len(), 1);
        assert_eq!(restored[0].checksum, old.checksum);
        assert!(!restored[0].enabled && !restored[0].domain_confirmed);
        assert_ne!(restored[0].installation_id, old.installation_id);
        assert_eq!(super::super::load_plugins(&root.0).unwrap(), restored);
        assert_eq!(
            fs::read(root.0.join("source-registry-recovery-backup.json")).unwrap(),
            raw
        );
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn recovery_backups_original_and_publishes_only_inert_new_identity() {
        let root = Root::new();
        let (raw, old) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        let restored = commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).unwrap();
        assert_eq!(
            fs::read(root.0.join("source-registry-recovery-backup.json")).unwrap(),
            raw
        );
        assert_eq!(restored.len(), 1);
        assert!(!restored[0].enabled && !restored[0].domain_confirmed);
        assert_ne!(restored[0].installation_id, old.installation_id);
        assert_eq!(restored[0].installation_id.len(), 36);
        assert_eq!(super::super::load_plugins(&root.0).unwrap(), restored);
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn fails_before_publication_and_retry_verifies_existing_backup() {
        for stage in [
            FailurePoint::BackupFileSync,
            FailurePoint::BackupFileSynced,
            FailurePoint::BackupDirectorySync,
            FailurePoint::BackupDirectorySynced,
            FailurePoint::RegistryWrite,
        ] {
            let root = Root::new();
            let (raw, _) = fixture(&root.0);
            let snapshot = preview(&root.0).unwrap();
            assert!(
                commit_with_hook(&root.0, &snapshot, &[0], |p| if p == stage {
                    Err(std::io::Error::other("injected"))
                } else {
                    Ok(())
                })
                .is_err()
            );
            assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
            if stage == FailurePoint::BackupFileSync {
                assert!(!root.0.join(BACKUP).exists());
            } else {
                assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), raw);
            }
            assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_ok());
        }
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn uncertain_directory_sync_keeps_original_and_never_reauthorizes() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |stage| {
            if stage == FailurePoint::RegistryRenamed {
                Err(std::io::Error::other("injected"))
            } else {
                Ok(())
            }
        })
        .is_err());
        assert_eq!(
            fs::read(root.0.join("source-registry-recovery-backup.json")).unwrap(),
            raw
        );
        let after = super::super::load_plugins(&root.0).unwrap();
        assert_eq!(after.len(), 1);
        assert!(!after[0].enabled && !after[0].domain_confirmed);
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn restart_repairs_receipt_and_a_later_incident_can_use_secondary_slot() {
        let root = Root::new();
        let (first, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |stage| {
            if stage == FailurePoint::RegistryRenamed {
                Err(std::io::Error::other("process exited before receipt"))
            } else {
                Ok(())
            }
        })
        .is_err());
        assert!(!root.0.join(RECEIPT).exists());
        let recovered = super::super::load_plugins(&root.0).unwrap();
        assert_eq!(recovered.len(), 1);
        assert!(!recovered[0].enabled && !recovered[0].domain_confirmed);
        assert_eq!(
            fs::read(root.0.join(RECEIPT)).unwrap(),
            snapshot.digest.as_bytes()
        );
        assert!(!root.0.join(TRANSACTION).exists());

        let mut second = first.clone();
        second.push(b' ');
        fs::write(root.0.join(super::super::SOURCE_REGISTRY), &second).unwrap();
        commit_with_hook(&root.0, &preview(&root.0).unwrap(), &[0], |_| Ok(())).unwrap();
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), first);
        assert_eq!(fs::read(root.0.join(SECOND_BACKUP)).unwrap(), second);
    }

    #[test]
    fn pending_record_does_not_verify_unpublished_or_substituted_bytes() {
        for (point, change_backup) in [
            (FailurePoint::RegistryWrite, false),
            (FailurePoint::RegistryRenamed, false),
            (FailurePoint::RegistryRenamed, true),
        ] {
            let root = Root::new();
            fixture(&root.0);
            let snapshot = preview(&root.0).unwrap();
            assert!(commit_with_hook(&root.0, &snapshot, &[0], |stage| {
                if stage == point {
                    Err(std::io::Error::other("interrupted"))
                } else {
                    Ok(())
                }
            })
            .is_err());
            if point == FailurePoint::RegistryRenamed {
                let name = if change_backup {
                    BACKUP
                } else {
                    super::super::SOURCE_REGISTRY
                };
                let path = root.0.join(name);
                let mut bytes = fs::read(&path).unwrap();
                bytes.push(b' ');
                fs::write(path, bytes).unwrap();
            }
            let _ = super::super::load_plugins(&root.0);
            assert!(!root.0.join(RECEIPT).exists());
        }
    }

    #[test]
    fn stale_or_unsafe_source_never_writes() {
        let root = Root::new();
        let (mut raw, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        raw.push(b' ');
        fs::write(root.0.join("source-registry.json"), &raw).unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
        assert!(!root.0.join("source-registry-recovery-backup.json").exists());
        assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn later_incident_needs_a_verified_backup_and_never_overwrites_either_slot() {
        let root = Root::new();
        let (first, _) = fixture(&root.0);
        let commit = || commit_with_hook(&root.0, &preview(&root.0).unwrap(), &[0], |_| Ok(()));
        commit().unwrap();
        let mut second = first.clone();
        second.push(b' ');
        let active = root.0.join(super::super::SOURCE_REGISTRY);
        fs::write(&active, &second).unwrap();
        let receipt = fs::read(root.0.join(RECEIPT)).unwrap();
        fs::remove_file(root.0.join(RECEIPT)).unwrap();
        assert!(commit().is_err());
        assert!(!root.0.join(SECOND_BACKUP).exists());
        fs::write(root.0.join(RECEIPT), receipt).unwrap();
        commit().unwrap();
        let mut third = second.clone();
        third.push(b' ');
        fs::write(&active, &third).unwrap();
        assert!(commit().is_err());
        assert_eq!(fs::read(active).unwrap(), third);
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), first);
        assert_eq!(fs::read(root.0.join(SECOND_BACKUP)).unwrap(), second);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn active_registry_above_4096_rows_can_be_saved_loaded_and_reviewed() {
        let root = Root::new();
        let mut plugins = Vec::new();
        let mut p = crate::plugin::import_manifest(include_bytes!(
            "../../../examples/plugins/title-sort.json"
        ))
        .unwrap();
        for i in 0..=MAX_SMALL_ROWS {
            p.manifest.id = format!("source.{i}");
            p.checksum = crate::plugin::checksum(&serde_json::to_vec(&p.manifest).unwrap());
            plugins.push(p.clone());
        }
        super::super::save_plugins(&root.0, &plugins).unwrap();
        assert_eq!(
            super::super::load_plugins(&root.0).unwrap().len(),
            plugins.len()
        );
        let preview = inspect_registry(&root.0).unwrap();
        assert_eq!(preview.rows.len(), plugins.len());
        assert!(preview.rows.iter().all(|r| r.status == Status::Review));
        let file = root.0.join(super::super::SOURCE_REGISTRY);
        let raw = fs::read_to_string(&file)
            .unwrap()
            .replacen(&plugins[0].checksum, "damaged", 1);
        fs::write(&file, raw).unwrap();
        let damaged = inspect_registry(&root.0).unwrap();
        assert_eq!(damaged.rows[0].status, Status::Incompatible);
        let saved =
            commit_with_hook(&root.0, &damaged.snapshot, &[MAX_SMALL_ROWS], |_| Ok(())).unwrap();
        assert_eq!(saved[0].manifest.id, plugins[MAX_SMALL_ROWS].manifest.id);
    }

    #[test]
    fn backup_conflict_never_replaces_any_file() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        let backup = root.0.join("source-registry-recovery-backup.json");
        fs::write(&backup, b"existing").unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
        assert_eq!(fs::read(backup).unwrap(), b"existing");
        assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn concurrent_commits_have_one_winner_and_inert_state() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let s = preview(&root.0).unwrap();
        std::thread::scope(|scope| {
            let a = scope.spawn(|| commit_with_hook(&root.0, &s, &[0], |_| Ok(())));
            let b = scope.spawn(|| commit_with_hook(&root.0, &s, &[0], |_| Ok(())));
            assert_ne!(a.join().unwrap().is_ok(), b.join().unwrap().is_ok());
        });
        assert_eq!(
            fs::read(root.0.join("source-registry-recovery-backup.json")).unwrap(),
            raw
        );
        assert!(super::super::load_plugins(&root.0)
            .unwrap()
            .iter()
            .all(|p| !p.enabled && !p.domain_confirmed));
    }
    #[test]
    fn legacy_source_cannot_overwrite_new_registry() {
        let root = Root::new();
        let mut p = crate::plugin::import_manifest(include_bytes!(
            "../../../examples/plugins/site-template.json"
        ))
        .unwrap();
        p.enabled = true;
        p.domain_confirmed = true;
        fs::write(
            root.0.join("plugins.json"),
            serde_json::to_vec(&vec![p]).unwrap(),
        )
        .unwrap();
        let snap = preview(&root.0).unwrap();
        assert_eq!(snap.kind, SourceKind::Legacy);
        fs::write(
            root.0.join("source-registry.json"),
            br#"{"version":1,"plugins":[]}"#,
        )
        .unwrap();
        assert!(commit_with_hook(&root.0, &snap, &[0], |_| Ok(())).is_err());
        assert!(!root.0.join("source-registry-recovery-backup.json").exists());
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn symlink_backup_cannot_alias_original_and_destroy_it() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        let backup = root.0.join("source-registry-recovery-backup.json");
        std::os::unix::fs::symlink("source-registry.json", &backup).unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
        assert!(fs::symlink_metadata(&backup)
            .unwrap()
            .file_type()
            .is_symlink());
        assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
    }
    #[test]
    fn unknown_source_format_is_never_recovered() {
        let root = Root::new();
        let raw = b"[]";
        fs::write(root.0.join("source-registry.json"), raw).unwrap();
        assert!(preview(&root.0).is_err());
        assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn registry_symlink_does_not_fall_back_to_old_authority() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        fs::remove_file(root.0.join("source-registry.json")).unwrap();
        fs::write(root.0.join("actual.json"), &raw).unwrap();
        std::os::unix::fs::symlink("actual.json", root.0.join("source-registry.json")).unwrap();
        fs::write(root.0.join("plugins.json"), b"[]").unwrap();
        assert!(preview(&root.0).is_err());
        assert_eq!(fs::read(root.0.join("actual.json")).unwrap(), raw);
        assert!(!root.0.join("source-registry-recovery-backup.json").exists());
    }
    #[test]
    fn healthy_registry_is_never_replaced_by_recovery() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let mut value: serde_json::Value = serde_json::from_slice(&raw).unwrap();
        value["plugins"].as_array_mut().unwrap().pop();
        let healthy = serde_json::to_vec(&value).unwrap();
        fs::write(root.0.join("source-registry.json"), &healthy).unwrap();
        let snapshot = preview(&root.0).unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
        assert_eq!(
            fs::read(root.0.join("source-registry.json")).unwrap(),
            healthy
        );
        assert!(!root.0.join("source-registry-recovery-backup.json").exists());
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn interrupted_staging_is_retryable_without_overwriting_a_completed_backup() {
        use std::io::Write;
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        assert!(stage_backup(&root.0, BACKUP, |file| {
            file.write_all(&raw[..raw.len() / 2])?;
            Err(std::io::Error::other("injected write failure"))
        })
        .is_err());
        assert!(!root.0.join(BACKUP).exists());
        // Simulate losing power before the staging guard could clean up.
        fs::write(root.0.join(STAGING), b"interrupted").unwrap();
        let snapshot = preview(&root.0).unwrap();
        commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).unwrap();
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), raw);
        assert!(!root.0.join(STAGING).exists());
        assert_eq!(
            stage_backup(&root.0, BACKUP, |file| file.write_all(b"different"))
                .unwrap_err()
                .kind(),
            std::io::ErrorKind::AlreadyExists
        );
        assert_eq!(fs::read(root.0.join(BACKUP)).unwrap(), raw);
    }

    #[test]
    fn a_partial_existing_backup_blocks_publication() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        let backup = root.0.join("source-registry-recovery-backup.json");
        fs::write(&backup, &raw[..raw.len() / 2]).unwrap();
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
        assert_eq!(fs::read(&backup).unwrap(), raw[..raw.len() / 2]);
        assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
    }

    // Hosts without renameat2 still run preview, format validation and the
    // pre-publication rejection cases above. This case makes the platform
    // difference explicit: publication is unsupported, so a commit fails
    // closed and never rewrites the original registry.
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    #[test]
    fn unsupported_backup_publication_never_rewrites_the_original_registry() {
        let root = Root::new();
        let (raw, _) = fixture(&root.0);
        let snapshot = preview(&root.0).unwrap();
        assert_eq!(snapshot.digest, crate::plugin::checksum(&raw));
        assert!(commit_with_hook(&root.0, &snapshot, &[0], |_| Ok(())).is_err());
        assert_eq!(fs::read(root.0.join("source-registry.json")).unwrap(), raw);
        assert!(!root.0.join(BACKUP).exists());
        // No receipt or pending record may be left that would authorize a
        // later slot silently.
        assert!(!root.0.join(RECEIPT).exists());
        assert!(!root.0.join(TRANSACTION).exists());
    }
}
