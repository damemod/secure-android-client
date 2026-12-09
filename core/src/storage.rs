//! App-private storage. Every path is derived from a caller-supplied root and
//! checked to remain inside it, so a stored name can never escape the sandbox.

pub mod recovery;

use crate::error::{CoreError, Result};
use crate::model::{Card, DownloadRecord, InstalledPlugin, Settings};
use std::collections::{BTreeMap, BTreeSet};
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, BufReader, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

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

const LOCAL_JSON_BYTES: u64 = 8 * 1024 * 1024;

fn open_regular_file(path: &Path) -> Result<Option<(File, fs::Metadata)>> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = match options.open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    let metadata = file.metadata()?;
    if !metadata.is_file() {
        return Err(CoreError::Storage("expected regular storage file".into()));
    }
    Ok(Some((file, metadata)))
}

pub(crate) fn read_bounded_file(path: &Path, limit: u64) -> Result<Option<Vec<u8>>> {
    let Some((file, metadata)) = open_regular_file(path)? else {
        return Ok(None);
    };
    read_bounded_regular_file(file, &metadata, limit).map(Some)
}

fn read_bounded_regular_file(file: File, metadata: &fs::Metadata, limit: u64) -> Result<Vec<u8>> {
    if metadata.len() > limit {
        return Err(CoreError::Storage("storage file exceeds size limit".into()));
    }
    let mut raw = Vec::new();
    // The opened file may grow after metadata is read.
    let read = file.take(limit + 1).read_to_end(&mut raw)?;
    if read as u64 > limit {
        return Err(CoreError::Storage("storage file exceeds size limit".into()));
    }
    Ok(raw)
}

/// Upper bound for the explicit legacy recovery seam. Deliberately far above
/// the active 8 MiB write cap: an old per-ID file can exceed that cap, and the
/// recovery path exists precisely to rescue such files. Bounded still, so a
/// corrupt or hostile file cannot drive an unbounded read.
const LEGACY_RECOVERY_BYTES: u64 = 256 * 1024 * 1024;

/// Read a legacy ID set without changing its bytes. Oversized legacy files are
/// accepted only through this deep recovery seam; normal readers keep the
/// 8 MiB cap. The WHOLE file is streamed within LEGACY_RECOVERY_BYTES: a bounded
/// prefix would silently drop IDs past the active cap, which is exactly the
/// data this path exists to recover. The legacy file is a single JSON array of
/// strings; `from_reader` walks it element by element and inserts straight
/// into the set, so an oversized file is never copied into memory twice and a
/// truncated final string becomes an error rather than a partial ID.
fn read_legacy_id_set(root: &Path, file_name: &str) -> Result<Option<BTreeSet<String>>> {
    let path = confined_path(root, file_name)?;
    let Some((handle, metadata)) = open_regular_file(&path)? else {
        return Ok(None);
    };
    if metadata.len() == 0 || metadata.len() > LEGACY_RECOVERY_BYTES {
        return Err(CoreError::Storage("invalid legacy id file".into()));
    }
    let ids: BTreeSet<String> =
        serde_json::from_reader(BufReader::new(handle.take(LEGACY_RECOVERY_BYTES)))?;
    if ids.is_empty() {
        return Err(CoreError::Storage("invalid legacy id file".into()));
    }
    Ok(Some(ids))
}

fn oversized_legacy_ids(root: &Path, name: &str) -> Result<Option<BTreeSet<String>>> {
    let path = confined_path(root, name)?;
    if open_regular_file(&path)?.is_some_and(|(_, m)| m.len() > LOCAL_JSON_BYTES) {
        return read_legacy_id_set(root, name);
    }
    Ok(None)
}

/// Recover watched IDs from an oversized legacy `watched.json` without
/// truncating the original file. Callers decide when to persist a new compact
/// file; until then normal readers continue to reject the oversized legacy
/// file under the 8 MiB cap.
pub fn recover_legacy_watched(root: &Path) -> Result<BTreeSet<String>> {
    read_legacy_id_set(root, "watched.json")?
        .ok_or_else(|| CoreError::Storage("legacy watched set not found".into()))
}

/// Recover favorite IDs from an oversized legacy `favorites.json`. The legacy
/// file remains in place; the returned set is only a recovery candidate until
/// the caller explicitly writes the compact v2 favorite state.
pub fn recover_legacy_favorites(root: &Path) -> Result<BTreeSet<String>> {
    read_legacy_id_set(root, "favorites.json")?
        .ok_or_else(|| CoreError::Storage("legacy favorite set not found".into()))
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub(crate) fn read_download_index_file(file: File) -> Result<Vec<DownloadRecord>> {
    let metadata = file.metadata()?;
    if !metadata.is_file() {
        return Err(CoreError::Storage("expected regular download index".into()));
    }
    let raw = read_bounded_regular_file(file, &metadata, LOCAL_JSON_BYTES)?;
    Ok(serde_json::from_slice(&raw)?)
}

pub(crate) fn read_json<T: serde::de::DeserializeOwned>(path: &Path) -> Result<Option<T>> {
    read_bounded_file(path, LOCAL_JSON_BYTES)?
        .map(|raw| serde_json::from_slice(&raw).map_err(CoreError::Json))
        .transpose()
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
    publish_with_directory_sync(path, write, |parent| File::open(parent)?.sync_all())
}

fn publish_with_directory_sync(
    path: &Path,
    write: impl FnOnce(&mut File) -> io::Result<()>,
    sync: impl FnOnce(&Path) -> io::Result<()>,
) -> io::Result<()> {
    let (parent, temp) = stage_atomic(path, write)?;
    publish_staged(path, parent, temp, sync)
}

fn stage_atomic(
    path: &Path,
    write: impl FnOnce(&mut File) -> io::Result<()>,
) -> io::Result<(&Path, TempPath)> {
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
    let (temp, mut file) = opened.ok_or_else(|| {
        io::Error::new(io::ErrorKind::AlreadyExists, "temporary file unavailable")
    })?;
    write(&mut file)?;
    file.sync_all()?;
    drop(file);
    Ok((parent, temp))
}

fn publish_staged(
    path: &Path,
    parent: &Path,
    mut temp: TempPath,
    sync: impl FnOnce(&Path) -> io::Result<()>,
) -> io::Result<()> {
    fs::rename(&temp.path, path)?;
    temp.published = true;
    // The new file is already visible. A sync failure must not undo its rename.
    sync(parent)
}

pub(crate) fn write_json<T: serde::Serialize + ?Sized>(path: &Path, value: &T) -> Result<()> {
    write_json_with_format(path, value, true)
}

fn write_json_with_format<T: serde::Serialize + ?Sized>(
    path: &Path,
    value: &T,
    pretty: bool,
) -> Result<()> {
    atomic_write_with(path, |file| encode_bounded(file, value, pretty))?;
    Ok(())
}

fn encode_bounded<T: serde::Serialize + ?Sized>(
    file: &mut File,
    value: &T,
    pretty: bool,
) -> io::Result<()> {
    struct BoundedWriter<'a> {
        file: &'a mut File,
        remaining: u64,
    }

    impl Write for BoundedWriter<'_> {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            if bytes.len() as u64 > self.remaining {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "storage JSON exceeds size limit",
                ));
            }
            let written = self.file.write(bytes)?;
            self.remaining -= written as u64;
            Ok(written)
        }

        fn flush(&mut self) -> io::Result<()> {
            self.file.flush()
        }
    }

    let mut writer = io::BufWriter::new(BoundedWriter {
        file,
        remaining: LOCAL_JSON_BYTES,
    });
    if pretty {
        serde_json::to_writer_pretty(&mut writer, value)
    } else {
        serde_json::to_writer(&mut writer, value)
    }
    .map_err(io::Error::from)?;
    writer.flush()
}

