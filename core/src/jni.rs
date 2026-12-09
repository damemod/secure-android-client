//! JNI bridge. Media range bodies cross as JVM byte arrays; other application
//! values use JSON, strings or an Android file descriptor. Revocation signals
//! are borrowed for the synchronous call; native code retains no reference.

use crate::download::DownloadAccess;
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jstring, JNI_FALSE};
use jni::JNIEnv;

/// Extract the bounded, host-free transport tag embedded by `safe_get_error`
/// (e.g. "document GET failed: transport:dns"). Never returns URL fragments,
/// addresses or server text. Returns None for every other network message.
fn transport_code(message: &str) -> Option<String> {
    let tail = message.split_once("transport:")?.1;
    let tag = tail.split_whitespace().next().unwrap_or("");
    if tag.is_empty()
        || tag.len() > 32
        || !tag.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return None;
    }
    Some(format!("transport:{tag}"))
}

fn encode<T: serde::Serialize>(value: &crate::Result<T>) -> String {
    match value {
        Ok(v) => serde_json::json!({ "ok": true, "data": v }).to_string(),
        Err(crate::CoreError::ManifestImport(report)) => serde_json::json!(report).to_string(),
        Err(crate::CoreError::FullMediaResponseTooLarge) => serde_json::json!({
            "ok": false, "code": "media_range_required", "error": "full media response exceeded read cap"
        }).to_string(),
        Err(crate::CoreError::RegistryCapacity) => serde_json::json!({"ok":false,"code":"registry_capacity","error":"source registry exceeds size limit"}).to_string(),
        Err(crate::CoreError::DownloadStorageLimit) =>
            serde_json::json!({"ok": false, "code": "download_storage_limit", "error": "offline download storage limit reached"}).to_string(),
        Err(crate::CoreError::HtmlWorkLimit) =>
            serde_json::json!({"ok": false, "code": "html_work_limit", "error": "HTML work limit exceeded"}).to_string(),
        Err(crate::CoreError::RelayHttpsRequired) =>
            serde_json::json!({"ok": false, "code": "relay_https_required", "error": "relay requires HTTPS"}).to_string(),
        Err(crate::CoreError::Network(message)) => {
            let mut value = serde_json::json!({ "ok": false, "error": message });
            if let Some(code) = transport_code(message) {
                value["code"] = serde_json::Value::String(code);
            }
            value.to_string()
        }
        Err(e) => serde_json::json!({ "ok": false, "error": e.to_string() }).to_string(),
    }
}

/// Maximum decoded UTF-8 bytes in a JNI string argument.
const MAX_ARG_BYTES: usize = 16 * 1024 * 1024;

fn arg(env: &mut JNIEnv, value: JString) -> crate::Result<String> {
    let parse_error = |e| crate::CoreError::Parse(format!("jni string: {e}"));
    // Each UTF-16 code unit accounts for at least one decoded UTF-8 byte.
    // Checking this lower bound before GetStringUTFChars caps the temporary
    // modified UTF-8 copy at three bytes per code unit, plus its terminator.
    // Keep null on the existing error path.
    if !value.is_null() {
        let raw_env = env.get_raw();
        // SAFETY: env is live on this thread, and the JNI entry points declare
        // these arguments as java.lang.String. The null case is excluded.
        let units = unsafe {
            let length = (**raw_env)
                .GetStringLength
                .ok_or(jni::errors::Error::JNIEnvMethodNotFound("GetStringLength"))
                .map_err(parse_error)?;
            length(raw_env, value.as_raw())
        };
        if units as usize > MAX_ARG_BYTES {
            return Err(crate::CoreError::CapabilityDenied("input too large".into()));
        }
    }

    let s: String = env
        .get_string(&value)
        .map(Into::into)
        .map_err(parse_error)?;
    if s.len() > MAX_ARG_BYTES {
        return Err(crate::CoreError::CapabilityDenied("input too large".into()));
    }
    Ok(s)
}

