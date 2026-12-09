use secure_core::plugin::import_manifest;
use serde_json::{json, Value};

fn base(kind: &str) -> Value {
    json!({"schema":"2","id":"com.example.visual","name":"Visual","version":"1.0.0","kind":kind,"permissions":[]})
}
#[test]
fn visual_packages_have_no_authority_and_only_one_typed_descriptor() {
    for (kind, desc) in [
        ("presentation", json!({"layout":"list","metadata":"sheet"})),
        ("theme", json!({"palette":"forest"})),
    ] {
        let mut m = base(kind);
        m[kind] = desc.clone();
        let parsed = import_manifest(m.to_string().as_bytes()).unwrap();
        assert!(!parsed.enabled);
        assert_eq!(
            parsed,
            import_manifest(&serde_json::to_vec(&parsed.manifest).unwrap()).unwrap()
        );
        for permission in [
            "storage:local",
            "network:example.invalid",
            "media:example.invalid",
        ] {
            m["permissions"] = json!([permission]);
            assert!(import_manifest(m.to_string().as_bytes()).is_err());
        }
        m["permissions"] = json!([]);
        m[kind]["url"] = json!("https://outside.invalid");
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
        m[kind] = desc;
        m["schema"] = json!("1");
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
    }
}
#[test]
fn category_maps_require_an_explicit_page_mount() {
    let mut m = json!({"schema":"1","id":"com.example.labels","name":"Labels","version":"1.0.0","kind":"feature",
        "feature":{"extension_point":"category_map","label":"Genres","config":{"from":"SF","to":"Science fiction"}}});
    assert!(import_manifest(m.to_string().as_bytes()).is_err());
    m["feature"]["mount"] = json!("home");
    assert!(import_manifest(m.to_string().as_bytes()).is_ok());
    m["feature"]["mount"] = json!("settings");
    assert!(import_manifest(m.to_string().as_bytes()).is_err());
}

#[test]
fn presentation_page_overrides_are_host_owned_and_limited_to_content() {
    let mut m = base("presentation");
    m["presentation"] =
        json!({"layout":"grid","metadata":"sheet","page_layouts":{"search":"list","home":"table"}});
    assert!(import_manifest(m.to_string().as_bytes()).is_ok());
    for invalid in [
        json!({"search":"webview"}),
        json!({"settings":"grid"}),
        json!({"history":"list"}),
    ] {
        m["presentation"]["page_layouts"] = invalid;
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
    }
}

#[test]
fn home_category_placement_is_a_typed_local_presentation_choice() {
    let mut m = base("presentation");
    m["presentation"] = json!({"layout":"grid","metadata":"sheet"});
    for accepted in [Value::Null, json!("top"), json!("rail")] {
        m["presentation"]["home_category_placement"] = accepted.clone();
        let parsed = import_manifest(m.to_string().as_bytes()).unwrap();
        let serialized = serde_json::to_value(parsed.manifest).unwrap();
        if accepted.is_null() {
            assert!(serialized["presentation"]
                .get("home_category_placement")
                .is_none());
        } else {
            assert_eq!(
                serialized["presentation"]["home_category_placement"],
                accepted
            );
        }
    }
    for rejected in [json!("left"), json!({"home":"rail"}), json!(42)] {
        m["presentation"]["home_category_placement"] = rejected;
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
    }
    let repeated = r#"{"schema":"2","id":"example.placement","name":"Placement","version":"1.0.0",
        "kind":"presentation","presentation":{"layout":"grid","metadata":"sheet",
        "home_category_placement":"top","home_category_placement":"rail"}}"#;
    assert!(import_manifest(repeated.as_bytes()).is_err());
}

#[test]
fn detail_fields_are_bounded_and_data_only() {
    let mut m = base("presentation");
    m["presentation"] = json!({"layout":"grid","metadata":"sheet"});
    let original = import_manifest(m.to_string().as_bytes()).unwrap();
    let encoded = serde_json::to_value(&original.manifest).unwrap();
    assert!(encoded["presentation"].get("detail_fields").is_none());
    for fields in [json!(["tags", "description", "author"]), json!(["author"])] {
        m["presentation"]["detail_fields"] = fields.clone();
        let installed = import_manifest(m.to_string().as_bytes()).unwrap();
        assert_eq!(
            serde_json::to_value(&installed.manifest).unwrap()["presentation"]["detail_fields"],
            fields
        );
        assert_eq!(
            installed,
            import_manifest(&serde_json::to_vec(&installed.manifest).unwrap()).unwrap()
        );
    }
    for fields in [
        json!([]),
        json!(["author", "author"]),
        json!(["author", "tags", "description", "tags"]),
        json!(["play"]),
        json!("author"),
        json!([{"field":"author"}]),
    ] {
        m["presentation"]["detail_fields"] = fields;
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
    }
    let duplicate = r#"{"schema":"2","id":"example.details","name":"Details","version":"1.0.0",
        "kind":"presentation","presentation":{"layout":"grid","metadata":"sheet",
        "detail_fields":["author"],"detail_fields":["description"]}}"#;
    assert!(import_manifest(duplicate.as_bytes()).is_err());
}

