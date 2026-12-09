use secure_core::plugin::import_manifest;
use serde_json::{json, Value};

fn with_pages() -> Value {
    let mut raw: Value =
        serde_json::from_str(include_str!("../../examples/plugins/site-template.json")).unwrap();
    raw["site"]["local_pages"] = json!({
        "version": 1, "entry": "catalog", "pages": [
            {"id":"catalog","title":"Catalog","links":[{"id":"about","label":"About","target":"credits"}]},
            {"id":"credits","title":"Credits","body":"A local info page.","links":[]}
        ]
    });
    raw
}

#[test]
fn standalone_local_plan_keeps_existing_authority_and_old_serialization() {
    let source = with_pages();
    let verified = import_manifest(source.to_string().as_bytes()).unwrap();
    let serialized = serde_json::to_value(&verified.manifest).unwrap();
    assert_eq!(
        serialized["site"]["local_pages"],
        source["site"]["local_pages"]
    );
    let roundtrip = import_manifest(serialized.to_string().as_bytes()).unwrap();
    assert_eq!(roundtrip.checksum, verified.checksum);
    let old = import_manifest(include_bytes!("../../examples/plugins/site-template.json")).unwrap();
    assert_eq!(old.manifest.permissions, verified.manifest.permissions);
    assert!(serde_json::to_value(old.manifest).unwrap()["site"]
        .get("local_pages")
        .is_none());
}

#[test]
fn unknown_behavior_unreachable_pages_and_oversized_text_are_rejected() {
    for case in 0..9 {
        let mut source = with_pages();
        match case {
            0 => source["site"]["local_pages"]["version"] = 2.into(),
            1 => {
                source["site"]["local_pages"]["pages"][1]["load"] = "https://example.invalid".into()
            }
            2 => source["site"]["local_pages"]["pages"][1]["body"] = "宽".repeat(535).into(),
            3 => source["site"]["local_pages"]["pages"][0]["links"][0]["target"] = "privacy".into(),
            4 => source["site"]["local_pages"]["pages"][0]["links"] = json!([]),
            5 => source["site"]["local_pages"]["pages"][1]["body"] = "a\u{202e}b".into(),
            6 => source["site"]["local_pages"]["pages"][1]["id"] = "catalog".into(),
            7 => {
                source["site"]["endpoints"]
                    .as_object_mut()
                    .unwrap()
                    .remove("home");
            }
            _ => source["site"]["local_pages"]["pages"][0]["links"][0]["action"] = "play".into(),
        }
        assert!(
            import_manifest(source.to_string().as_bytes()).is_err(),
            "case {case}"
        );
    }
}

#[test]
fn catalog_detail_never_grants_an_endpoint_or_overrides_a_local_page() {
    let original = include_bytes!("../../examples/plugins/catalog-detail.json");
    let good: Value = serde_json::from_slice(original).unwrap();
    let decoded = import_manifest(original).unwrap();
    let old = import_manifest(include_bytes!("../../examples/plugins/local-pages.json")).unwrap();
    assert_eq!(decoded.manifest.permissions, old.manifest.permissions);
    let roundtrip = serde_json::to_vec(&decoded.manifest).unwrap();
    assert_eq!(
        import_manifest(&roundtrip).unwrap().checksum,
        decoded.checksum
    );
    for case in 0..7 {
        let mut bad = good.clone();
        match case {
            0 => bad["site"]["catalog_detail_v1"]["id"] = "catalog".into(),
            1 => bad["site"]["catalog_detail_v1"]["id"] = "permissions".into(),
            2 => bad["site"]["catalog_detail_v1"]["url"] = "https://example.invalid".into(),
            3 => bad["site"]["catalog_detail_v1"]["title"] = " ".into(),
            4 => {
                bad["site"]["endpoints"]
                    .as_object_mut()
                    .unwrap()
                    .remove("detail");
            }
            5 => {
                bad["site"]
                    .as_object_mut()
                    .unwrap()
                    .remove("card_id_attribute");
            }
            _ => {
                bad["site"]["endpoints"]["detail"] = "https://{domain}/watch".into();
            }
        }
        assert!(
            import_manifest(bad.to_string().as_bytes()).is_err(),
            "{case}"
        );
    }
}
