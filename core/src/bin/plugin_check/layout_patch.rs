//! Expand edits against a local presentation manifest, never a host template.
use schemars::JsonSchema;
use secure_core::{
    model::{DetailLayoutNode as Node, DetailMetadataSlotPatch, PluginManifest},
    plugin::{import_manifest, MANIFEST_BYTES},
};
use serde::Deserialize;
use serde_json::{json, Value};

pub const BYTES: usize = 16 * 1024;
const MAX_OPS: usize = 12;

#[derive(Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
struct Draft {
    format: Format,
    #[schemars(length(min = 1, max = 12))]
    edits: Vec<Edit>,
}

#[derive(Deserialize, JsonSchema)]
#[serde(rename_all = "snake_case")]
enum Format {
    DetailLayoutPatch1,
}

#[derive(Deserialize, JsonSchema)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
enum Edit {
    Wrap {
        #[schemars(length(max = 7))]
        path: Vec<u8>,
        group: Group,
    },
    Insert {
        #[schemars(length(max = 7))]
        path: Vec<u8>,
        index: u8,
        child: Node,
    },
}

#[derive(Deserialize, JsonSchema)]
#[serde(rename_all = "snake_case")]
enum Group {
    Row,
    Column,
}

pub fn schema() -> Value {
    json!(schemars::schema_for!(Draft))
}

pub fn expand(manifest: &[u8], draft: &[u8]) -> Result<Vec<u8>, Value> {
    let err = |code, edit: Option<usize>| json!({"ok":false,"code":code,"edit":edit});
    if manifest.len() > MANIFEST_BYTES || draft.len() > BYTES {
        return Err(err("input_too_large", None));
    }
    let mut base = import_manifest(manifest)
        .map_err(|_| err("invalid_base", None))?
        .manifest;
    if target_layout(&mut base).is_none() {
        return Err(err("layout_required", None));
    }
    let Draft {
        format: Format::DetailLayoutPatch1,
        edits,
    } = serde_json::from_slice(draft).map_err(|_| err("invalid_patch", None))?;
    if !(1..=MAX_OPS).contains(&edits.len()) {
        return Err(err("edit_count", None));
    }
    let mut output = Vec::new();
    for (i, edit) in edits.into_iter().enumerate() {
        let invalid_target = || err("invalid_target", Some(i));
        let root = target_layout(&mut base).ok_or_else(invalid_target)?;
        match edit {
            Edit::Wrap { path, group } => {
                let node = locate(root, &path).ok_or_else(invalid_target)?;
                let children = vec![node.clone()];
                *node = match group {
                    Group::Row => Node::Row { children },
                    Group::Column => Node::Column { children },
                };
            }
            Edit::Insert { path, index, child } => {
                let node = locate(root, &path).ok_or_else(invalid_target)?;
                let (Node::Row { children } | Node::Column { children }) = node else {
                    return Err(invalid_target());
                };
                let index = usize::from(index);
                if index > children.len() {
                    return Err(invalid_target());
                }
                children.insert(index, child);
            }
        }
        output = serde_json::to_vec(&base).map_err(|_| err("invalid_result", Some(i)))?;
        // Include hidden branches in the same importer budgets enforced by Android.
        import_manifest(&output).map_err(|_| err("invalid_result", Some(i)))?;
    }
    Ok(output)
}

fn target_layout(manifest: &mut PluginManifest) -> Option<&mut Node> {
    let presentation = manifest.presentation.as_mut()?;
    match presentation.detail_metadata_slot_v1.as_mut() {
        Some(DetailMetadataSlotPatch::Replace { layout }) => Some(layout),
        Some(DetailMetadataSlotPatch::Remove {}) => None,
        None => presentation.detail_layout.as_mut(),
    }
}

// Each path is scoped to the evolving tree. A condition has one child at index 0.
fn locate<'a>(mut node: &'a mut Node, path: &[u8]) -> Option<&'a mut Node> {
    if path.len() > 7 {
        return None;
    }
    for &index in path {
        node = match node {
            Node::Column { children } | Node::Row { children } => {
                children.get_mut(usize::from(index))?
            }
            Node::WhenPresent { child, .. } if index == 0 => child,
            _ => return None,
        };
    }
    Some(node)
}

