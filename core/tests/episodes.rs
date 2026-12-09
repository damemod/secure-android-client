use secure_core::{model::PluginManifest, parse::parse_detail, plugin::import_manifest};
use serde_json::{json, Value};

const HTML: &[u8] = include_bytes!("../../examples/plugins/site-template.json");
const JSON: &[u8] = include_bytes!("../../examples/plugins/json-site-template.json");

fn load(value: &Value) -> PluginManifest {
    import_manifest(&serde_json::to_vec(value).unwrap())
        .unwrap()
        .manifest
}

#[test]
fn html_scopes_titles_to_rows_and_never_treats_links_as_ids() {
    let mut manifest: Value = serde_json::from_slice(HTML).unwrap();
    manifest["site"]["episodes"] = json!({
        "items": ".episode", "id": "data-id", "title": ".episode-label"
    });
    let document = r#"
      <h1>Series</h1>
      <b class="episode-label">Outside</b>
      <div class="episode" data-id="e-1"><b class="episode-label">Episode One</b></div>
      <div class="episode" data-id="e-1"><b class="episode-label">Duplicate</b></div>
      <div class="episode" data-id="next%2Fwrong"><b class="episode-label">Escaped</b></div>
      <div class="episode" data-id=" e-2"><b class="episode-label">Whitespace</b></div>
      <div class="episode" data-id="missing-title"></div>
      <a class="episode" href="https://other.invalid/2"><b class="episode-label">External</b></a>
      <div class="episode" data-id="e_2"><b class="episode-label">Episode Two</b></div>
    "#;
    let detail = parse_detail(document, &load(&manifest)).unwrap();
    let labels: Vec<_> = detail
        .episodes
        .iter()
        .map(|e| (e.id.as_str(), e.title.as_str()))
        .collect();
    assert_eq!(labels, [("e-1", "Episode One"), ("e_2", "Episode Two")]);
    assert!(
        parse_detail(document, &import_manifest(HTML).unwrap().manifest)
            .unwrap()
            .episodes
            .is_empty()
    );
}

#[test]
fn json_supports_nested_keys_and_numeric_ids_without_coupling_recommendations() {
    let mut manifest: Value = serde_json::from_slice(JSON).unwrap();
    manifest["site"]["episodes"] = json!({
        "items": "/data/season~1episodes", "id": "/ref/key", "title": "/labels/main"
    });
    manifest["site"]["selectors"]["relatedCard"] =
        json!({"selector":"/data/related", "multiple":true});
    let plugin = load(&manifest);
    let source = json!({"data": {"title": "Series", "related": ["Another Series"], "season/episodes": [
        {"ref":{"key":0}, "labels":{"main":" Prologue\u{202e} "}},
        {"ref":{"key":"ep_2"}, "labels":{"main":"Second"}},
        {"ref":{"key":"ep_2"}, "labels":{"main":"Duplicate"}},
        {"ref":{"key":"https://other.invalid"}, "labels":{"main":"URL"}},
        {"ref":{"key":true}, "labels":{"main":"Invalid Type"}},
        {"ref":{"key":0.5}, "labels":{"main":"Fraction"}},
        {"ref":{"key":"x".repeat(129)}, "labels":{"main":"Too Long"}},
        {"ref":{"key":3}, "labels":{"main":{"internal":"Wrong Type"}}}
    ]}});
    let detail = parse_detail(&source.to_string(), &plugin).unwrap();
    assert_eq!(detail.episodes.len(), 2);
    assert_eq!(
        (
            detail.episodes[0].id.as_str(),
            detail.episodes[0].title.as_str()
        ),
        ("0", "Prologue")
    );
    assert_eq!(detail.episodes[1].id, "ep_2");
    assert_eq!(detail.related[0].title, "Another Series");
    manifest["site"].as_object_mut().unwrap().remove("episodes");
    let without = parse_detail(&source.to_string(), &load(&manifest)).unwrap();
    assert!(without.episodes.is_empty());
    assert_eq!(without.related, detail.related);
}

