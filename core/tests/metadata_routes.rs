use secure_core::{parse, plugin};
use serde_json::{json, Value};

fn fixture() -> Value {
    serde_json::from_str(include_str!(
        "../../examples/plugins/metadata-discovery.json"
    ))
    .unwrap()
}

#[test]
fn metadata_routes_are_optional_and_share_the_listing_parser() {
    let fixture = fixture();
    let installed = plugin::import_manifest(&serde_json::to_vec(&fixture).unwrap()).unwrap();
    let cards = parse::parse_listing(
        include_str!("../../examples/fixtures/metadata-discovery/listing.json"),
        &installed.manifest,
    )
    .unwrap();
    let detail = parse::parse_detail(
        include_str!("../../examples/fixtures/metadata-discovery/detail.json"),
        &installed.manifest,
    )
    .unwrap();
    assert_eq!(detail.author, "林见");
    assert!(detail.tags.iter().any(|tag| tag == "科幻"));
    assert_eq!(cards.len(), 2);
    let mut original = fixture;
    let endpoints = original["site"]["endpoints"].as_object_mut().unwrap();
    endpoints.remove("tag");
    endpoints.remove("author");
    assert!(plugin::import_manifest(&serde_json::to_vec(&original).unwrap()).is_ok());
}

#[test]
fn metadata_routes_require_a_single_query_value_on_a_declared_host() {
    for value in [
        "https://{domain}/tags/{query}",
        "https://{domain}/tags?{query}=1",
        "https://{domain}/tags?name=a{query}",
        "https://{domain}/tags?name={query}&other={query}",
        "https://{domain}/tags?name={query}&page={page}",
        "https://elsewhere.invalid/tags?name={query}",
        "https://{domain}/tags?name={query}#section",
        "https://{domain}/tags",
    ] {
        let mut fixture = fixture();
        fixture["site"]["endpoints"]["tag"] = json!(value);
        assert!(
            plugin::import_manifest(&serde_json::to_vec(&fixture).unwrap()).is_err(),
            "accepted {value}"
        );
    }
}