#[test]
fn bounded_detail_layout_imports_and_rejects_invalid_trees() {
    use serde_json::{json, Value};
    let source = include_bytes!("../../examples/plugins/detail-layout.json");
    let valid: Value = serde_json::from_slice(source).unwrap();
    assert!(secure_core::plugin::import_manifest(source).is_ok());
    let reject = |layout: Value| {
        let mut manifest = valid.clone();
        manifest["presentation"]["detail_layout"] = layout;
        assert!(
            secure_core::plugin::import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_err()
        );
    };
    let field = json!({"type":"field","field":"description"});
    let mut condition = valid.clone();
    condition["presentation"]["detail_layout"] =
        json!({"type":"when_present","field":"author","child":field});
    assert!(import_manifest(&serde_json::to_vec(&condition).unwrap()).is_ok());
    reject(json!({"type":"when_present","field":"title","child":field}));
    reject(json!({"type":"when_present","field":"author","child":field,"action":"play"}));
    reject(json!({"type":"when_present","field":"author"}));
    let mut deep_condition = field;
    for _ in 0..8 {
        deep_condition = json!({"type":"when_present","field":"author","child":deep_condition});
    }
    reject(deep_condition);
    reject(json!({"type":"webview"}));
    reject(json!({"type":"field","field":"description","action":"play"}));
    reject(json!({"type":"row","children":[]}));
    reject(json!({"type":"column","children":[{"type":"field","field":"title"}]}));
    reject(json!({"type":"row","children":vec![json!({"type":"field","field":"tags"}); 9]}));
    let row = json!({"type":"row","children":vec![json!({"type":"field","field":"tags"}); 8]});
    let mut at_limit = valid.clone();
    at_limit["presentation"]["detail_layout"] =
        json!({"type":"column","children":vec![row.clone(); 7]});
    assert!(secure_core::plugin::import_manifest(&serde_json::to_vec(&at_limit).unwrap()).is_ok());
    reject(json!({"type":"column","children":vec![row; 8]}));
    let duplicate = std::str::from_utf8(source).unwrap().replace(
        "\"field\": \"tags\"",
        "\"field\": \"tags\", \"field\": \"author\"",
    );
    assert_ne!(duplicate.as_bytes(), source);
    assert!(secure_core::plugin::import_manifest(duplicate.as_bytes()).is_err());
    let mut deep = json!({"type":"field","field":"tags"});
    for _ in 0..8 {
        deep = json!({"type":"column","children":[deep]});
    }
    reject(deep);
    let mut conflicting = valid.clone();
    conflicting["presentation"]["detail_fields"] = json!(["tags"]);
    assert!(
        secure_core::plugin::import_manifest(&serde_json::to_vec(&conflicting).unwrap()).is_err()
    );
}

#[test]
fn versioned_metadata_slot_cannot_target_player_or_compete_with_legacy_layout() {
    use serde_json::{json, Value};
    let mut manifest: Value =
        serde_json::from_slice(include_bytes!("../../examples/plugins/detail-layout.json"))
            .unwrap();
    let p = manifest["presentation"].as_object_mut().unwrap();
    let old = p.remove("detail_layout").unwrap();
    let input = |value: &Value| import_manifest(&serde_json::to_vec(value).unwrap());
    let slot = "detail_metadata_slot_v1";
    manifest["presentation"][slot] = json!({"type":"remove"});
    let removed = input(&manifest).unwrap();
    assert!(removed.manifest.permissions.is_empty());
    assert!(removed
        .manifest
        .presentation
        .unwrap()
        .detail_metadata_slot_v1
        .is_some());
    manifest["presentation"][slot] = json!({"type":"replace","layout":old});
    assert!(input(&manifest).is_ok());
    let mut conflicting = manifest.clone();
    conflicting["presentation"]["detail_fields"] = json!(["description"]);
    assert!(input(&conflicting).is_err());
    for invalid in [
        json!({"type":"remove","target":"playback"}),
        json!({"type":"replace","layout":{"type":"row","children":[]}}),
        json!({"type":"replace","layout":{"type":"field","field":"permission"}}),
        json!({"type":"wrap"}),
    ] {
        manifest["presentation"][slot] = invalid;
        assert!(input(&manifest).is_err());
    }
    manifest["presentation"]
        .as_object_mut()
        .unwrap()
        .remove(slot);
    manifest["presentation"]["detail_metadata_slot_v2"] = json!({"type":"remove"});
    assert!(input(&manifest).is_err());
}