// Earlier test builds saved false as their default. Only a settings write
// from the new confirmation flow may preserve a stored opt-out on restart.
#[derive(serde::Deserialize, serde::Serialize)]
struct SettingsOnDisk<T> {
    #[serde(flatten)]
    settings: T,
    #[serde(default)]
    relay_http_opt_out_confirmed: bool,
}

pub fn load_settings(root: &Path) -> Result<Settings> {
    let Some(saved) =
        read_json::<SettingsOnDisk<Settings>>(&confined_path(root, "settings.json")?)?
    else {
        return Ok(Settings::default());
    };
    let mut settings = saved.settings;
    settings.relay_https_only |= !saved.relay_http_opt_out_confirmed;
    Ok(settings)
}

pub fn save_settings(root: &Path, settings: &Settings) -> Result<()> {
    write_json(
        &confined_path(root, "settings.json")?,
        &SettingsOnDisk {
            settings,
            relay_http_opt_out_confirmed: !settings.relay_https_only,
        },
    )
}

const SOURCE_REGISTRY: &str = "source-registry.json";
const REGISTRY_BYTES: u64 = 12 * 1024 * 1024;
static SOURCE_LOCK: Mutex<()> = Mutex::new(());

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct SourceRegistry {
    version: u8,
    plugins: Vec<InstalledPlugin>,
}

fn read_registry_json(path: &Path) -> Result<Option<SourceRegistry>> {
    read_bounded_file(path, REGISTRY_BYTES)?
        .map(|bytes| serde_json::from_slice(&bytes).map_err(CoreError::Json))
        .transpose()
}

/// Consume JSON whitespace without buffering the entire legacy array.
fn legacy_token(reader: &mut impl BufRead) -> Result<Option<u8>> {
    loop {
        let buf = reader.fill_buf()?;
        if buf.is_empty() {
            return Ok(None);
        }
        let spaces = buf
            .iter()
            .take_while(|b| matches!(b, b' ' | b'\n' | b'\r' | b'\t'))
            .count();
        let token = buf.get(spaces).copied();
        reader.consume(spaces);
        if token.is_some() {
            return Ok(token);
        }
    }
}

/// Visit old entries one at a time. The old writer capped individual imports,
/// but did not cap the length of the array. Keep each decoder individually bounded.
pub fn visit_legacy_plugins(
    file: File,
    visit: impl FnMut(InstalledPlugin, bool) -> Result<()>,
) -> Result<()> {
    visit_legacy_plugins_with_checksum(file, LegacyChecksum::SkipUnverified, visit)
}

enum LegacyChecksum {
    SkipUnverified,
    RequireMatch,
}

fn visit_legacy_plugins_with_checksum(
    file: File,
    checksum: LegacyChecksum,
    mut visit: impl FnMut(InstalledPlugin, bool) -> Result<()>,
) -> Result<()> {
    use serde::Deserialize;
    let mut reader = BufReader::new(file);
    let invalid = || CoreError::Storage("malformed legacy source array".into());
    if legacy_token(&mut reader)? != Some(b'[') {
        return Err(invalid());
    }
    reader.consume(1);
    if legacy_token(&mut reader)? != Some(b']') {
        loop {
            if legacy_token(&mut reader)? != Some(b'{') {
                return Err(invalid());
            }
            let mut decoder =
                serde_json::Deserializer::from_reader(reader.by_ref().take(REGISTRY_BYTES));
            let mut plugin = InstalledPlugin::deserialize(&mut decoder)?;
            if matching_checksum(&plugin) {
                // Checksum-matched entries were accepted and saved by an older
                // importer. Revalidate them with the same narrow selector
                // compatibility used by registry reads, not with the current
                // strict import grammar.
                let compatible = crate::plugin::revalidate_stored_manifest(plugin.manifest.clone())
                    .is_ok_and(|candidate| candidate.checksum == plugin.checksum);
                plugin.enabled = false;
                plugin.domain_confirmed = false;
                plugin.installation_id.clear();
                visit(plugin, compatible)?;
            } else if matches!(checksum, LegacyChecksum::RequireMatch) {
                return Err(CoreError::Storage(
                    "legacy manifest checksum mismatch; preserve plugins.json and review recovery"
                        .into(),
                ));
            }
            match legacy_token(&mut reader)? {
                Some(b',') => reader.consume(1),
                Some(b']') => break,
                _ => return Err(invalid()),
            }
        }
    }
    reader.consume(1);
    if legacy_token(&mut reader)?.is_some() {
        return Err(invalid());
    }
    Ok(())
}

fn matching_checksum(plugin: &InstalledPlugin) -> bool {
    serde_json::to_vec(&plugin.manifest)
        .is_ok_and(|bytes| crate::plugin::checksum(&bytes) == plugin.checksum)
}

