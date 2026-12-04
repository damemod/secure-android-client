//! JNI bridge. Values cross the boundary as UTF-8 JSON strings; no Java object
//! is dereferenced beyond string conversion. A malformed call returns a JSON
//! error object instead of touching native memory out of bounds.

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

fn encode<T: serde::Serialize>(value: &crate::Result<T>) -> String {
    match value {
        Ok(v) => serde_json::json!({ "ok": true, "data": v }).to_string(),
        Err(e) => serde_json::json!({ "ok": false, "error": e.to_string() }).to_string(),
    }
}

/// Upper bound for every string crossing the JNI boundary. A single page of
/// HTML or a plugin manifest is well below this; anything larger is rejected
/// before it can drive unbounded native allocation or parsing work.
const MAX_ARG_BYTES: usize = 16 * 1024 * 1024;

fn arg(env: &mut JNIEnv, value: JString) -> crate::Result<String> {
    let s: String = env
        .get_string(&value)
        .map(|s| s.into())
        .map_err(|e| crate::CoreError::Parse(format!("jni string: {e}")))?;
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

fn reply<T: serde::Serialize>(env: &mut JNIEnv, value: crate::Result<T>) -> jstring {
    let text = guarded(|| encode(&value));
    env.new_string(text)
        .map(|s| s.into_raw())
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
    let result = arg(&mut env, raw).and_then(|s| crate::plugin::import_manifest(s.as_bytes()));
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseListing(
    mut env: JNIEnv,
    _class: JClass,
    html: JString,
    plugin: JString,
) -> jstring {
    let result = (|| -> crate::Result<Vec<crate::model::Card>> {
        let html = arg(&mut env, html)?;
        let manifest: crate::model::PluginManifest = json_arg(&mut env, plugin)?;
        crate::parse::parse_listing(&html, &manifest)
    })();
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseDetail(
    mut env: JNIEnv,
    _class: JClass,
    html: JString,
    plugin: JString,
) -> jstring {
    let result = (|| -> crate::Result<crate::model::Detail> {
        let html = arg(&mut env, html)?;
        let manifest: crate::model::PluginManifest = json_arg(&mut env, plugin)?;
        crate::parse::parse_detail(&html, &manifest)
    })();
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_validateBridgeUrl(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let result = arg(&mut env, raw).and_then(|s| crate::bridge::validate_bridge_url(&s));
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_fetchDocument(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    allowed: JString,
    mode: JString,
    relay: JString,
) -> jstring {
    let result = (|| -> crate::Result<String> {
        let url = arg(&mut env, url)?;
        let allowed: Vec<String> = json_arg(&mut env, allowed)?;
        let mode = arg(&mut env, mode)?;
        let relay = arg(&mut env, relay)?;
        crate::net::fetch_text_mode(&url, &allowed, &mode, &relay)
    })();
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_resumeDownload(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    title: JString,
    url: JString,
    allowed: JString,
) -> jstring {
    let result = (|| -> crate::Result<u64> {
        let root = arg(&mut env, root)?;
        let title = arg(&mut env, title)?;
        let url = arg(&mut env, url)?;
        let allowed: Vec<String> = json_arg(&mut env, allowed)?;
        crate::download::resume_download(std::path::Path::new(&root), &title, &url, &allowed)
    })();
    reply(&mut env, result)
}

/// Probe a media URL for its total length and content type without reading
/// the body. A Range 0-0 request is used because some origins reject HEAD.
/// The same allowlist/public-IP/no-redirect rules apply as to any fetch.
#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_mediaMeta(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    allowed: JString,
) -> jstring {
    #[derive(serde::Serialize)]
    struct Meta {
        length: u64,
        content_type: String,
    }
    let result = (|| -> crate::Result<Meta> {
        let url = arg(&mut env, url)?;
        let allowed: Vec<String> = json_arg(&mut env, allowed)?;
        crate::net::assert_allowlisted(&url, &allowed)?;
        let (length, content_type) = crate::net::media_meta(&url, &allowed)?;
        Ok(Meta {
            length,
            content_type,
        })
    })();
    reply(&mut env, result)
}

/// Fetch one byte range of an allowlisted media URL for the local streaming
/// proxy. ExoPlayer connects only to 127.0.0.1; the core performs the remote
/// fetch under the same host allowlist, public-IP pinning and no-redirect rules
/// as every other request. The response is returned as base64 plus the status
/// so the Kotlin proxy can replay 206/200/416 semantics to the player.
#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_streamRange(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    allowed: JString,
    start: jni::sys::jlong,
    end: jni::sys::jlong,
) -> jstring {
    #[derive(serde::Serialize)]
    struct RangeReply {
        status: u16,
        body: String,
        content_type: String,
        content_length: u64,
    }
    fn b64(bytes: &[u8]) -> String {
        use base64::Engine;
        base64::engine::general_purpose::STANDARD.encode(bytes)
    }
    let result = (|| -> crate::Result<RangeReply> {
        let url = arg(&mut env, url)?;
        let allowed: Vec<String> = json_arg(&mut env, allowed)?;
        if start < 0 || end < start {
            return Err(crate::CoreError::Network("invalid range".into()));
        }
        let (status, bytes, _total, _etag) =
            crate::net::fetch_range(&url, &allowed, start as u64, end as u64)?;
        Ok(RangeReply {
            status,
            body: b64(&bytes),
            content_type: "video/mp4".into(),
            content_length: bytes.len() as u64,
        })
    })();
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_fetchThumbnail(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    url: JString,
    allowed: JString,
) -> jstring {
    let result = (|| -> crate::Result<String> {
        let root = arg(&mut env, root)?;
        let url = arg(&mut env, url)?;
        let allowed: Vec<String> = json_arg(&mut env, allowed)?;
        crate::image::fetch_thumbnail(std::path::Path::new(&root), &url, &allowed)
    })();
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_mediaPath(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    title: JString,
) -> jstring {
    let result = (|| -> crate::Result<String> {
        let root = arg(&mut env, root)?;
        let title = arg(&mut env, title)?;
        let path = crate::download::media_path(std::path::Path::new(&root), &title)?;
        path.to_str()
            .map(|s| s.to_string())
            .ok_or_else(|| crate::CoreError::Storage("path not utf8".into()))
    })();
    reply(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_clearThumbnails(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
) -> jstring {
    let result = (|| -> crate::Result<()> {
        let root = arg(&mut env, root)?;
        crate::image::clear_thumbnails(std::path::Path::new(&root))
    })();
    reply(&mut env, result)
}

#[derive(serde::Deserialize)]
struct IdFlag {
    id: String,
    watched: bool,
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

#[derive(serde::Deserialize)]
struct UpsertDownload {
    title: String,
    #[serde(default)]
    quality: u32,
    #[serde(default)]
    total: u64,
    #[serde(default)]
    created_at: u64,
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_storageOp(
    mut env: JNIEnv,
    _class: JClass,
    op: JString,
    root: JString,
    payload: JString,
) -> jstring {
    let result = (|| -> crate::Result<serde_json::Value> {
        let op = arg(&mut env, op)?;
        let root = std::path::PathBuf::from(arg(&mut env, root)?);
        let payload = arg(&mut env, payload)?;
        match op.as_str() {
            "loadSettings" => Ok(serde_json::to_value(crate::storage::load_settings(&root)?)?),
            "saveSettings" => {
                let s: crate::model::Settings = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::save_settings(
                    &root, &s,
                )?)?)
            }
            "loadPlugins" => Ok(serde_json::to_value(crate::storage::load_plugins(&root)?)?),
            "savePlugins" => {
                let p: Vec<crate::model::InstalledPlugin> = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::save_plugins(
                    &root, &p,
                )?)?)
            }
            "watchedSet" => Ok(serde_json::to_value(crate::storage::watched_set(&root)?)?),
            "markWatched" => {
                let a: IdFlag = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::mark_watched(
                    &root, &a.id, a.watched,
                )?)?)
            }
            "favoriteSet" => Ok(serde_json::to_value(crate::storage::favorite_set(&root)?)?),
            "toggleFavorite" => {
                let a: IdOnly = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::toggle_favorite(
                    &root, &a.id,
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
            "upsertDownload" => {
                let a: UpsertDownload = serde_json::from_str(&payload)?;
                Ok(serde_json::to_value(crate::storage::upsert_download(
                    &root,
                    crate::model::DownloadRecord {
                        title: a.title,
                        quality: a.quality,
                        total: a.total,
                        created_at: a.created_at,
                    },
                )?)?)
            }
            "removeDownload" => {
                let title = serde_json::from_str::<String>(&payload)?;
                Ok(serde_json::to_value(crate::storage::remove_download(
                    &root, &title,
                )?)?)
            }
            other => Err(crate::CoreError::CapabilityDenied(format!(
                "unknown storage op: {other}"
            ))),
        }
    })();
    reply(&mut env, result)
}
