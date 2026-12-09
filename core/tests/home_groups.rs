use secure_core::{
    model::{HomeContent, PluginManifest},
    parse::{parse_home, parse_listing},
    plugin::{diagnose_import, import_manifest},
};
use serde_json::{json, Value};

fn json_template() -> Value {
    serde_json::from_str(include_str!(
        "../../examples/plugins/json-site-template.json"
    ))
    .unwrap()
}

fn groups_template() -> Value {
    let mut manifest = json_template();
    manifest["site"]["categories"] = json!({"field":"/cats","labels":{"sf":"Science fiction"}});
    manifest["site"]["home_groups"] =
        json!({"categories":"/data/group~1labels","announcements":"/data/notices"});
    manifest
}

fn load(manifest: &Value) -> PluginManifest {
    import_manifest(manifest.to_string().as_bytes())
        .unwrap()
        .manifest
}

fn document() -> Value {
    json!({"data":{
        "items":[
            {"id":"one","title":"One","cats":["sf","other"],"tags":["Original"]},
            {"id":"one","title":"Duplicate"},
        ],
        "group/labels":[{"id":"sf","label":"Sci-fi"}],
        "notices":["  A new\nnotice \u{202e}today ", "Second notice"]
    }})
}

#[test]
fn groups_add_display_metadata_without_changing_cards_or_search() {
    let doc = document().to_string();
    let manifest = load(&groups_template());
    let home = parse_home(&doc, &manifest).unwrap();
    assert_eq!(home.category_labels["sf"], "Sci-fi");
    assert_eq!(home.announcements, ["A new notice today", "Second notice"]);
    assert_eq!(home.cards, parse_listing(&doc, &manifest).unwrap());
    assert_eq!(home.cards.len(), 1);
    assert_eq!(home.cards[0].id, "one");
    assert_eq!(home.cards[0].badges, ["Original"]);
    assert_eq!(home.cards[0].category_ids.as_deref().unwrap(), ["sf"]);
    let payload = serde_json::to_value(home).unwrap();
    assert!(payload["cards"].is_array());
    assert_eq!(payload["category_labels"], json!({"sf":"Sci-fi"}));
    assert_eq!(
        payload["announcements"],
        json!(["A new notice today", "Second notice"])
    );
}

#[test]
fn configured_groups_require_arrays_but_accept_explicit_empty() {
    let manifest = load(&groups_template());
    let mut doc = document();
    doc["data"]["group/labels"] = json!([]);
    doc["data"]["notices"] = json!([]);
    let home = parse_home(&doc.to_string(), &manifest).unwrap();
    assert_eq!(home.cards.len(), 1);
    assert!(home.category_labels.is_empty());
    assert!(home.announcements.is_empty());
    for key in ["group/labels", "notices"] {
        let mut missing = doc.clone();
        missing["data"].as_object_mut().unwrap().remove(key);
        assert!(parse_home(&missing.to_string(), &manifest).is_err());
        assert_eq!(
            parse_listing(&missing.to_string(), &manifest).unwrap(),
            home.cards
        );
    }
}

#[test]
fn grouped_home_requires_the_declared_card_collection() {
    let manifest = load(&groups_template());
    let mut missing = document();
    missing["data"].as_object_mut().unwrap().remove("items");
    assert!(parse_home(&missing.to_string(), &manifest).is_err());
    assert!(parse_listing(&missing.to_string(), &manifest)
        .unwrap()
        .is_empty());
    let mut document = document();
    for malformed in [Value::Null, json!({"id":"one","title":"One"})] {
        document["data"]["items"] = malformed;
        assert!(parse_home(&document.to_string(), &manifest).is_err());
        assert!(parse_listing(&document.to_string(), &manifest).is_ok());
    }
    document["data"]["items"] = json!([]);
    let content = parse_home(&document.to_string(), &manifest).unwrap();
    assert!(content.cards.is_empty());
    assert!(!content.announcements.is_empty());
}

