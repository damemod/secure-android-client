//! Offline draft only. This catalog models signatures, not Android capabilities.
use schemars::JsonSchema;
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

pub const BYTES: usize = 16 * 1024;

#[derive(Deserialize, JsonSchema)]
#[serde(rename_all = "snake_case")]
enum Version {
    PagesDraft1,
}

#[derive(Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
struct Project {
    format: Version,
    entry: String,
    #[schemars(length(min = 1, max = 24))]
    pages: Vec<Page>,
}

#[derive(Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
struct Page {
    id: String,
    context: Context,
    #[serde(default)]
    #[schemars(length(max = 8))]
    controls: Vec<Control>,
}

#[derive(Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
struct Control {
    id: String,
    action: Action,
    target: String,
}

#[derive(Deserialize, JsonSchema, Copy, Clone, PartialEq)]
#[serde(rename_all = "snake_case")]
enum Context {
    Catalog,
    Info,
    VideoInfo,
    Episodes,
    Player,
    Article,
    Chapter,
}

#[derive(Deserialize, JsonSchema, Copy, Clone, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum Action {
    OpenPage,
    InspectVideo,
    PlayVideo,
    OpenSeries,
    ReadArticle,
    ReadChapter,
}

impl Action {
    fn accepts(self, from: Context, to: Context) -> bool {
        use Context::*;
        match self {
            Self::OpenPage => matches!(to, Catalog | Info),
            Self::InspectVideo => matches!(from, Catalog | Episodes | Player) && to == VideoInfo,
            Self::PlayVideo => matches!(from, Catalog | Episodes | VideoInfo) && to == Player,
            Self::OpenSeries => from == Catalog && to == Episodes,
            Self::ReadArticle => from == Catalog && to == Article,
            Self::ReadChapter => from == Catalog && to == Chapter,
        }
    }
}

fn id(s: &str) -> bool {
    let b = s.as_bytes();
    (1..=32).contains(&b.len())
        && b[0].is_ascii_lowercase()
        && b.iter()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'_')
}

fn error(code: &str, path: &str) -> Value {
    json!({"ok":false, "code":code, "path":path})
}

pub fn schema() -> Value {
    json!(schemars::schema_for!(Project))
}

pub fn check(raw: &[u8]) -> Result<Value, Value> {
    validate(raw).map(|(_, report)| report)
}

// Only local open_page controls travel in this artifact. A later host adapter
// can load it without understanding the authoring draft or taking I/O authority.
pub fn compile_local(raw: &[u8]) -> Result<Value, Value> {
    let (p, _) = validate(raw)?;
    let mut links: BTreeMap<_, _> = BTreeMap::new();
    for (i, page) in p.pages.iter().enumerate() {
        if !matches!(page.context, Context::Catalog | Context::Info) {
            continue;
        }
        let mut controls: BTreeMap<_, _> = BTreeMap::new();
        for (j, c) in page.controls.iter().enumerate() {
            if c.action != Action::OpenPage {
                continue;
            }
            // The native NamedPageStack refuses to open the page already on
            // top. A self-referential open_page would be a dead control once
            // compiled, so fail the compile instead of shipping a broken link.
            // Links between two different local pages stay valid in both
            // directions.
            if c.target == page.id {
                return Err(error(
                    "self_page_link",
                    &format!("/pages/{i}/controls/{j}/target"),
                ));
            }
            controls.insert(&c.id, &c.target);
        }
        links.insert(&page.id, controls);
    }
    Ok(json!({"format":"local_page_plan1","entry":p.entry,"links":links}))
}