fn valid_plugin(plugin: &InstalledPlugin) -> bool {
    // A matching checksum proves the stored bytes are unchanged, but does not
    // prove that they were sanitized by the importer. Require the same
    // canonical, validated manifest that recovery would accept, without
    // replacing the stored record or its authorization.
    matching_checksum(plugin)
        && crate::plugin::revalidate_stored_manifest(plugin.manifest.clone())
            .is_ok_and(|candidate| candidate.checksum == plugin.checksum)
}

fn check_registry(plugins: &[InstalledPlugin]) -> Result<()> {
    let mut ids = BTreeSet::new();
    if plugins.iter().any(|p| {
        !ids.insert(p.manifest.id.as_str())
            || !valid_plugin(p)
            || (p.enabled && !p.domain_confirmed)
    }) {
        return Err(CoreError::Storage("invalid source registry entry".into()));
    }
    Ok(())
}

fn persist_registry(path: &Path, plugins: &[InstalledPlugin]) -> Result<()> {
    check_registry(plugins)?;
    #[derive(serde::Serialize)]
    struct RegistryRef<'a> {
        version: u8,
        plugins: &'a [InstalledPlugin],
    }
    let raw = serde_json::to_vec(&RegistryRef {
        version: 1,
        plugins,
    })?;
    if raw.len() as u64 > REGISTRY_BYTES {
        return Err(CoreError::RegistryCapacity);
    }
    atomic_write_with(path, |file| file.write_all(&raw))?;
    Ok(())
}

fn sync_registry_directory(path: &Path) -> Result<()> {
    let parent = path
        .parent()
        .ok_or_else(|| io::Error::other("missing source registry parent"))?;
    File::open(parent)?.sync_all()?;
    Ok(())
}

fn source_lock() -> Result<std::sync::MutexGuard<'static, ()>> {
    SOURCE_LOCK
        .lock()
        .map_err(|_| CoreError::Storage("source registry unavailable".into()))
}

pub fn load_plugins(root: &Path) -> Result<Vec<InstalledPlugin>> {
    let _lock = source_lock()?;
    // Resolve the app root, but leave the final component for O_NOFOLLOW.
    let path = confined_path(root, ".")?.join(SOURCE_REGISTRY);
    if let Some(registry) = read_registry_json(&path)? {
        if registry.version != 1 {
            return Err(CoreError::Storage("unknown source registry version".into()));
        }
        check_registry(&registry.plugins)?;
        // Recovery after a rename whose directory sync reported an error.
        sync_registry_directory(&path)?;
        // A receipt repair failure must not hide an already validated registry.
        // A later save retries the repair before it can replace those bytes.
        let _ = recovery::settle_primary(root);
        return Ok(registry.plugins);
    }
    let legacy = confined_path(root, ".")?.join("plugins.json");
    let Some((file, _)) = open_regular_file(&legacy)? else {
        return Ok(Vec::new());
    };
    let mut ids = BTreeSet::new();
    let mut plugins = Vec::new();
    let mut size = br#"{"version":1,"plugins":[]}"#.len();
    visit_legacy_plugins_with_checksum(file, LegacyChecksum::RequireMatch, |p, compatible| {
        if !compatible {
            return Err(CoreError::Storage(
                "legacy manifest requires review; preserve plugins.json and run recover-plugins"
                    .into(),
            ));
        }
        if !ids.insert(p.manifest.id.clone()) {
            return Err(CoreError::Storage(
                "duplicate legacy source id; preserve plugins.json and review recovery".into(),
            ));
        }
        size += serde_json::to_vec(&p)?.len() + usize::from(!plugins.is_empty());
        if size as u64 > LOCAL_JSON_BYTES {
            return Err(CoreError::Storage("legacy library exceeds active registry capacity; preserve plugins.json and recover manifests with recover-plugins".into()));
        }
        plugins.push(p);
        Ok(())
    })?;
    persist_registry(&path, &plugins)?;
    Ok(plugins)
}

pub fn save_plugins(root: &Path, plugins: &[InstalledPlugin]) -> Result<()> {
    let _lock = source_lock()?;
    recovery::settle_primary(root)?;
    // Resolve the app root, but leave the final component for O_NOFOLLOW.
    let path = confined_path(root, ".")?.join(SOURCE_REGISTRY);
    // Ordinary saves must never erase the evidence needed by explicit recovery.
    if let Some(existing) = read_registry_json(&path)? {
        if existing.version != 1 {
            return Err(CoreError::Storage("unknown source registry version".into()));
        }
        check_registry(&existing.plugins)?;
    } else {
        // A legacy file is still the recovery authority until a successful
        // load/migration or explicit recovery creates the primary registry.
        let legacy = confined_path(root, ".")?.join("plugins.json");
        if open_regular_file(&legacy)?.is_some() {
            return Err(CoreError::Storage(
                "legacy source library must be migrated or recovered before saving".into(),
            ));
        }
    }
    persist_registry(&path, plugins)
}

pub fn watched_set(root: &Path) -> Result<BTreeSet<String>> {
    Ok(read_json::<BTreeSet<String>>(&confined_path(root, "watched.json")?)?.unwrap_or_default())
}

pub mod favorites_v2;
pub mod marks;
pub use favorites_v2::{load as favorites, set as set_favorite, Library as Favorites};

pub fn favorite_set(root: &Path) -> Result<BTreeSet<String>> {
    Ok(read_json::<BTreeSet<String>>(&confined_path(root, "favorites.json")?)?.unwrap_or_default())
}

#[derive(serde::Serialize, serde::Deserialize, Default)]
struct LegacyFavorites {
    pub ids: BTreeSet<String>,
    pub cards: Vec<Card>,
}

fn card_identity(card: &Card) -> String {
    if card.source_id.is_empty() {
        card.id.clone()
    } else {
        format!(
            "v1:{}:{}:{}",
            card.source_id.encode_utf16().count(),
            card.source_id,
            card.id
        )
    }
}

static FAVORITES_LOCK: Mutex<()> = Mutex::new(());