#[test]
fn malformed_or_excess_groups_reject_home_even_if_cards_are_valid() {
    let manifest = load(&groups_template());
    for (key, bad) in [
        ("group/labels", Value::Null),
        ("group/labels", json!({"id":"sf","label":"Sci-fi"})),
        ("group/labels", json!([{"id":"sf","label":7}])),
        ("group/labels", json!([{"id":"sf"}])),
        (
            "group/labels",
            json!([{"id":"sf","label":"Science","url":"https://example.invalid"}]),
        ),
        ("group/labels", json!([{"id":"unknown","label":"Unknown"}])),
        (
            "group/labels",
            json!([{"id":"sf","label":"Science"},{"id":"sf","label":"Fiction"}]),
        ),
        ("group/labels", json!([{"id":"sf","label":"x".repeat(65)}])),
        ("group/labels", json!([{"id":"sf","label":"界".repeat(43)}])),
        (
            "group/labels",
            json!(vec![json!({"id":"sf","label":"Science"}); 65]),
        ),
        ("notices", Value::Null),
        ("notices", json!("Not an array")),
        ("notices", json!([16])),
        ("notices", json!(["", "Notice"])),
        ("notices", json!([" \u{202e}"])),
        ("notices", json!(["x".repeat(201)])),
        ("notices", json!(["界".repeat(171)])),
        ("notices", json!(vec!["Notice"; 17])),
    ] {
        let mut doc = document();
        doc["data"][key] = bad;
        let raw = doc.to_string();
        assert!(parse_home(&raw, &manifest).is_err(), "{raw}");
        assert_eq!(parse_listing(&raw, &manifest).unwrap().len(), 1);
    }
}

#[test]
fn legacy_html_and_json_home_wrap_existing_cards_without_reading_groups() {
    for (manifest, doc) in [
        (load(&json_template()), document().to_string()),
        (
            load(
                &serde_json::from_str(include_str!("../../examples/plugins/site-template.json"))
                    .unwrap(),
            ),
            r#"<p class="video-item"><a href="/watch?v=one" class="title">One</a></p>"#.into(),
        ),
    ] {
        let cards = parse_listing(&doc, &manifest).unwrap();
        assert_eq!(cards.len(), 1);
        assert_eq!(
            parse_home(&doc, &manifest).unwrap(),
            HomeContent {
                cards,
                ..HomeContent::default()
            }
        );
    }
}

#[test]
fn manifest_requires_json_home_at_least_one_pointer_and_static_category_ids() {
    let check = |manifest: Value, path| {
        let diagnostic = diagnose_import(manifest.to_string().as_bytes()).unwrap_err();
        let diagnostic = serde_json::to_value(diagnostic).unwrap();
        assert_eq!(diagnostic["rule"], "invalid_home_groups");
        assert_eq!(diagnostic["path"], path);
    };
    let mut html: Value =
        serde_json::from_str(include_str!("../../examples/plugins/site-template.json")).unwrap();
    html["site"]["home_groups"] = json!({"announcements":"/notices"});
    check(html, "/site/home_groups");

    let mut no_home = groups_template();
    no_home["site"]["endpoints"]
        .as_object_mut()
        .unwrap()
        .remove("home");
    check(no_home, "/site/home_groups");

    let mut no_categories = groups_template();
    no_categories["site"]
        .as_object_mut()
        .unwrap()
        .remove("categories");
    check(no_categories, "/site/home_groups/categories");

    for groups in [json!({}), json!({"announcements":null})] {
        let mut manifest = groups_template();
        manifest["site"]["home_groups"] = groups;
        check(manifest, "/site/home_groups");
    }
    for bad_pointer in [
        "notices".into(),
        "/bad~2".into(),
        "/x".repeat(17),
        format!("/{}", "界".repeat(54)),
        "/bad\n".into(),
    ] {
        let mut manifest = groups_template();
        manifest["site"]["home_groups"]["announcements"] = json!(bad_pointer);
        check(manifest, "/site/home_groups/announcements");
    }

    for bad_rule in [
        json!({"selector":"/data/items"}),
        json!({"selector":"data/items","multiple":true}),
        json!({"selector":"/data/items","multiple":true,"extract":"attr:href"}),
    ] {
        let mut manifest = groups_template();
        manifest["site"]["selectors"]["card"] = bad_rule;
        check(manifest, "/site/selectors/card");
    }

    let mut announcements_only = json_template();
    announcements_only["site"]["selectors"]["card"]["selector"] = json!("");
    announcements_only["site"]["home_groups"] = json!({"announcements":""});
    let home = parse_home(r#"["Hello"]"#, &load(&announcements_only)).unwrap();
    assert!(home.cards.is_empty());
    assert_eq!(home.announcements, ["Hello"]);
    assert!(home.category_labels.is_empty());

    let mut categories_only = groups_template();
    categories_only["site"]["home_groups"]
        .as_object_mut()
        .unwrap()
        .remove("announcements");
    let home = parse_home(&document().to_string(), &load(&categories_only)).unwrap();
    assert_eq!(home.category_labels["sf"], "Sci-fi");
    assert!(home.announcements.is_empty());
}