#[cfg(test)]
mod tests {
    use super::*;
    const BASE: &[u8] =
        include_bytes!("../../../../examples/plugins/detail-layout-conditional.json");
    const DRAFT: &[u8] = include_bytes!("../../../../examples/authoring/detail-layout.patch.json");

    #[test]
    fn wrap_and_insert_preserve_owner_and_predicate_binding() {
        let first = expand(BASE, DRAFT).unwrap();
        assert_eq!(first, expand(BASE, DRAFT).unwrap());
        let mut original = import_manifest(BASE).unwrap().manifest;
        let compiled = import_manifest(&first).unwrap().manifest;
        let changed = original.presentation.as_mut().unwrap().detail_layout.take();
        assert!(changed.is_some());
        let mut without_tree = compiled.clone();
        let edited = without_tree
            .presentation
            .as_mut()
            .unwrap()
            .detail_layout
            .take()
            .unwrap();
        assert_eq!(original, without_tree);
        assert_eq!(
            serde_json::to_value(edited).unwrap(),
            json!({
                "type":"when_present","field":"author","child":{"type":"column","children":[
                    {"type":"field","field":"tags"},{"type":"field","field":"description"}
                ]}
            })
        );
        assert!(import_manifest(DRAFT).is_err());
    }

    #[test]
    fn edits_inside_a_replacement_never_retarget_or_restore_a_removed_slot() {
        let mut original: Value = serde_json::from_slice(BASE).unwrap();
        let p = original["presentation"].as_object_mut().unwrap();
        let layout = p.remove("detail_layout").unwrap();
        p.insert(
            "detail_metadata_slot_v1".into(),
            json!({"type":"replace","layout":layout}),
        );
        let expanded = expand(&serde_json::to_vec(&original).unwrap(), DRAFT).unwrap();
        let expanded: Value = serde_json::from_slice(&expanded).unwrap();
        assert!(expanded["presentation"].get("detail_layout").is_none());
        let slot = &expanded["presentation"]["detail_metadata_slot_v1"];
        assert_eq!(slot["type"], "replace");
        assert_eq!(slot["layout"]["child"]["children"][0]["field"], "tags");

        original["presentation"]["detail_metadata_slot_v1"] = json!({"type":"remove"});
        assert_eq!(
            expand(&serde_json::to_vec(&original).unwrap(), DRAFT).unwrap_err()["code"],
            "layout_required"
        );
    }

    #[test]
    fn any_invalid_edit_discards_the_whole_expansion() {
        let edit = |edits: Vec<Value>| {
            expand(
                BASE,
                &serde_json::to_vec(&json!({
                    "format":"detail_layout_patch1","edits":edits
                }))
                .unwrap(),
            )
            .unwrap_err()
        };
        let valid = json!({"op":"wrap","path":[0],"group":"column"});
        assert_eq!(
            edit(vec![
                valid.clone(),
                json!({
                    "op":"insert","path":[0,0],"index":0,"child":{"type":"field","field":"tags"}
                })
            ]),
            json!({"ok":false,"code":"invalid_target","edit":1})
        );
        assert_eq!(edit(vec![valid.clone(); 13])["code"], "edit_count");
        assert_eq!(
            edit(vec![
                valid,
                json!({
                    "op":"insert","path":[0],"index":0,"child":{"type":"field","field":"tags"},"target_plugin":"another"
                })
            ])["code"],
            "invalid_patch"
        );
        let mut deep = json!({"type":"field","field":"tags"});
        for _ in 0..7 {
            deep = json!({"type":"when_present","field":"author","child":deep});
        }
        assert_eq!(
            edit(vec![
                json!({"op":"wrap","path":[0],"group":"column"}),
                json!({
                    "op":"insert","path":[0],"index":1,"child":deep
                })
            ]),
            json!({"ok":false,"code":"invalid_result","edit":1})
        );
        assert!(expand(BASE, br#"{"format":"detail_layout_patch1","edits":[{"op":"wrap","path":[],"path":[],"group":"row"}]}"#).is_err());
    }
}