fn legacy_favorites(root: &Path) -> Result<LegacyFavorites> {
    let path = confined_path(root, "favorite_library.json")?;
    if let Some(state) = read_json(&path)? {
        return Ok(state);
    }
    let ids = match oversized_legacy_ids(root, "favorites.json")? {
        Some(ids) => ids,
        None => favorite_set(root)?,
    };
    let cards = load_cards(root, "favorites")?
        .into_iter()
        .filter(|c| ids.contains(&card_identity(c)))
        .collect();
    Ok(LegacyFavorites { ids, cards })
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

/// Head-only generation ledger. The merge-base client stores media under flat
/// storage keys and rewrites downloads.json without `generation`. This ledger
/// remembers the last generation each key referenced so a cold open can restore
/// the index before the orphan sweep mistakes an immutable file for garbage.
/// It never becomes the read source: downloads.json stays authoritative for all
/// other fields, so existing writers and tests keep the same contract.
const GENERATION_LEDGER: &str = "offline-generation-ledger.json";

fn generation_ledger_path(root: &Path) -> Result<PathBuf> {
    let path = confined_path(root, GENERATION_LEDGER)?;
    if path.symlink_metadata().is_ok_and(|m| m.is_symlink()) {
        return Err(CoreError::Storage(
            "generation ledger path escaped root".into(),
        ));
    }
    Ok(path)
}

fn valid_ledger_generation(value: &str) -> bool {
    value.len() == 33
        && value.starts_with('g')
        && value.as_bytes()[1..]
            .iter()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(b))
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(untagged)]
enum GenerationEntry {
    Version(DownloadRecord),
    Legacy(String),
}
impl GenerationEntry {
    fn generation(&self) -> &str {
        match self {
            Self::Version(r) => &r.generation,
            Self::Legacy(g) => g,
        }
    }
}

fn read_generation_ledger(root: &Path) -> Result<BTreeMap<String, GenerationEntry>> {
    let entries: Option<BTreeMap<String, GenerationEntry>> =
        read_json(&generation_ledger_path(root)?)?;
    let Some(entries) = entries else {
        return Ok(BTreeMap::new());
    };
    if entries.len() > 200
        || entries
            .iter()
            .any(|(key, value)| key.is_empty() || !valid_ledger_generation(value.generation()))
    {
        return Err(CoreError::Storage("invalid generation ledger".into()));
    }
    Ok(entries)
}

fn write_generation_ledger(root: &Path, entries: &BTreeMap<String, GenerationEntry>) -> Result<()> {
    let path = generation_ledger_path(root)?;
    if entries.is_empty() {
        if path.exists() {
            fs::remove_file(&path)?;
            File::open(path.parent().ok_or_else(|| {
                CoreError::Storage("generation ledger parent unavailable".into())
            })?)?
            .sync_all()?;
        }
        return Ok(());
    }
    write_json(&path, entries)
}

/// Merge the generations published by head into the ledger. Called under the
/// same INDEX lock as the index publication, so the ledger can never describe
/// a generation the index does not reference. Entries absent from this batch
/// are preserved: a downgrade may rewrite downloads.json but not this ledger.
pub(crate) fn remember_generations(root: &Path, records: &[DownloadRecord]) -> Result<()> {
    let mut entries = read_generation_ledger(root)?;
    for record in records {
        if valid_ledger_generation(&record.generation) {
            if let Some(key) = download_storage_name(record) {
                entries.insert(key.to_owned(), GenerationEntry::Version(record.clone()));
            }
        }
    }
    if entries.len() > 200 {
        let live: BTreeSet<_> = records.iter().filter_map(download_storage_name).collect();
        let mut spare =
            200usize.saturating_sub(entries.keys().filter(|k| live.contains(k.as_str())).count());
        entries.retain(|key, _| {
            live.contains(key.as_str()) || {
                let keep = spare > 0;
                spare = spare.saturating_sub(1);
                keep
            }
        });
    }
    write_generation_ledger(root, &entries)
}

/// Restore generation fields a downgraded client stripped from downloads.json.
/// Returns true only when bytes changed so callers avoid a redundant write on
/// a healthy store.
pub(crate) fn restore_generations(root: &Path, records: &mut [DownloadRecord]) -> Result<bool> {
    settle_generation_commit(root)?;
    let ledger = read_generation_ledger(root)?;
    if ledger.is_empty() {
        return Ok(false);
    }
    let mut changed = false;
    for record in records.iter_mut() {
        if !record.generation.is_empty() {
            continue;
        }
        if let Some(key) = download_storage_name(record) {
            if let Some(generation) = ledger.get(key) {
                if let GenerationEntry::Version(head) = generation {
                    let mut candidate = record.clone();
                    candidate.generation = head.generation.clone();
                    if &candidate != head {
                        continue;
                    }
                }
                // A flat file can be a redownload even with identical index metadata.
                if crate::download::media_path(root, key)?.try_exists()? {
                    continue;
                }
                record.generation = generation.generation().to_owned();
                changed = true;
            }
        }
    }
    Ok(changed)
}

pub(crate) fn read_downloads(root: &Path) -> Result<Vec<DownloadRecord>> {
    Ok(
        read_json::<Vec<DownloadRecord>>(&confined_path(root, "downloads.json")?)?
            .unwrap_or_default(),
    )
}

pub fn save_downloads(root: &Path, records: &[DownloadRecord]) -> Result<()> {
    write_json(&confined_path(root, "downloads.json")?, records)
}

// Media is complete and the download permit is still held. Only a failed
// *staging* operation is repeatable: once rename is attempted, return its
// outcome without replaying even if a later directory sync was interrupted.
pub(crate) fn publish_download_index(root: &Path, records: &[DownloadRecord]) -> Result<()> {
    settle_generation_commit(root)?;
    let pending = confined_path(root, ".")?.join("offline-generation-commit.json");
    write_json(&pending, records)?;
    let path = confined_path(root, "downloads.json")?;
    stage_index_with_retry(
        &path,
        |f| encode_bounded(f, records, true),
        |parent| File::open(parent)?.sync_all(),
    )?;
    settle_generation_commit(root)
}

fn settle_generation_commit(root: &Path) -> Result<()> {
    let pending = confined_path(root, ".")?.join("offline-generation-commit.json");
    if let Some(planned) = read_json::<Vec<DownloadRecord>>(&pending)? {
        let current = read_downloads(root)?;
        if current == planned {
            remember_generations(root, &current)?;
        }
        fs::remove_file(&pending)?;
        File::open(root)?.sync_all()?;
    }
    Ok(())
}

fn stage_index_with_retry(
    path: &Path,
    mut write: impl FnMut(&mut File) -> io::Result<()>,
    sync: impl FnOnce(&Path) -> io::Result<()>,
) -> io::Result<()> {
    let (parent, temp) = match stage_atomic(path, &mut write) {
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::Interrupted | io::ErrorKind::WouldBlock
            ) =>
        {
            stage_atomic(path, write)?
        }
        other => other?,
    };
    publish_staged(path, parent, temp, sync)
}

