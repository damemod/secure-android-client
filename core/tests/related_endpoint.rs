use secure_core::plugin;
use serde_json::{json, Value};

fn fixture() -> Value {
    serde_json::from_str(include_str!(
        "../../examples/plugins/metadata-discovery.json"
    ))
    .unwrap()
}

#[test]
fn related_requires_a_single_query_value_and_addressable_detail() {
    let mut doc = fixture();
    doc["site"]["endpoints"]["related"] = json!("https://{domain}/related?work={id}");
    doc["site"]["max_age_seconds"] = json!({"related": 20});
    assert!(plugin::import_manifest(&serde_json::to_vec(&doc).unwrap()).is_ok());

    for url in [
        "https://{domain}/related/{id}",
        "https://{domain}/related?{id}=value",
        "https://{domain}/related?work=x{id}",
        "https://{domain}/related?work={id}&other={id}",
        "https://{domain}/related?work={id}&q={query}",
        "https://{domain}/related?work={id}&page={page}",
        "https://elsewhere.invalid/related?work={id}",
        "https://{domain}/related?work={id}#fragment",
        "https://{domain}/related",
    ] {
        let mut bad = doc.clone();
        bad["site"]["endpoints"]["related"] = json!(url);
        assert!(
            plugin::import_manifest(&serde_json::to_vec(&bad).unwrap()).is_err(),
            "{url}"
        );
    }
    let mut missing = doc.clone();
    missing["site"]["endpoints"]
        .as_object_mut()
        .unwrap()
        .remove("detail");
    assert!(plugin::import_manifest(&serde_json::to_vec(&missing).unwrap()).is_err());
    missing["site"]["endpoints"]["detail"] = json!("https://{domain}/same");
    assert!(plugin::import_manifest(&serde_json::to_vec(&missing).unwrap()).is_err());
}

#[test]
fn existing_sites_need_not_declare_related() {
    assert!(plugin::import_manifest(&serde_json::to_vec(&fixture()).unwrap()).is_ok());
}

#[test]
fn related_html_requires_explicit_row_id_no_link_or_title_fallback() {
    let mut doc: Value =
        serde_json::from_str(include_str!("../../examples/plugins/site-template.json")).unwrap();
    doc["site"]["endpoints"]["related"] = json!("https://{domain}/related?work={id}");
    assert!(plugin::import_manifest(&serde_json::to_vec(&doc).unwrap()).is_err());
    doc["site"]["card_id_attribute"] = json!("data-id");
    assert!(plugin::import_manifest(&serde_json::to_vec(&doc).unwrap()).is_ok());
    let installed = plugin::import_manifest(&serde_json::to_vec(&doc).unwrap()).unwrap();
    let rows = secure_core::parse::parse_listing(
        r#"<div class="video-item"><b class="title">bad fallback</b><a href="watch?v=unsafe"></a></div><div class="video-item" data-id="good"><b class="title">Good</b></div>"#,
        &installed.manifest,
    )
    .unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].id, "good");
}
