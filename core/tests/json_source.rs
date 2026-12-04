use secure_core::{
    parse::{parse_detail, parse_listing},
    plugin::import_manifest,
};
use serde_json::{json, Value};

const JSON_SITE: &[u8] = include_bytes!("../../examples/plugins/json-site-template.json");

fn manifest() -> secure_core::model::PluginManifest {
    import_manifest(JSON_SITE).unwrap().manifest
}

#[test]
fn json_listing_and_detail_extract_plain_metadata_and_gate_media_hosts() {
    let source = manifest();
    let cards = parse_listing(
        &json!({"data":{"items":[
            {"id":"video-1", "title":" Example\u{202e} title ", "duration":600,
             "author":"Alice", "tags":["Science", "Nature"]},
            {"id":"video-1", "title":"Duplicate"},
            {"id":"video-2", "title":"Other"}
        ]}})
        .to_string(),
        &source,
    )
    .unwrap();
    assert_eq!(cards.len(), 2);
    assert_eq!(cards[0].id, "video-1");
    assert_eq!(cards[0].title, "Example title");
    assert_eq!(cards[0].duration, "600");
    assert_eq!(cards[0].author, "Alice");
    assert_eq!(cards[0].badges, ["Science", "Nature"]);
    let detail = parse_detail(
        &json!({"data":{
            "title":"Example", "author":"Alice", "tags":["Science"],
            "sources":[
                {"url":"https://media.example.invalid/720.mp4", "quality":720},
                {"url":"https://media.example.invalid/1080.mp4", "quality":1080},
                {"url":"https://other.invalid/video.mp4", "quality":2160},
                {"url":"http://media.example.invalid/insecure.mp4", "quality":480}
            ]
        }})
        .to_string(),
        &source,
    )
    .unwrap();
    assert_eq!(detail.title, "Example");
    assert_eq!(detail.tags, ["Science"]);
    assert_eq!(detail.sources.len(), 2);
    assert_eq!(detail.sources[0].quality, 1080);
    assert!(detail
        .sources
        .iter()
        .all(|s| s.url.starts_with("https://media.example.invalid/")));
}

#[test]
fn json_selectors_are_bounded_pointers_and_reject_unsafe_manifest_shapes() {
    let mut value: Value = serde_json::from_slice(JSON_SITE).unwrap();
    for selector in [
        "data/items",
        "/data/~2items",
        &"/x".repeat(17),
        &"a".repeat(161),
    ] {
        value["site"]["selectors"]["card"]["selector"] = json!(selector);
        assert!(import_manifest(&serde_json::to_vec(&value).unwrap()).is_err());
    }
    value["site"]["selectors"]["card"]["selector"] = json!("/data/items");
    value["site"]["selectors"]["cardTitle"]["extract"] = json!("attr:src");
    assert!(import_manifest(&serde_json::to_vec(&value).unwrap()).is_err());
    value["site"]["selectors"]["cardTitle"]["extract"] = json!("text");
    value["site"]["document_format"] = json!("xml");
    assert!(import_manifest(&serde_json::to_vec(&value).unwrap()).is_err());
}

#[test]
fn json_listing_work_is_bounded_and_invalid_documents_fail() {
    let source = manifest();
    let items: Vec<_> = (0..600)
        .map(|n| json!({"id": n.to_string(), "title": "Video"}))
        .collect();
    let cards = parse_listing(&json!({"data":{"items":items}}).to_string(), &source).unwrap();
    assert_eq!(cards.len(), 500);
    assert!(parse_listing("not json", &source).is_err());
}

#[test]
fn json_pointer_escaped_property_names_are_supported() {
    let mut value: Value = serde_json::from_slice(JSON_SITE).unwrap();
    value["site"]["selectors"]["cardTitle"]["selector"] = json!("/a~1b");
    let source = import_manifest(&serde_json::to_vec(&value).unwrap())
        .unwrap()
        .manifest;
    let cards = parse_listing(
        &json!({"data":{"items":[{"id":"one", "a/b":"Title"}]}}).to_string(),
        &source,
    )
    .unwrap();
    assert_eq!(cards[0].title, "Title");
}

#[test]
fn json_ids_are_never_truncated_or_normalized_into_another_id() {
    let prefix = "x".repeat(64);
    let raw = json!({"data":{"items":[
        {"id":format!("{prefix}a"), "title":"A"},
        {"id":format!("{prefix}b"), "title":"B"},
        {"id":"x".repeat(257), "title":"Too long"},
        {"id":"a\u{202e}b", "title":"Unsafe"}
    ]}})
    .to_string();
    let cards = parse_listing(&raw, &manifest()).unwrap();
    assert_eq!(cards.len(), 2);
    assert_eq!(cards[0].id, format!("{prefix}a"));
    assert_eq!(cards[1].id, format!("{prefix}b"));
}