fn validate(raw: &[u8]) -> Result<(Project, Value), Value> {
    if raw.len() > BYTES {
        return Err(error("input_limit", ""));
    }
    let p: Project = serde_json::from_slice(raw).map_err(
        |e| json!({"ok":false,"code":"invalid_document","line":e.line(),"column":e.column()}),
    )?;
    let Version::PagesDraft1 = p.format;
    if p.pages.is_empty() || p.pages.len() > 24 {
        return Err(error("page_budget", "/pages"));
    }
    let mut ids = BTreeMap::new();
    for (i, page) in p.pages.iter().enumerate() {
        if !id(&page.id)
            || matches!(
                page.id.as_str(),
                "settings" | "back" | "permissions" | "privacy"
            )
        {
            return Err(error("invalid_page_id", &format!("/pages/{i}/id")));
        }
        if ids.insert(page.id.as_str(), i).is_some() {
            return Err(error("duplicate_page", &format!("/pages/{i}/id")));
        }
    }
    let entry = *ids
        .get(p.entry.as_str())
        .ok_or_else(|| error("unknown_entry", "/entry"))?;
    if !matches!(p.pages[entry].context, Context::Catalog | Context::Info) {
        return Err(error("entry_needs_item", "/entry"));
    }
    let mut edges = Vec::with_capacity(p.pages.len());
    for (i, page) in p.pages.iter().enumerate() {
        if page.controls.len() > 8 {
            return Err(error("control_budget", &format!("/pages/{i}/controls")));
        }
        let mut controls = BTreeSet::new();
        let mut targets = Vec::with_capacity(page.controls.len());
        for (j, c) in page.controls.iter().enumerate() {
            let path = format!("/pages/{i}/controls/{j}");
            if !id(&c.id) || !controls.insert(c.id.as_str()) {
                return Err(error("invalid_control_id", &format!("{path}/id")));
            }
            let dest = *ids
                .get(c.target.as_str())
                .ok_or_else(|| error("unknown_target", &format!("{path}/target")))?;
            if !c.action.accepts(page.context, p.pages[dest].context) {
                return Err(error("incompatible_action", &format!("{path}/action")));
            }
            targets.push(dest);
        }
        edges.push(targets);
    }
    // Ordinary user-driven back-and-forth is legal. Bound the walk by page count.
    let mut seen = BTreeSet::new();
    let mut pending = vec![entry];
    while let Some(i) = pending.pop() {
        if seen.insert(i) {
            pending.extend(edges[i].iter().copied());
        }
    }
    let report = json!({"ok":true, "draft":true, "pages":p.pages.len(),
        "controls":edges.iter().map(Vec::len).sum::<usize>(), "unreachable":p.pages.len()-seen.len()});
    Ok((p, report))
}

#[cfg(test)]
mod tests {
    use super::*;
    const SOURCE: &[u8] = include_bytes!("../../../../examples/authoring/named-pages.draft.json");
    fn edited(edit: impl FnOnce(&mut Value)) -> Result<Value, Value> {
        let mut p: Value = serde_json::from_slice(SOURCE).unwrap();
        edit(&mut p);
        check(&serde_json::to_vec(&p).unwrap())
    }
    fn compile_edited(edit: impl FnOnce(&mut Value)) -> Result<Value, Value> {
        let mut p: Value = serde_json::from_slice(SOURCE).unwrap();
        edit(&mut p);
        compile_local(&serde_json::to_vec(&p).unwrap())
    }
    #[test]
    fn four_content_paths_and_one_optional_cycle_are_reachable() {
        let r = check(SOURCE).unwrap();
        assert_eq!(
            r,
            json!({"ok":true,"draft":true,"pages":7,"controls":8,"unreachable":0})
        );
        let r = edited(|p| {
            p["pages"][0]["controls"].as_array_mut().unwrap().pop();
        })
        .unwrap();
        assert_eq!(r["unreachable"], 1);
    }
    #[test]
    fn compile_local_keeps_only_load_free_page_navigation() {
        let expected = json!({"format":"local_page_plan1", "entry":"my_shelf", "links":{
            "my_shelf":{"more":"about_source"}, "about_source":{}
        }});
        assert_eq!(compile_local(SOURCE).unwrap(), expected);
        let mut broken: Value = serde_json::from_slice(SOURCE).unwrap();
        broken["pages"][0]["controls"][0]["target"] = "absent".into();
        assert_eq!(
            compile_local(&serde_json::to_vec(&broken).unwrap()).unwrap_err()["code"],
            "unknown_target"
        );
    }

