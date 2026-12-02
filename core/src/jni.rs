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

fn arg(env: &JNIEnv, value: JString) -> crate::Result<String> {
    env.get_string(&value)
        .map(|s| s.into())
        .map_err(|e| crate::CoreError::Parse(format!("jni string: {e}")))
}

fn json_arg<T: serde::de::DeserializeOwned>(env: &JNIEnv, value: JString) -> crate::Result<T> {
    let s = arg(env, value)?;
    serde_json::from_str(&s).map_err(crate::CoreError::Json)
}

fn reply(env: &JNIEnv, value: String) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_importPlugin(
    env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let result = arg(&env, raw).and_then(|s| crate::plugin::import_manifest(s.as_bytes()));
    reply(&env, encode(&result))
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseListing(
    env: JNIEnv,
    _class: JClass,
    html: JString,
    plugin: JString,
) -> jstring {
    let result = (|| -> crate::Result<Vec<crate::model::Card>> {
        let html = arg(&env, html)?;
        let manifest: crate::model::PluginManifest = json_arg(&env, plugin)?;
        crate::parse::parse_listing(&html, &manifest)
    })();
    reply(&env, encode(&result))
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_parseDetail(
    env: JNIEnv,
    _class: JClass,
    html: JString,
    plugin: JString,
) -> jstring {
    let result = (|| -> crate::Result<crate::model::Detail> {
        let html = arg(&env, html)?;
        let manifest: crate::model::PluginManifest = json_arg(&env, plugin)?;
        crate::parse::parse_detail(&html, &manifest)
    })();
    reply(&env, encode(&result))
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_validateBridgeUrl(
    env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let result = arg(&env, raw).and_then(|s| crate::bridge::validate_bridge_url(&s));
    reply(&env, encode(&result))
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_fetchDocument(
    env: JNIEnv,
    _class: JClass,
    url: JString,
    allowed: JString,
) -> jstring {
    let result = (|| -> crate::Result<String> {
        let url = arg(&env, url)?;
        let allowed: Vec<String> = json_arg(&env, allowed)?;
        crate::net::fetch_text(&url, &allowed)
    })();
    reply(&env, encode(&result))
}

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_resumeDownload(
    env: JNIEnv,
    _class: JClass,
    root: JString,
    title: JString,
    url: JString,
    allowed: JString,
) -> jstring {
    let result = (|| -> crate::Result<u64> {
        let root = arg(&env, root)?;
        let title = arg(&env, title)?;
        let url = arg(&env, url)?;
        let allowed: Vec<String> = json_arg(&env, allowed)?;
        crate::download::resume_download(std::path::Path::new(&root), &title, &url, &allowed)
    })();
    reply(&env, encode(&result))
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

#[no_mangle]
pub extern "system" fn Java_com_ygsandbox_secureclient_core_NativeBridge_storageOp(
    env: JNIEnv,
    _class: JClass,
    op: JString,
    root: JString,
    payload: JString,
) -> jstring {
    let result = (|| -> crate::Result<serde_json::Value> {
        let op = arg(&env, op)?;
        let root = std::path::PathBuf::from(arg(&env, root)?);
        let payload = arg(&env, payload)?;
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
            "verifyFile" => {
                let title = serde_json::from_str::<String>(&payload)?;
                Ok(serde_json::to_value(crate::download::verify_file(
                    &root, &title,
                )?)?)
            }
            other => Err(crate::CoreError::CapabilityDenied(format!(
                "unknown storage op: {other}"
            ))),
        }
    })();
    reply(&env, encode(&result))
}
