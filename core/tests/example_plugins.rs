use secure_core::{
    parse::{parse_detail, parse_listing},
    plugin::import_manifest,
};
use serde_json::{json, Value};

const SITE: &[u8] = include_bytes!("../../examples/plugins/site-template.json");
const SORT: &[u8] = include_bytes!("../../examples/plugins/duration-sort.json");
const FILTER: &[u8] = include_bytes!("../../examples/plugins/hide-behind-the-scenes.json");

#[test]
fn examples_import_disabled_and_without_grants() {
    for raw in [
        SITE,
        include_bytes!("../../examples/plugins/json-site-template.json"),
        SORT,
        FILTER,
        include_bytes!("../../examples/plugins/title-sort.json"),
        include_bytes!("../../examples/plugins/author-filter.json"),
        include_bytes!("../../examples/plugins/duration-range.json"),
        include_bytes!("../../examples/plugins/home-shortcut.json"),
    ] {
        let plugin = import_manifest(raw).unwrap();
        assert!(!plugin.enabled);
        assert!(!plugin.domain_confirmed);
    }
}

#[test]
fn site_example_extracts_listing_and_only_declared_media_from_static_html() {
    let manifest = import_manifest(SITE).unwrap().manifest;
    let cards = parse_listing(
        r#"<article class="video-item"><a href="/watch?v=sample"><span class="title">Sample</span></a><span class="duration">9:00</span><span class="tag">Nature</span><span class="creator">Alice</span></article>"#,
        &manifest,
    )
    .unwrap();
    assert_eq!(cards.len(), 1);
    assert_eq!(cards[0].title, "Sample");
    assert_eq!(cards[0].duration, "9:00");
    assert_eq!(cards[0].badges, ["Nature"]);
    assert_eq!(cards[0].author, "Alice");

    let detail = parse_detail(
        r#"<h1>Sample</h1><span class="creator">Alice</span><span class="tag">Nature</span><video><source src="https://media.example.invalid/demo.mp4" size="720"><source src="https://other.example.invalid/demo.mp4" size="1080"></video>"#,
        &manifest,
    )
    .unwrap();
    assert_eq!(detail.author, "Alice");
    assert_eq!(detail.tags, ["Nature"]);
    assert_eq!(detail.sources.len(), 1);
    assert_eq!(detail.sources[0].quality, 720);
}

#[test]
fn site_templates_are_validated_before_import() {
    let mut manifest: Value = serde_json::from_slice(SITE).unwrap();
    for endpoint in [
        "https://{domain}/{unknown}",
        "https://{domain}/search?q={{query}}",
        "https://{query}.example.invalid/",
        "https://user@example.invalid/",
        "https://example.invalid:8443/",
        "https://example.invalid/#preview",
        "https://other.example.invalid/",
    ] {
        manifest["site"]["endpoints"]["home"] = json!(endpoint);
        assert!(
            import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_err(),
            "accepted {endpoint}"
        );
    }
    manifest["site"]["endpoints"]["home"] = json!("https://example.invalid/videos");
    assert!(import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_ok());
}

#[test]
fn local_features_cannot_declare_hosts_or_unknown_operations() {
    let mut manifest: Value = serde_json::from_slice(FILTER).unwrap();
    for permission in ["network:example.invalid", "media:media.example.invalid"] {
        manifest["permissions"] = json!([permission]);
        assert!(import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_err());
    }
    manifest["permissions"] = json!([]);
    manifest["feature"]["config"]["mode"] = json!("unsupported");
    assert!(import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_err());
    manifest["feature"]["config"]["mode"] = json!("exclude");
    manifest["feature"]["config"]["contains"] = json!("  ");
    assert!(import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_err());
}