    #[test]
    fn compile_local_rejects_open_page_controls_pointing_at_the_current_page() {
        let err = compile_edited(|p| {
            p["pages"][6]["controls"] = json!([
                {"id":"loop","action":"open_page","target":"about_source"}
            ]);
        })
        .unwrap_err();
        assert_eq!(err["code"], "self_page_link");
        assert_eq!(err["path"], "/pages/6/controls/0/target");

        let err = compile_edited(|p| {
            p["pages"][0]["controls"][4]["target"] = "my_shelf".into();
        })
        .unwrap_err();
        assert_eq!(err["code"], "self_page_link");
    }

    #[test]
    fn compile_local_keeps_bidirectional_links_between_distinct_local_pages() {
        let compiled = compile_edited(|p| {
            p["pages"][6]["controls"] = json!([
                {"id":"back_to_shelf","action":"open_page","target":"my_shelf"}
            ]);
        })
        .unwrap();
        assert_eq!(compiled["links"]["my_shelf"]["more"], "about_source");
        assert_eq!(
            compiled["links"]["about_source"]["back_to_shelf"],
            "my_shelf"
        );
    }

    #[test]
    fn references_and_click_intents_cannot_be_interchanged() {
        for (target, code) in [
            ("absent", "unknown_target"),
            ("story", "incompatible_action"),
            ("about_source", "incompatible_action"),
        ] {
            let err =
                edited(|p| p["pages"][0]["controls"][0]["target"] = target.into()).unwrap_err();
            assert_eq!(err["code"], code);
        }
        let err =
            edited(|p| p["pages"][0]["controls"][0]["action"] = "open_page".into()).unwrap_err();
        assert_eq!(err["code"], "incompatible_action");
        assert_eq!(err["path"], "/pages/0/controls/0/action");
    }
    #[test]
    fn rejects_shadowing_ambient_effects_and_duplicate_fields() {
        for bad in ["settings", "back", "a/b", "HTTPS://other.invalid", "Mixed"] {
            assert_eq!(
                edited(|p| p["pages"][1]["id"] = bad.into()).unwrap_err()["code"],
                "invalid_page_id"
            );
        }
        assert_eq!(
            edited(|p| p["pages"][1]["id"] = "my_shelf".into()).unwrap_err()["code"],
            "duplicate_page"
        );
        assert_eq!(
            edited(|p| p["pages"][0]["controls"][1]["id"] = "watch_now".into()).unwrap_err()
                ["code"],
            "invalid_control_id"
        );
        assert_eq!(
            edited(|p| p["pages"][0]["on_enter"] = "fetch".into()).unwrap_err()["code"],
            "invalid_document"
        );
        let raw = std::str::from_utf8(SOURCE)
            .unwrap()
            .replace("\"format\":", "\"format\":\"pages_draft1\",\"format\":");
        assert_eq!(
            check(raw.as_bytes()).unwrap_err()["code"],
            "invalid_document"
        );
        assert_eq!(
            edited(|p| p["entry"] = "screening".into()).unwrap_err()["code"],
            "entry_needs_item"
        );
    }
    #[test]
    fn limits_bound_graph_and_control_fanout() {
        assert_eq!(
            check(&vec![b' '; BYTES + 1]).unwrap_err()["code"],
            "input_limit"
        );
        assert_eq!(
            edited(|p| p["pages"] = json!((0..25)
                .map(|i| json!({"id":format!("p{i}"),"context":"info"}))
                .collect::<Vec<_>>()))
            .unwrap_err()["code"],
            "page_budget"
        );
        assert_eq!(
            edited(|p| p["pages"][0]["controls"] = json!((0..9)
                .map(|i| json!({"id":format!("c{i}"),"action":"open_page","target":"my_shelf"}))
                .collect::<Vec<_>>()))
            .unwrap_err()["code"],
            "control_budget"
        );
    }
}