#[test]
fn json_caps_rows_examined_and_empty_or_non_array_data_has_no_options() {
    let mut manifest: Value = serde_json::from_slice(JSON).unwrap();
    manifest["site"]["episodes"] = json!({"items":"/data/episodes","id":"/id","title":"/title"});
    let plugin = load(&manifest);
    let mut rows: Vec<_> = (0..204)
        .map(|i| json!({"id":i,"title":"Episode"}))
        .collect();
    rows[0] = Value::Null;
    let detail = parse_detail(
        &json!({"data":{"title":"Series", "episodes":rows}}).to_string(),
        &plugin,
    )
    .unwrap();
    assert_eq!(detail.episodes.len(), 199);
    assert_eq!(detail.episodes.last().unwrap().id, "199");
    for payload in ["[]", "null", r#"{"id":1,"title":"An object"}"#] {
        let input = format!(r#"{{"data":{{"title":"Series","episodes":{payload}}}}}"#);
        assert!(parse_detail(&input, &plugin).unwrap().episodes.is_empty());
    }
}

#[test]
fn validates_route_and_episode_config_at_import() {
    for (raw, good, invalid) in [
        (
            HTML,
            json!({"items":".episode","id":"data-id","title":".name"}),
            json!({
                "items":".episode","id":"href","title":".name"
            }),
        ),
        (
            JSON,
            json!({"items":"/episodes","id":"/id","title":"/name"}),
            json!({
                "items":"/episodes","id":"/bad~2pointer","title":"/name"
            }),
        ),
    ] {
        let mut manifest: Value = serde_json::from_slice(raw).unwrap();
        manifest["site"]["episodes"] = invalid;
        assert!(import_manifest(manifest.to_string().as_bytes()).is_err());
        manifest["site"]["episodes"] = good;
        assert!(import_manifest(manifest.to_string().as_bytes()).is_ok());
        manifest["site"]["episodes"]["url"] = json!("unrecognized");
        assert!(import_manifest(manifest.to_string().as_bytes()).is_err());
        manifest["site"]["episodes"]
            .as_object_mut()
            .unwrap()
            .remove("url");
        manifest["site"]["endpoints"]["detail"] = json!("https://{domain}/always-same");
        assert!(import_manifest(manifest.to_string().as_bytes()).is_err());
    }
}

#[test]
fn optional_config_canonicalizes_and_reloads() {
    let mut manifest: Value = serde_json::from_slice(JSON).unwrap();
    let before = import_manifest(JSON).unwrap();
    assert!(serde_json::to_value(&before.manifest).unwrap()["site"]
        .get("episodes")
        .is_none());
    manifest["site"]["episodes"] = json!({"items":"/data/episodes","id":"/id","title":"/title"});
    let configured = import_manifest(manifest.to_string().as_bytes()).unwrap();
    assert_ne!(before.checksum, configured.checksum);
    let canonical = serde_json::to_vec(&configured.manifest).unwrap();
    assert_eq!(configured, import_manifest(&canonical).unwrap());
}

#[test]
fn recommendations_use_row_ids_independently_and_keep_duplicate_titles() {
    for (fixture, recipe, body) in [
        (
            HTML,
            json!({"items": ".rec", "id":"data-key", "title":".label","thumb":"data-image"}),
            r#"<h1>Main</h1><p class="rec" data-key="r1" data-image="/a.jpg"><b class="label">Same</b></p><p class="rec" data-key="r2"><b class="label">Same</b></p><p class="rec" data-key="../invalid"><b class="label">Bad</b></p>"#,
        ),
        (
            JSON,
            json!({"items":"/data/rows","id":"/key","title":"/label","thumb":"/pic"}),
            r#"{"data":{"title":"Main","rows":[{"key":"r1","label":"Same","pic":"/a.jpg"},{"key":"r2","label":"Same"},{"key":"../invalid","label":"Bad"}]}}"#,
        ),
    ] {
        let mut manifest: Value = serde_json::from_slice(fixture).unwrap();
        manifest["site"]["recommendations"] = recipe;
        let detail = parse_detail(body, &load(&manifest)).unwrap();
        assert!(detail.episodes.is_empty());
        let refs = detail.recommendations;
        assert_eq!(refs.len(), 2);
        assert_eq!(
            (&*refs[0].id, &*refs[0].thumb, &*refs[1].id),
            ("r1", "/a.jpg", "r2")
        );
        assert_eq!(refs[0].title, refs[1].title);
        for route in [
            "https://{domain}/{id}/../watch",
            "https://{domain}/{id}/.{query}./watch",
            "https://{domain}/detail/%2{id}/play",
            "https://{domain}/detail/%{id}/play",
            "https://{domain}/detail/%2{query}{id}/play",
            "https://{domain}/detail/%{page}{id}/play",
        ] {
            manifest["site"]["endpoints"]["detail"] = json!(route);
            assert!(import_manifest(manifest.to_string().as_bytes()).is_err());
        }
        for route in [
            "https://{domain}/detail/{id}/play",
            "https://{domain}/detail?id={id}",
            "https://{domain}/detail/%20{id}/play",
        ] {
            manifest["site"]["endpoints"]["detail"] = json!(route);
            assert!(import_manifest(manifest.to_string().as_bytes()).is_ok());
        }
    }
}

#[test]
fn rejects_invalid_section_rules_and_cache_hints_at_import() {
    let mut m: Value = serde_json::from_slice(JSON).unwrap();
    let valid = json!({"rules":[{"tag":"Series","show":"episodes"}],"otherwise":"recommendations"});
    m["site"]["detail_sections"] = valid.clone();
    m["site"]["max_age_seconds"] = json!({"detail":0});
    assert!(import_manifest(m.to_string().as_bytes()).is_ok());
    for bad in [
        json!({"show":"both"}),
        json!({"content_id":"../x","show":"both"}),
        json!({"tag":"A","show":"open_url"}),
    ] {
        m["site"]["detail_sections"]["rules"] = json!([bad]);
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
    }
    m["site"]["detail_sections"] = valid;
    for bad in [
        json!({"unavailable":0}),
        json!({"detail":86401}),
        json!({"detail":-1}),
    ] {
        m["site"]["max_age_seconds"] = bad;
        assert!(import_manifest(m.to_string().as_bytes()).is_err());
    }
}

#[test]
fn episode_groups_are_optional_display_labels_never_navigation_ids() {
    for (fixture, recipe, body) in [
        (
            HTML,
            json!({"items":".ep","id":"data-id","title":"b","group":"data-season"}),
            r#"<h1>Series</h1><p class="ep" data-id="one" data-season=" Season 1 "><b>First</b></p><p class="ep" data-id="two"><b>Next</b></p>"#,
        ),
        (
            JSON,
            json!({"items":"/data/eps","id":"/id","title":"/title","group":"/season"}),
            r#"{"data":{"title":"Series","eps":[{"id":"one","title":"First","season":" Season 1 "},{"id":"two","title":"Next","season":42}]}}"#,
        ),
    ] {
        let mut manifest: Value = serde_json::from_slice(fixture).unwrap();
        manifest["site"]["episodes"] = recipe.clone();
        let rows = parse_detail(body, &load(&manifest)).unwrap().episodes;
        assert_eq!(
            rows.iter()
                .map(|r| (r.id.as_str(), r.group.as_str()))
                .collect::<Vec<_>>(),
            [("one", "Season 1"), ("two", "")]
        );
        manifest["site"]["recommendations"] = recipe;
        assert!(import_manifest(manifest.to_string().as_bytes()).is_err());
    }
}

#[test]
fn html_card_id_recipe_never_falls_back_to_a_link_or_title() {
    let mut manifest: Value = serde_json::from_slice(HTML).unwrap();
    manifest["site"]["card_id_attribute"] = json!("data-item");
    manifest["site"]["selectors"]
        .as_object_mut()
        .unwrap()
        .remove("cardLink");
    let doc = r#"<div class="video-item" data-item="ep-1"><a class="title" href="/watch?v=wrong">Same</a></div>
    <div class="video-item" data-item="ep-2"><b class="title">Same</b></div>
    <div class="video-item" data-item="bad/id"><a class="title" href="/watch?v=fallback">Third</a></div>
    <div class="video-item"><b class="title">Missing</b></div>"#;
    let cards = secure_core::parse::parse_listing(doc, &load(&manifest)).unwrap();
    assert_eq!(
        cards.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(),
        ["ep-1", "ep-2"]
    );
    manifest["site"]["card_id_attribute"] = json!("href");
    assert!(import_manifest(manifest.to_string().as_bytes()).is_err());
}

#[test]
fn html_selector_must_compile_at_import_time() {
    let mut m: Value = serde_json::from_slice(HTML).unwrap();
    m["site"]["episodes"] = json!({"items":"div[data-season=1]","id":"data-id","title":".name"});
    assert!(import_manifest(m.to_string().as_bytes()).is_err());
    m["site"]["episodes"]["items"] = json!("div[data-season=one]");
    assert!(import_manifest(m.to_string().as_bytes()).is_err());
    m["site"]["episodes"]["items"] = json!(r#"div[data-season="one"]"#);
    assert!(import_manifest(m.to_string().as_bytes()).is_ok());
}
