//! Offline translation of explicit local actions. Nothing installs the result.
use super::{
    clean_text, import_manifest, FilterField, FilterMode, SortField, SortOrder, MANIFEST_BYTES,
};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Intent {
    id: String,
    name: String,
    version: String,
    action: Action,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "lowercase")]
enum Action {
    Sort {
        by: SortField,
        order: SortOrder,
    },
    Filter {
        key: FilterField,
        mode: FilterMode,
        contains: String,
    },
}

pub fn compile_intent(raw: &[u8]) -> Result<Value, &'static str> {
    if raw.len() > MANIFEST_BYTES {
        return Err("input exceeds limit");
    }
    let intent: Intent = serde_json::from_slice(raw).map_err(|_| "invalid authoring intent")?;
    // The display name also supplies the feature label. Decline to silently
    // change a label or literal filter while translating the author's action.
    if clean_text(&intent.name, 40) != intent.name {
        return Err("invalid intent label");
    }
    let (point, config) = match intent.action {
        Action::Sort { by, order } => ("sort", json!({"by":by,"order":order})),
        Action::Filter {
            key,
            mode,
            contains,
        } => {
            if clean_text(&contains, 200) != contains {
                return Err("invalid filter text");
            }
            ("filter", json!({"key":key,"mode":mode,"contains":contains}))
        }
    };
    let manifest = json!({
        "schema":"1", "kind":"feature", "id":intent.id, "name":intent.name,
        "version":intent.version, "permissions":[],
        "feature":{"label":intent.name,"extension_point":point,"config":config}
    });
    import_manifest(&serde_json::to_vec(&manifest).expect("manifest JSON"))
        .map_err(|_| "generated manifest rejected by importer")?;
    Ok(manifest)
}