/// Offline library records. Each entry is re-verified on load so a record
/// whose media file was removed or truncated never reaches the UI as playable.
pub fn load_downloads(root: &Path) -> Result<Vec<DownloadRecord>> {
    crate::offline::list(root)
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
    let mut records = read_downloads(root)?;
    apply_download_upsert(&mut records, record)?;
    save_downloads(root, &records)?;
    Ok(records)
}

/// Plan the publication without touching disk, so the caller can durably
/// record any legacy storage paths the new index would stop referencing.
pub(crate) fn apply_download_upsert(
    records: &mut Vec<DownloadRecord>,
    record: DownloadRecord,
) -> Result<()> {
    let key = download_storage_name(&record)
        .ok_or_else(|| CoreError::Storage("invalid download storage key".into()))?;
    records.retain(|r| download_storage_name(r) != Some(key));
    records.push(record);
    if records.len() > 200 {
        let excess = records.len() - 200;
        records.drain(..excess);
    }
    Ok(())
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
    fn generation_ledger_restores_a_generation_a_downgrade_stripped() {
        let root = std::env::temp_dir().join(format!("generation-ledger-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        let generation = format!("g{}", "a".repeat(32));
        let record = DownloadRecord {
            generation: generation.clone(),
            storage_key: format!("dl_{}", "b".repeat(48)),
            total: 1,
            ..Default::default()
        };
        publish_download_index(&root, std::slice::from_ref(&record)).unwrap();

        // Simulate an older client rewriting the shared index without the
        // head-only generation field.
        let mut downgraded = record.clone();
        downgraded.generation.clear();
        save_downloads(&root, std::slice::from_ref(&downgraded)).unwrap();

        let mut records = read_downloads(&root).unwrap();
        assert_eq!(records[0].generation, "");
        assert!(restore_generations(&root, &mut records).unwrap());
        assert_eq!(records[0].generation, generation);

        // A healthy head index leaves the ledger untouched.
        let mut healthy = read_downloads(&root).unwrap();
        healthy[0].generation = generation.clone();
        save_downloads(&root, &healthy).unwrap();
        assert!(!restore_generations(&root, &mut healthy).unwrap());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn interrupted_ledger_commit_follows_index_and_keeps_downgrade_redownload_flat() {
        let root = std::env::temp_dir().join(format!("ledger-interrupt-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let old = DownloadRecord {
            generation: format!("g{}", "a".repeat(32)),
            storage_key: format!("dl_{}", "b".repeat(48)),
            total: 2,
            ..Default::default()
        };
        publish_download_index(&root, std::slice::from_ref(&old)).unwrap();
        let new = DownloadRecord {
            generation: format!("g{}", "c".repeat(32)),
            created_at: 3,
            ..old.clone()
        };
        for committed in [false, true] {
            write_json(
                &root.join("offline-generation-commit.json"),
                std::slice::from_ref(&new),
            )
            .unwrap();
            let head = if committed { &new } else { &old };
            save_downloads(&root, std::slice::from_ref(head)).unwrap();
            settle_generation_commit(&root).unwrap();
            let mut stripped = head.clone();
            stripped.generation.clear();
            assert!(restore_generations(&root, std::slice::from_mut(&mut stripped)).unwrap());
            assert_eq!(&stripped, head);
        }
        let mut flat = DownloadRecord {
            generation: String::new(),
            created_at: 4,
            ..new
        };
        fs::write(
            crate::download::media_path(&root, &flat.storage_key).unwrap(),
            b"v3",
        )
        .unwrap();
        assert!(!restore_generations(&root, std::slice::from_mut(&mut flat)).unwrap());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn generation_ledger_rejects_invalid_entries() {
        let root =
            std::env::temp_dir().join(format!("generation-ledger-invalid-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        let path = generation_ledger_path(&root).unwrap();
        fs::write(&path, b"{\"k\":\"../escape\"}").unwrap();
        assert!(read_generation_ledger(&root).is_err());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn media_index_only_repeats_transient_staging_before_rename() {
        use std::io::ErrorKind;
        for case in ["short", "persistent", "full", "after"] {
            let root = std::env::temp_dir().join(format!("p3-stage-{case}-{}", std::process::id()));
            fs::create_dir(&root).unwrap();
            let path = root.join("downloads.json");
            fs::write(&path, b"old").unwrap();
            let mut attempts = 0;
            let mut syncs = 0;
            let result = stage_index_with_retry(
                &path,
                |f| {
                    attempts += 1;
                    assert_eq!(fs::read(&path)?, b"old");
                    if case == "full" {
                        return Err(io::Error::from_raw_os_error(28));
                    }
                    if case == "persistent" || (case == "short" && attempts == 1) {
                        f.write_all(b"incomplete-temp")?;
                        return Err(ErrorKind::WouldBlock.into());
                    }
                    f.write_all(b"new")
                },
                |_| {
                    syncs += 1;
                    if case == "after" {
                        return Err(ErrorKind::Interrupted.into());
                    }
                    Ok(())
                },
            );
            assert_eq!(result.is_ok(), case == "short");
            assert_eq!(
                attempts,
                if matches!(case, "persistent" | "short") {
                    2
                } else {
                    1
                }
            );
            let published = matches!(case, "short" | "after");
            assert_eq!(syncs, usize::from(published));
            assert_eq!(
                fs::read(&path).unwrap(),
                if published { b"new" } else { b"old" }
            );
            assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
            fs::remove_dir_all(root).unwrap();
        }
    }
    #[test]
    fn directory_sync_failure_reports_error_without_reverting_publication() {
        let root = std::env::temp_dir().join(format!("sync-after-publish-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.join("state.json");
        fs::write(&path, b"old").unwrap();
        let error = publish_with_directory_sync(
            &path,
            |file| file.write_all(b"new"),
            |parent| {
                assert_eq!(parent, root);
                assert_eq!(fs::read(&path).unwrap(), b"new");
                Err(io::Error::other("injected directory sync failure"))
            },
        )
        .unwrap_err();
        assert_eq!(error.to_string(), "injected directory sync failure");
        assert_eq!(fs::read(&path).unwrap(), b"new");
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn simultaneous_watched_writers_preserve_distinct_updates() {
        let root = std::env::temp_dir().join(format!("watched-race-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        marks::access(
            &root,
            marks::Kind::Watched,
            marks::Change::Read { legacy: None },
        )
        .unwrap();
        let start = std::sync::Barrier::new(12);
        std::thread::scope(|scope| {
            for i in 0..12 {
                let (root, start) = (&root, &start);
                scope.spawn(move || {
                    start.wait();
                    marks::access(
                        root,
                        marks::Kind::Watched,
                        marks::Change::Set {
                            key: format!("u:item-{i}"),
                            value: "1".into(),
                        },
                    )
                    .unwrap();
                });
            }
        });
        assert_eq!(
            marks::access(
                &root,
                marks::Kind::Watched,
                marks::Change::Read { legacy: None }
            )
            .unwrap()
            .unwrap()
            .active
            .into_keys()
            .collect::<BTreeSet<_>>(),
            (0..12).map(|i| format!("u:item-{i}")).collect()
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_favorites_keep_scoped_membership_on_first_new_write() {
        let root = std::env::temp_dir().join(format!("favorite-import-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let a = Card {
            source_id: "a".into(),
            id: "1".into(),
            ..Default::default()
        };
        let b = Card {
            source_id: "b".into(),
            ..a.clone()
        };
        let unbound = Card {
            source_id: String::new(),
            ..a.clone()
        };
        let ids = BTreeSet::from(["v1:1:a:1".to_string(), "1".to_string()]);
        save_cards(&root, "favorites", &[a.clone(), b.clone(), unbound.clone()]).unwrap();
        write_json(&confined_path(&root, "favorites.json").unwrap(), &ids).unwrap();
        assert_eq!(
            legacy_favorites(&root).unwrap().cards,
            vec![a.clone(), unbound.clone()]
        );
        set_favorite(&root, b.clone(), true).unwrap();
        let stored = favorites(&root).unwrap();
        assert_eq!(stored.cards, vec![unbound, b]);
        assert_eq!(stored.unresolved["v1:1:a:1"], vec![a]);
        assert_eq!(stored.ids.len() + stored.unresolved.len(), 3);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn explicit_missing_favorite_removal_frees_one_slot_and_survives_reopen() {
        let root = std::env::temp_dir().join(format!("missing-favorite-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let ids: BTreeSet<_> = (0..200).map(|i| format!("v1:4:site:{i}")).collect();
        write_json(&confined_path(&root, "favorites.json").unwrap(), &ids).unwrap();
        let card = Card {
            id: "new".into(),
            ..Default::default()
        };
        assert!(set_favorite(&root, card.clone(), true).is_err());
        let removed = "v1:4:site:27";
        favorites_v2::resolve(&root, removed, favorites_v2::Action::RemoveLegacy).unwrap();
        let state = favorites(&root).unwrap();
        assert!(state.cards.is_empty() && state.ids.is_empty());
        assert_eq!(
            state.unresolved.keys().cloned().collect::<BTreeSet<_>>(),
            ids.into_iter().filter(|id| id != removed).collect()
        );
        let saved = set_favorite(&root, card, true).unwrap();
        assert_eq!(saved.ids.len() + saved.unresolved.len(), 200);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn favorite_publication_is_idempotent_and_source_scoped() {
        let root = std::env::temp_dir().join(format!("favorite-tx-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let a = Card {
            source_id: "site-a".into(),
            id: "1".into(),
            ..Default::default()
        };
        let b = Card {
            source_id: "site-b".into(),
            ..a.clone()
        };
        set_favorite(&root, a.clone(), true).unwrap();
        set_favorite(&root, a.clone(), true).unwrap();
        assert_eq!(set_favorite(&root, b.clone(), true).unwrap().ids.len(), 2);
        set_favorite(&root, a, false).unwrap();
        let state = favorites(&root).unwrap();
        assert_eq!(state.cards, vec![b.clone()]);
        assert!(state.ids.contains("s:6:site-b:1"));
        fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn read_json_only_treats_not_found_as_missing() {
        use std::os::unix::fs::symlink;
        let root = std::env::temp_dir().join(format!("sc-read-json-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        assert!(read_json::<serde_json::Value>(&root.join("missing"))
            .unwrap()
            .is_none());
        symlink("loop", root.join("loop")).unwrap();
        assert!(read_json::<serde_json::Value>(&root.join("loop")).is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn local_json_size_budget_preserves_existing_publication() {
        let root = std::env::temp_dir().join(format!("sc-json-budget-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.join("settings.json");
        let at_limit = "x".repeat(LOCAL_JSON_BYTES as usize - 2);
        write_json(&path, &at_limit).unwrap();
        assert_eq!(fs::metadata(&path).unwrap().len(), LOCAL_JSON_BYTES);
        assert!(write_json(&path, &(at_limit.clone() + "x")).is_err());
        let loaded: String = read_json(&path).unwrap().unwrap();
        assert_eq!(loaded, at_limit);
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);

        let file = OpenOptions::new().write(true).open(&path).unwrap();
        file.set_len(LOCAL_JSON_BYTES + 1).unwrap();
        assert!(matches!(
            read_json::<String>(&path),
            Err(CoreError::Storage(_))
        ));
        assert_eq!(file.metadata().unwrap().len(), LOCAL_JSON_BYTES + 1);
        drop(file);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_oversized_id_sets_have_explicit_recovery_without_mutating_originals() {
        let root = std::env::temp_dir().join(format!("sc-legacy-recovery-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let mut ids = Vec::new();
        let long = "x".repeat(256);
        for index in 0..33_000 {
            ids.push(format!("{long}{index:05}"));
        }
        let encoded = serde_json::to_string(&ids).unwrap();
        assert!(encoded.len() as u64 > LOCAL_JSON_BYTES);
        for name in ["watched.json", "favorites.json"] {
            let path = confined_path(&root, name).unwrap();
            fs::write(&path, encoded.as_bytes()).unwrap();
        }
        let before = fs::read(confined_path(&root, "watched.json").unwrap()).unwrap();

        assert!(
            read_json::<BTreeSet<String>>(&confined_path(&root, "watched.json").unwrap()).is_err()
        );
        assert!(
            read_json::<BTreeSet<String>>(&confined_path(&root, "favorites.json").unwrap())
                .is_err()
        );
        let watched = recover_legacy_watched(&root).unwrap();
        let favorites = recover_legacy_favorites(&root).unwrap();
        assert_eq!(watched.len(), 33_000);
        assert_eq!(favorites.len(), 33_000);
        assert!(watched.contains(&format!("{long}32999")));
        assert_eq!(
            fs::read(confined_path(&root, "watched.json").unwrap()).unwrap(),
            before
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_recovery_rejects_truncated_tail_and_invalid_ids() {
        let root =
            std::env::temp_dir().join(format!("sc-legacy-recovery-tail-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = confined_path(&root, "watched.json").unwrap();
        // A truncated final string must be an explicit error, never a partial
        // recovered ID.
        fs::write(&path, format!("[\"a\",\"b\",\"").as_bytes()).unwrap();
        assert!(recover_legacy_watched(&root).is_err());
        fs::write(&path, b"[\"a\",3]").unwrap();
        assert!(recover_legacy_watched(&root).is_err());
        fs::write(&path, b"[]").unwrap();
        assert!(recover_legacy_watched(&root).is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn bounded_read_rejects_fifo_without_waiting_for_a_writer() {
        use std::os::unix::ffi::OsStrExt;
        let root = std::env::temp_dir().join(format!("sc-json-fifo-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.join("settings.json");
        let name = std::ffi::CString::new(path.as_os_str().as_bytes()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(name.as_ptr(), 0o600) }, 0);
        assert!(matches!(
            read_json::<String>(&path),
            Err(CoreError::Storage(_))
        ));
        fs::remove_dir_all(root).unwrap();
    }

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
        assert!(s.relay_https_only);

        // Even an empty object falls back entirely to defaults.
        let empty: Settings = serde_json::from_str("{}").expect("empty settings must parse");
        assert_eq!(empty, Settings::default());
    }

    #[test]
    fn strict_relay_survives_restart_without_rewriting_the_legacy_endpoint() {
        let root = std::env::temp_dir().join(format!("sc-strict-relay-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let configured = Settings {
            bridge_url: "http://127.0.0.1:8787/fetch".into(),
            connection_mode: "auto".into(),
            relay_https_only: true,
            ..Settings::default()
        };
        save_settings(&root, &configured).unwrap();
        let restarted = load_settings(&root).unwrap();
        assert_eq!(restarted, configured);
        assert!(matches!(
            crate::bridge::validate_bridge_policy(
                &restarted.bridge_url,
                restarted.relay_https_only
            ),
            Err(CoreError::RelayHttpsRequired)
        ));
        fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn old_false_needs_confirmation_but_confirmed_opt_out_survives_restart() {
        let root = std::env::temp_dir().join(format!("sc-relay-optout-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        fs::write(root.join("settings.json"), r#"{"relay_https_only":false,"bridge_url":"http://127.0.0.1:8787/fetch","connection_mode":"relay"}"#).unwrap();
        let mut configured = load_settings(&root).unwrap();
        assert!(configured.relay_https_only);
        assert_eq!(configured.connection_mode, "relay");
        assert_eq!(configured.bridge_url, "http://127.0.0.1:8787/fetch");
        configured.relay_https_only = false;
        save_settings(&root, &configured).unwrap();
        assert_eq!(load_settings(&root).unwrap(), configured);
        fs::remove_dir_all(root).unwrap();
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

    #[cfg(unix)]
    #[test]
    fn ordinary_registry_access_rejects_final_symlinks_without_touching_backups() {
        use std::os::unix::fs::symlink;
        let root = std::env::temp_dir().join(format!("sc-registry-link-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let backup = root.join("source-registry-recovery-backup.json");
        let original = br#"{"version":1,"plugins":[]}"#;
        fs::write(&backup, original).unwrap();
        symlink(
            "source-registry-recovery-backup.json",
            root.join(SOURCE_REGISTRY),
        )
        .unwrap();
        assert!(load_plugins(&root).is_err());
        assert!(save_plugins(&root, &[]).is_err());
        assert_eq!(fs::read(&backup).unwrap(), original);
        assert!(fs::symlink_metadata(root.join(SOURCE_REGISTRY))
            .unwrap()
            .file_type()
            .is_symlink());

        fs::remove_file(root.join(SOURCE_REGISTRY)).unwrap();
        symlink("missing.json", root.join(SOURCE_REGISTRY)).unwrap();
        assert!(load_plugins(&root).is_err());
        assert!(save_plugins(&root, &[]).is_err());
        assert!(!root.join("missing.json").exists());

        fs::remove_file(root.join(SOURCE_REGISTRY)).unwrap();
        fs::write(&backup, b"[]").unwrap();
        symlink(
            "source-registry-recovery-backup.json",
            root.join("plugins.json"),
        )
        .unwrap();
        assert!(load_plugins(&root).is_err());
        assert!(save_plugins(&root, &[]).is_err());
        assert_eq!(fs::read(&backup).unwrap(), b"[]");
        fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn registry_and_legacy_migration_reject_fifos() {
        use std::os::unix::ffi::OsStrExt;
        let root = std::env::temp_dir().join(format!("sc-registry-fifo-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let legacy = root.join("plugins.json");
        fs::write(&legacy, b"[]").unwrap();
        let path = root.join(SOURCE_REGISTRY);
        let name = std::ffi::CString::new(path.as_os_str().as_bytes()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(name.as_ptr(), 0o600) }, 0);
        assert!(matches!(load_plugins(&root), Err(CoreError::Storage(_))));

        fs::remove_file(&legacy).unwrap();
        fs::rename(&path, &legacy).unwrap();
        assert!(matches!(load_plugins(&root), Err(CoreError::Storage(_))));

        fs::remove_file(&legacy).unwrap();
        fs::write(&legacy, b"[]").unwrap();
        assert!(load_plugins(&root).unwrap().is_empty());
        assert!(path.is_file());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn registry_rejects_tampered_plugins_on_write_and_on_load() {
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
        assert!(save_plugins(&root, std::slice::from_ref(&plugin)).is_err());
        write_json(
            &root.join(SOURCE_REGISTRY),
            &SourceRegistry {
                version: 1,
                plugins: vec![plugin],
            },
        )
        .unwrap();
        assert!(
            load_plugins(&root).is_err(),
            "tampered plugin must not authorize requests"
        );
        let original = fs::read(root.join(SOURCE_REGISTRY)).unwrap();
        assert!(save_plugins(&root, &[]).is_err());
        assert_eq!(fs::read(root.join(SOURCE_REGISTRY)).unwrap(), original);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn ordinary_save_preserves_malformed_and_unknown_registry_for_recovery() {
        let root =
            std::env::temp_dir().join(format!("sc-registry-ordinary-save-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let path = root.join(SOURCE_REGISTRY);
        for raw in [b"{".as_slice(), br#"{"version":2,"plugins":[]}"#.as_slice()] {
            fs::write(&path, raw).unwrap();
            assert!(save_plugins(&root, &[]).is_err());
            assert_eq!(fs::read(&path).unwrap(), raw);
        }
        fs::remove_file(&path).unwrap();
        save_plugins(&root, &[]).unwrap();
        assert!(load_plugins(&root).unwrap().is_empty());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn ordinary_save_cannot_hide_an_unmigrated_legacy_library() {
        let root =
            std::env::temp_dir().join(format!("sc-registry-legacy-save-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let legacy = root.join("plugins.json");
        let broken = b"{broken";
        fs::write(&legacy, broken).unwrap();
        assert!(load_plugins(&root).is_err());
        assert!(save_plugins(&root, &[]).is_err());
        assert!(!root.join(SOURCE_REGISTRY).exists());
        assert_eq!(fs::read(&legacy).unwrap(), broken);

        // A valid legacy library is migrated by load before normal saves.
        fs::write(&legacy, b"[]").unwrap();
        assert!(save_plugins(&root, &[]).is_err());
        assert!(load_plugins(&root).unwrap().is_empty());
        save_plugins(&root, &[]).unwrap();
        assert_eq!(fs::read(&legacy).unwrap(), b"[]");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn legacy_install_is_retained_without_consent_and_never_overrides_registry() {
        let root =
            std::env::temp_dir().join(format!("sc-registry-migration-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let mut plugin = crate::plugin::import_manifest(include_bytes!(
            "../../examples/plugins/title-sort.json"
        ))
        .unwrap();
        plugin.enabled = true;
        plugin.domain_confirmed = true;
        write_json(&root.join("plugins.json"), &[plugin.clone()]).unwrap();
        fs::write(
            root.join("settings.json"),
            r#"{"theme_mode":"dark","confirmed_domains":["example.invalid"]}"#,
        )
        .unwrap();
        // A legacy pretty-printed array can exceed the new on-disk byte limit
        // while the migrated registry still fits. Leave the legacy file intact.
        let legacy_path = root.join("plugins.json");
        OpenOptions::new()
            .append(true)
            .open(&legacy_path)
            .unwrap()
            .write_all(&vec![b' '; REGISTRY_BYTES as usize])
            .unwrap();
        let original_len = fs::metadata(&legacy_path).unwrap().len();
        assert!(original_len > REGISTRY_BYTES);
        let migrated = load_plugins(&root).unwrap();
        assert_eq!(fs::metadata(&legacy_path).unwrap().len(), original_len);
        assert_eq!(migrated[0].checksum, plugin.checksum);
        assert!(!migrated[0].domain_confirmed && !migrated[0].enabled);
        assert_eq!(load_settings(&root).unwrap().theme_mode, "dark");

        save_plugins(&root, std::slice::from_ref(&plugin)).unwrap();
        assert_eq!(load_plugins(&root).unwrap(), vec![plugin.clone()]);
        save_plugins(&root, &[]).unwrap();
        assert!(load_plugins(&root).unwrap().is_empty());
        fs::write(root.join(SOURCE_REGISTRY), r#"{"version":2,"plugins":[]}"#).unwrap();
        assert!(load_plugins(&root).is_err());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn old_registry_at_capacity_can_persist_installation_ids() {
        let root = std::env::temp_dir().join(format!("registry-id-cap-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let base = crate::plugin::import_manifest(include_bytes!(
            "../../examples/plugins/title-sort.json"
        ))
        .unwrap();
        let mut plugins = Vec::new();
        let mut size = br#"{"version":1,"plugins":[]}"#.len();
        loop {
            let mut plugin = base.clone();
            plugin.manifest.id = format!("legacy.row{}", plugins.len());
            plugin.checksum =
                crate::plugin::checksum(&serde_json::to_vec(&plugin.manifest).unwrap());
            size += serde_json::to_vec(&plugin).unwrap().len() + usize::from(!plugins.is_empty());
            if size > 8 * 1024 * 1024 {
                break;
            }
            plugins.push(plugin);
        }
        save_plugins(&root, &plugins).unwrap();
        let mut identified = load_plugins(&root).unwrap();
        for (i, p) in identified.iter_mut().enumerate() {
            p.installation_id = format!("00000000-0000-4000-8000-{i:012x}");
        }
        save_plugins(&root, &identified).unwrap();
        assert!(fs::metadata(root.join(SOURCE_REGISTRY)).unwrap().len() > 8 * 1024 * 1024);
        assert_eq!(load_plugins(&root).unwrap(), identified);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn duplicate_legacy_source_ids_fail_without_publishing_or_changing_the_legacy_file() {
        let root =
            std::env::temp_dir().join(format!("sc-registry-duplicates-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let plugin = crate::plugin::import_manifest(include_bytes!(
            "../../examples/plugins/title-sort.json"
        ))
        .unwrap();
        let mut distinct = plugin.clone();
        distinct.manifest.version = "2.0.0".into();
        distinct.checksum =
            crate::plugin::checksum(&serde_json::to_vec(&distinct.manifest).unwrap());
        let legacy = root.join("plugins.json");
        let raw = serde_json::to_vec(&[plugin, distinct]).unwrap();
        fs::write(&legacy, &raw).unwrap();

        let err = load_plugins(&root).unwrap_err();
        assert!(err.to_string().contains("duplicate legacy source id"));
        assert_eq!(fs::read(&legacy).unwrap(), raw);
        assert!(!root.join(SOURCE_REGISTRY).exists());
        assert!(load_plugins(&root).is_err());
        assert_eq!(fs::read(&legacy).unwrap(), raw);
        assert!(!root.join(SOURCE_REGISTRY).exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn download_records_only_load_when_media_file_exists() {
        let root = std::env::temp_dir().join(format!("sc-dl-{}", std::process::id()));
        let _ = fs::create_dir_all(&root);
        let good = DownloadRecord {
            generation: String::new(),
            source_id: String::new(),
            title: "video one".into(),
            storage_key: String::new(),
            quality: 720,
            total: 11,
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
