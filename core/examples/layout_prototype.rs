//! Offline P4-A experiment, not a plugin format or an Android renderer.
//! Run `cargo test --example layout_prototype` to exercise the bounded planner.
use secure_core::{model::Detail, parse, plugin};
use serde::Deserialize;

const MAX_INPUT: usize = 16 * 1024;
const MAX_NODES: usize = 64;
const MAX_DEPTH: usize = 8;

#[derive(Debug, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
enum Node {
    Group { children: Vec<Node> },
    Field { field: Field },
}

#[derive(Clone, Copy, Debug, Deserialize, Eq, Hash, PartialEq)]
#[serde(rename_all = "snake_case")]
enum Field {
    Title,
    Description,
    Author,
    Tags,
    Episodes,
    Recommendations,
}

/// A plan borrows host-owned data; it grants no access or actions.
#[derive(Debug, PartialEq)]
enum View<'a> {
    Group(Vec<View<'a>>),
    Field(Field, Value<'a>),
}

#[derive(Debug, PartialEq)]
enum Value<'a> {
    Text(&'a str),
    Tags(&'a [String]),
    Items(&'a [secure_core::model::Episode]),
}

fn compile(raw: &[u8]) -> Result<Node, &'static str> {
    if raw.len() > MAX_INPUT {
        return Err("layout exceeds input budget");
    }
    // serde_json also bounds parser recursion before our semantic depth check.
    let root: Node = serde_json::from_slice(raw).map_err(|_| "invalid layout")?;
    let mut pending = vec![(&root, 1usize)];
    let mut count = 0;
    while let Some((node, depth)) = pending.pop() {
        count += 1;
        if count > MAX_NODES || depth > MAX_DEPTH {
            return Err("layout exceeds structure budget");
        }
        match node {
            Node::Group { children } => {
                if children.is_empty() {
                    return Err("empty group");
                }
                pending.extend(children.iter().map(|child| (child, depth + 1)));
            }
            Node::Field { .. } => {}
        }
    }
    Ok(root)
}

fn project<'a>(node: &Node, detail: &'a Detail) -> Option<View<'a>> {
    match node {
        Node::Group { children } => {
            let result: Vec<_> = children
                .iter()
                .filter_map(|child| project(child, detail))
                .collect();
            (!result.is_empty()).then_some(View::Group(result))
        }
        Node::Field { field } => {
            let value = match field {
                Field::Title if !detail.title.is_empty() => Value::Text(&detail.title),
                Field::Description if !detail.description.is_empty() => {
                    Value::Text(&detail.description)
                }
                Field::Author if !detail.author.is_empty() => Value::Text(&detail.author),
                Field::Tags if !detail.tags.is_empty() => Value::Tags(&detail.tags),
                Field::Episodes if !detail.episodes.is_empty() => Value::Items(&detail.episodes),
                Field::Recommendations if !detail.recommendations.is_empty() => {
                    Value::Items(&detail.recommendations)
                }
                _ => return None,
            };
            Some(View::Field(*field, value))
        }
    }
}

const PRESET: &[u8] = br#"{"type":"group","children":[{"type":"field","field":"title"},{"type":"field","field":"description"},{"type":"field","field":"author"},{"type":"field","field":"tags"},{"type":"field","field":"episodes"},{"type":"field","field":"recommendations"}]}"#;
const CUSTOM: &[u8] = br#"{"type":"group","children":[{"type":"field","field":"episodes"},{"type":"field","field":"title"},{"type":"field","field":"tags"},{"type":"field","field":"author"},{"type":"field","field":"description"},{"type":"field","field":"recommendations"}]}"#;

fn fixture() -> Detail {
    let mut source: serde_json::Value = serde_json::from_slice(include_bytes!(
        "../tests/fixtures/playback_p0/current/manifest.json"
    ))
    .unwrap();
    source["site"]["episodes"] =
        serde_json::json!({"items":"/data/episodes","id":"/id","title":"/title"});
    source["site"]["recommendations"] =
        serde_json::json!({"items":"/data/recommendations","id":"/id","title":"/title"});
    let source =
        plugin::import_manifest(&serde_json::to_vec(&source).unwrap()).expect("fixture source");
    let mut body: serde_json::Value = serde_json::from_str(include_str!(
        "../tests/fixtures/playback_p0/current/detail-a.json"
    ))
    .unwrap();
    body["data"]["episodes"] = serde_json::json!([{"id":"episode-1","title":"First"}]);
    body["data"]["recommendations"] = serde_json::json!([{"id":"work-b","title":"Blue Tides"}]);
    parse::parse_detail(&body.to_string(), &source.manifest).expect("fixture detail")
}

fn main() {
    let detail = fixture();
    let preset = compile(PRESET).expect("preset");
    let custom = compile(CUSTOM).expect("custom");
    println!(
        "preset: {:?}\ncustom: {:?}",
        project(&preset, &detail),
        project(&custom, &detail)
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn layouts_project_one_real_source_snapshot_without_touching_media() {
        let detail = fixture();
        let original = detail.clone();
        let preset = project(&compile(PRESET).unwrap(), &detail).unwrap();
        let custom = project(&compile(CUSTOM).unwrap(), &detail).unwrap();
        assert_ne!(preset, custom);
        assert_eq!(detail, original);
        let View::Group(views) = custom else {
            panic!("group")
        };
        assert_eq!(
            views,
            vec![
                View::Field(Field::Episodes, Value::Items(&detail.episodes)),
                View::Field(Field::Title, Value::Text(&detail.title)),
                View::Field(Field::Tags, Value::Tags(&detail.tags)),
                View::Field(Field::Author, Value::Text(&detail.author)),
                View::Field(Field::Description, Value::Text(&detail.description)),
                View::Field(
                    Field::Recommendations,
                    Value::Items(&detail.recommendations)
                )
            ]
        );
        if let View::Field(_, Value::Text(title)) = views[1] {
            assert!(std::ptr::eq(title.as_ptr(), detail.title.as_ptr()));
        } else {
            panic!("title")
        }
    }

    #[test]
    fn invalid_layouts_do_not_produce_plans() {
        for raw in [
            r#"{"type":"webview"}"#,
            r#"{"type":"field","field":"title","action":"play"}"#,
            r#"{"type":"field","field":"title","field":"author"}"#,
            r#"{"type":"group","children":[]}"#,
        ] {
            assert!(compile(raw.as_bytes()).is_err(), "{raw}");
        }
        assert!(compile(&vec![b' '; MAX_INPUT + 1]).is_err());
        let mut deep = json!({"type":"field","field":"title"});
        for _ in 0..MAX_DEPTH {
            deep = json!({"type":"group","children":[deep]});
        }
        assert_eq!(
            compile(deep.to_string().as_bytes()).unwrap_err(),
            "layout exceeds structure budget"
        );
        let wide = json!({"type":"group","children": (0..MAX_NODES).map(|_| json!({"type":"field","field":"title"})).collect::<Vec<_>>()});
        assert_eq!(
            compile(wide.to_string().as_bytes()).unwrap_err(),
            "layout exceeds structure budget"
        );
    }

    #[test]
    fn empty_fields_disappear_and_empty_plan_can_use_host_fallback() {
        let detail = Detail::default();
        assert!(project(&compile(CUSTOM).unwrap(), &detail).is_none());
    }
}