/// Runs native work so a panic never unwinds across the FFI boundary (which
/// would abort the whole process). The panic payload is discarded and replaced
/// by a stable error string; no native detail reaches the caller.
fn guarded<F>(work: F) -> String
where
    F: FnOnce() -> String,
{
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(work)) {
        Ok(text) => text,
        Err(_) => serde_json::json!({ "ok": false, "error": "native error" }).to_string(),
    }
}

fn protected<T: serde::Serialize>(work: impl FnOnce() -> crate::Result<T>) -> String {
    guarded(|| encode(&work()))
}

fn reply<'local, T: serde::Serialize>(
    env: &mut JNIEnv<'local>,
    work: impl FnOnce(&mut JNIEnv<'local>) -> crate::Result<T>,
) -> jstring {
    let text = protected(|| work(env));
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        env.new_string(text)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }))
    .unwrap_or(std::ptr::null_mut())
}

fn json_arg<T: serde::de::DeserializeOwned>(env: &mut JNIEnv, value: JString) -> crate::Result<T> {
    let s = arg(env, value)?;
    serde_json::from_str(&s).map_err(crate::CoreError::Json)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_importPlugin(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    reply(&mut env, |env| {
        crate::plugin::diagnose_import(arg(env, raw)?.as_bytes()).map_err(Into::into)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseListing(
    mut env: JNIEnv,
    _class: JClass,
    html: JString,
    plugin: JString,
) -> jstring {
    reply(&mut env, |env| {
        let html = arg(env, html)?;
        let manifest: crate::model::PluginManifest = json_arg(env, plugin)?;
        crate::parse::parse_listing(&html, &manifest)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseHome(
    mut env: JNIEnv,
    _class: JClass,
    document: JString,
    plugin: JString,
) -> jstring {
    reply(&mut env, |env| {
        let document = arg(env, document)?;
        let manifest: crate::model::PluginManifest = json_arg(env, plugin)?;
        crate::parse::parse_home(&document, &manifest)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseDetail(
    mut env: JNIEnv,
    _class: JClass,
    html: JString,
    plugin: JString,
) -> jstring {
    reply(&mut env, |env| {
        let html = arg(env, html)?;
        let manifest: crate::model::PluginManifest = json_arg(env, plugin)?;
        crate::parse::parse_detail(&html, &manifest)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_validateRelayPolicy(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
    https_only: jboolean,
) -> jstring {
    reply(&mut env, |env| {
        arg(env, raw)
            .and_then(|s| crate::bridge::validate_bridge_policy(&s, https_only != JNI_FALSE))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_fetchDocumentWithPolicy<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass,
    url: JString,
    allowed: JString,
    mode: JString,
    relay: JString,
    https_only: jboolean,
    revoked: JObject<'local>,
    transport_revoked: JObject<'local>,
    remaining_ms: jni::sys::jlong,
) -> jstring {
    reply(&mut env, |env| {
        let url = arg(env, url)?;
        let allowed: Vec<String> = json_arg(env, allowed)?;
        let mode = arg(env, mode)?;
        let relay = arg(env, relay)?;
        check_signal_type(env, &revoked)?;
        check_signal_type(env, &transport_revoked)?;
        crate::net::fetch_document_receipt_with_budget(
            &url,
            &allowed,
            &mode,
            &relay,
            https_only != JNI_FALSE,
            std::time::Duration::from_millis(remaining_ms.clamp(0, 20_000) as u64),
            || {
                check_signal(env, &transport_revoked)?;
                check_signal(env, &revoked)
            },
        )
    })
}

struct JniDownloadAccess<'env, 'local> {
    env: &'env mut JNIEnv<'local>,
    revoked: JObject<'local>,
}

fn download_revoked() -> crate::CoreError {
    crate::CoreError::CapabilityDenied("download authorization revoked".into())
}

fn check_signal_type(env: &mut JNIEnv, revoked: &JObject) -> crate::Result<()> {
    if revoked.is_null()
        || !env
            .is_instance_of(revoked, "java/util/concurrent/atomic/AtomicBoolean")
            .map_err(|_| download_revoked())?
    {
        return Err(download_revoked());
    }
    Ok(())
}

fn check_signal(env: &mut JNIEnv, revoked: &JObject) -> crate::Result<()> {
    if env
        .call_method(revoked, "get", "()Z", &[])
        .and_then(|value| value.z())
        .map_err(|_| download_revoked())?
    {
        return Err(download_revoked());
    }
    Ok(())
}

impl<'env, 'local> JniDownloadAccess<'env, 'local> {
    fn new(env: &'env mut JNIEnv<'local>, revoked: JObject<'local>) -> crate::Result<Self> {
        check_signal_type(env, &revoked)?;
        Ok(Self { env, revoked })
    }
}

impl DownloadAccess for JniDownloadAccess<'_, '_> {
    fn check(&mut self) -> crate::Result<()> {
        check_signal(self.env, &self.revoked)
    }

    fn lock(&mut self) -> crate::Result<impl Drop + '_> {
        let guard = self
            .env
            .lock_obj(&self.revoked)
            .map_err(|_| download_revoked())?;
        self.check()?;
        Ok(guard)
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_resumeAuthorizedDownload<
    'local,
>(
    mut env: JNIEnv<'local>,
    _bridge: JObject,
    root: JString,
    record: JString,
    url: JString,
    allowed: JString,
    revoked: JObject<'local>,
) -> jstring {
    reply(&mut env, |env| {
        let root = arg(env, root)?;
        let mut record: crate::model::DownloadRecord = json_arg(env, record)?;
        let url = arg(env, url)?;
        let allowed: Vec<String> = json_arg(env, allowed)?;
        let key = crate::storage::download_storage_name(&record)
            .filter(|_| !record.storage_key.is_empty())
            .ok_or_else(|| crate::CoreError::Storage("invalid download storage key".into()))?
            .to_owned();
        let root = std::path::Path::new(&root);
        let mut access = JniDownloadAccess::new(env, revoked)?;
        let directory = {
            let _permit = access.lock()?;
            crate::offline::prepare(root)?
        };
        crate::download::resume_managed_download(
            &directory,
            &key,
            &url,
            &allowed,
            &mut access,
            |total| {
                record.total = total;
                crate::offline::publish(root, &directory, record)?;
                Ok(())
            },
        )
    })
}

/// Probe a media URL for its total length and content type without reading
/// the body. A Range 0-0 request is used because some origins reject HEAD.
/// The same allowlist/public-IP/no-redirect rules apply as to any fetch.
#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_authorizedMediaMeta<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass,
    url: JString,
    allowed: JString,
    revoked: JObject<'local>,
) -> jstring {
    #[derive(serde::Serialize)]
    struct Meta {
        length: u64,
        content_type: String,
    }
    reply(&mut env, |env| {
        let url = arg(env, url)?;
        let allowed: Vec<String> = json_arg(env, allowed)?;
        let mut access = JniDownloadAccess::new(env, revoked)?;
        let (length, content_type) =
            crate::net::authorized_media_meta(&url, &allowed, || access.check())?;
        Ok(Meta {
            length,
            content_type,
        })
    })
}

/// Convert one validated response to a JVM-owned byte array and a private carrier.
fn media_range_reply<'local>(
    env: &mut JNIEnv<'local>,
    result: crate::Result<crate::net::DownloadRange>,
) -> jni::errors::Result<JObject<'local>> {
    use jni::objects::JValue;
    // Keep the numeric values in sync with NativeBridge's private range carrier.
    const RANGE_OK: i32 = 0;
    const RANGE_FAILED: i32 = 1;
    const RANGE_REQUIRED: i32 = 2;
    // A callback might have left a JVM exception pending. Let it reach Java.
    if env.exception_check()? {
        return Err(jni::errors::Error::JavaException);
    }
    let (status, body, failure) = match result {
        Ok((status, bytes, _, _)) => {
            // The range reader guarantees at most RANGE_READ_CAP bytes, which fits jsize.
            (
                i32::from(status),
                env.byte_array_from_slice(&bytes)?.into(),
                RANGE_OK,
            )
        }
        Err(crate::CoreError::FullMediaResponseTooLarge) => (0, JObject::null(), RANGE_REQUIRED),
        Err(_) => (0, JObject::null(), RANGE_FAILED),
    };
    if env.exception_check()? {
        return Err(jni::errors::Error::JavaException);
    }
    env.new_object(
        "com/ygsandbox/secureclient/core/NativeBridge$NativeRangeReply",
        "(I[BI)V",
        &[
            JValue::Int(status),
            JValue::Object(&body),
            JValue::Int(failure),
        ],
    )
}

/// Read a remote HTTPS byte range. The core validates the host and permit,
/// and the binary reply owns its bytes independently of the JNI call.
#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_authorizedStreamRangeBinary<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    url: JString,
    allowed: JString,
    start: jni::sys::jlong,
    end: jni::sys::jlong,
    revoked: JObject<'local>,
) -> jni::sys::jobject {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let result = (|| {
            let url = arg(&mut env, url)?;
            let allowed: Vec<String> = json_arg(&mut env, allowed)?;
            if start < 0 || end < start {
                return Err(crate::CoreError::Network("invalid range".into()));
            }
            let mut access = JniDownloadAccess::new(&mut env, revoked)?;
            crate::net::authorized_stream_range(&url, &allowed, start as u64, end as u64, || {
                access.check()
            })
        })();
        media_range_reply(&mut env, result)
            .map(JObject::into_raw)
            .unwrap_or(std::ptr::null_mut())
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_fetchAuthorizedThumbnail<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass,
    root: JString,
    url: JString,
    allowed: JString,
    revoked: JObject<'local>,
) -> jstring {
    reply(&mut env, |env| {
        let root = arg(env, root)?;
        let url = arg(env, url)?;
        let allowed: Vec<String> = json_arg(env, allowed)?;
        let mut access = JniDownloadAccess::new(env, revoked)?;
        crate::image::fetch_authorized_thumbnail(
            std::path::Path::new(&root),
            &url,
            &allowed,
            &mut access,
        )
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_mediaPath(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    title: JString,
) -> jstring {
    reply(&mut env, |env| {
        let root = arg(env, root)?;
        let title = arg(env, title)?;
        let path = crate::download::media_path(std::path::Path::new(&root), &title)?;
        path.to_str()
            .map(|s| s.to_string())
            .ok_or_else(|| crate::CoreError::Storage("path not utf8".into()))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_clearThumbnails(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
) -> jstring {
    reply(&mut env, |env| {
        let root = arg(env, root)?;
        crate::image::clear_thumbnails(std::path::Path::new(&root))
    })
}

#[derive(serde::Deserialize)]
struct IdOnly {
    id: String,
}

#[derive(serde::Deserialize)]
struct CardStore {
    name: String,
    #[serde(default)]
    cards: Vec<crate::model::Card>,
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_storageOp(
    mut env: JNIEnv,
    _class: JClass,
    op: JString,
    root: JString,
    payload: JString,
) -> jstring {
    reply(&mut env, |env| {
        let op = arg(env, op)?;
        let root = std::path::PathBuf::from(arg(env, root)?);
        let payload = arg(env, payload)?;
        match op.as_str() {
            "loadSettings" => Ok(serde_json::to_value(crate::storage::load_settings(&root)?)?),
            "saveSettings" => {
                let s: crate::model::Settings = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::save_settings(
                    &root, &s,
                )?)?)
            }
            "loadPlugins" => Ok(serde_json::to_value(crate::storage::load_plugins(&root)?)?),
            "previewRegistryRecovery" => Ok(serde_json::to_value(
                crate::storage::recovery::inspect_registry(&root)?,
            )?),
            "restoreRegistrySelection" => {
                crate::storage::recovery::restore_registry(&root, serde_json::from_str(&payload)?)?;
                Ok(serde_json::Value::Null)
            }
            "savePlugins" => {
                let p: Vec<crate::model::InstalledPlugin> = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::save_plugins(
                    &root, &p,
                )?)?)
            }
            "localMarks" => {
                #[derive(serde::Deserialize)]
                struct Request {
                    kind: crate::storage::marks::Kind,
                    change: crate::storage::marks::Change,
                }
                let request: Request = serde_json::from_str(&payload)?;
                let marks = crate::storage::marks::access(&root, request.kind, request.change)?;
                Ok(serde_json::json!({"marks":marks}))
            }
            "favorites" => Ok(serde_json::to_value(crate::storage::favorites_v2::load(
                &root,
            )?)?),
            "resolveFavorite" => {
                #[derive(serde::Deserialize)]
                struct Choice {
                    key: String,
                    action: crate::storage::favorites_v2::Action,
                }
                let choice: Choice = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(
                    crate::storage::favorites_v2::resolve(&root, &choice.key, choice.action)?,
                )?)
            }
            "removeUnavailableFavorites" => {
                #[derive(serde::Deserialize)]
                #[serde(deny_unknown_fields)]
                struct Selection {
                    missing: Vec<String>,
                    unresolved: Vec<String>,
                }
                let selection: Selection = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(
                    crate::storage::favorites_v2::remove_unavailable(
                        &root,
                        &selection.missing,
                        &selection.unresolved,
                    )?,
                )?)
            }
            "previewFavoriteBulkRecovery" => {
                #[derive(serde::Deserialize)]
                #[serde(deny_unknown_fields)]
                struct Request {
                    scope: crate::storage::favorites_v2::RecoveryScope,
                }
                let request: Request = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(
                    crate::storage::favorites_v2::preview_bulk_recovery(&root, request.scope)?,
                )?)
            }
            "applyFavoriteBulkRecovery" => {
                #[derive(serde::Deserialize)]
                #[serde(deny_unknown_fields)]
                struct Request {
                    scope: crate::storage::favorites_v2::RecoveryScope,
                    snapshot: String,
                }
                let request: Request = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(
                    crate::storage::favorites_v2::apply_bulk_recovery(
                        &root,
                        request.scope,
                        &request.snapshot,
                    )?,
                )?)
            }
            "setFavorite" => {
                #[derive(serde::Deserialize)]
                struct Selection {
                    card: crate::model::Card,
                    wanted: bool,
                }
                let a: Selection = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::favorites_v2::set(
                    &root, a.card, a.wanted,
                )?)?)
            }
            "loadCards" => {
                let a: IdOnly = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::load_cards(
                    &root, &a.id,
                )?)?)
            }
            "saveCards" => {
                let a: CardStore = serde_json::from_str(&payload)?;
                crate::storage::save_cards(&root, &a.name, &a.cards)?;
                Ok(serde_json::Value::Null)
            }
            "verifyFile" => {
                let title = serde_json::from_str::<String>(&payload)?;
                Ok(serde_json::to_value(crate::download::verify_file(
                    &root, &title,
                )?)?)
            }
            "loadDownloads" => Ok(serde_json::to_value(crate::storage::load_downloads(
                &root,
            )?)?),
            "discardUnindexedStaging" => Ok(serde_json::to_value(
                crate::offline::discard_unindexed_staging(&root)?,
            )?),
            "removeDownload" => {
                let record = serde_json::from_str::<crate::model::DownloadRecord>(&payload)?;
                Ok(serde_json::to_value(crate::offline::remove_record(
                    &root, &record,
                )?)?)
            }
            other => Err(crate::CoreError::CapabilityDenied(format!(
                "unknown storage op: {other}"
            ))),
        }
    })
}

/// Duplicate an already verified read-only descriptor into Android's owning wrapper.
/// Rust retains and closes its original descriptor on every success and failure path.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_openDownloadDescriptor(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    record: JString,
) -> jni::sys::jobject {
    use std::os::fd::AsRawFd;
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let root = std::path::PathBuf::from(arg(&mut env, root).map_err(|_| ())?);
        let expected: crate::model::DownloadRecord = json_arg(&mut env, record).map_err(|_| ())?;
        let file = crate::offline::open_verified_record(&root, &expected).map_err(|_| ())?;
        let descriptor = env
            .call_static_method(
                "android/os/ParcelFileDescriptor",
                "fromFd",
                "(I)Landroid/os/ParcelFileDescriptor;",
                &[jni::objects::JValue::Int(file.as_raw_fd())],
            )
            .map_err(|_| ())?
            .l()
            .map_err(|_| ())?;
        if descriptor.is_null() {
            return Err(());
        }
        // fromFd duplicates the descriptor; dropping file closes only the original.
        Ok(descriptor.into_raw())
    }));
    match result {
        Ok(Ok(descriptor)) => descriptor,
        _ => {
            if !env.exception_check().unwrap_or(true) {
                let _ = env.throw_new("java/io/IOException", "offline media unavailable");
            }
            std::ptr::null_mut()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn import_diagnostic_envelope_matches_native_report() {
        let raw = br#"{"private-user-field":"private-user-value"}"#;
        let native = crate::plugin::diagnose_import(raw);
        let expected = serde_json::json!(native.as_ref().unwrap_err());
        let android = protected(|| native.map_err(Into::into));
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&android).unwrap(),
            expected
        );
        assert!(!android.contains("private-user"));
    }

    #[test]
    fn network_transport_errors_carry_a_bounded_code() {
        let message = "document GET failed: transport:dns".to_string();
        let raw = protected(|| Err::<(), _>(crate::CoreError::Network(message.clone())));
        let value: serde_json::Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["ok"], false);
        assert_eq!(value["code"], "transport:dns");
        assert_eq!(value["error"], message);
    }

    #[test]
    fn network_errors_without_transport_tag_have_no_code() {
        let raw = protected(|| {
            Err::<(), _>(crate::CoreError::Network(
                "document exceeds size limit".into(),
            ))
        });
        let value: serde_json::Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["ok"], false);
        assert!(value.get("code").is_none());
    }

    #[test]
    fn transport_code_rejects_unbounded_or_unsafe_tags() {
        assert_eq!(
            transport_code("GET failed: transport:io-timeout extra"),
            Some("transport:io-timeout".into())
        );
        // Only the first bounded, allow-listed token is forwarded.
        assert_eq!(
            transport_code("transport:bad tag"),
            Some("transport:bad".into())
        );
        // Over-long tags are rejected.
        assert_eq!(
            transport_code(&format!("transport:{}", "a".repeat(33))),
            None
        );
        assert_eq!(transport_code("transport:origin.invalid"), None);
        assert_eq!(transport_code("GET failed: https://origin.invalid/x"), None);
    }

    #[test]
    fn protected_work_preserves_success_errors_and_hides_panic_payloads() {
        let success = protected(|| Ok::<_, crate::CoreError>("data"));
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&success).unwrap(),
            serde_json::json!({"ok": true, "data": "data"})
        );

        let failure =
            protected(|| Err::<(), _>(crate::CoreError::CapabilityDenied("denied".into())));
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&failure).unwrap(),
            serde_json::json!({"ok": false, "error": "capability denied: denied"})
        );

        let panic = protected(|| -> crate::Result<()> { panic!("private panic payload") });
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&panic).unwrap(),
            serde_json::json!({"ok": false, "error": "native error"})
        );
        assert!(!panic.contains("private panic payload"));
    }
}
