use secure_core::{parse::parse_listing, plugin::import_manifest};
use serde_json::{json, Value};

#[test]
fn categories_require_an_exact_declared_id_and_do_not_rewrite_badges() {
    for (fixture, field, doc) in [
        (
            include_str!("../../examples/plugins/site-template.json"),
            "data-cats",
            r#"<p class="video-item" data-cats="SF other"><a href="/watch?v=one" class="title">One</a><b class="tag">Original</b></p>"#,
        ),
        (
            include_str!("../../examples/plugins/json-site-template.json"),
            "/cats",
            r#"{"data":{"items":[{"id":"one","title":"One","cats":["SF","other"],"tags":["Original"]}]}}"#,
        ),
    ] {
        let mut manifest: Value = serde_json::from_str(fixture).unwrap();
        let load = |m: &Value| import_manifest(m.to_string().as_bytes());
        assert!(
            parse_listing(doc, &load(&manifest).unwrap().manifest).unwrap()[0]
                .category_ids
                .is_none()
        );
        manifest["site"]["categories"] =
            json!({"field":field,"labels":{"SF":"Science fiction","sf":"Separate"}});
        let card = parse_listing(doc, &load(&manifest).unwrap().manifest)
            .unwrap()
            .remove(0);
        assert_eq!(card.category_ids.unwrap(), ["SF"]);
        assert_eq!(card.badges, ["Original"]);
        manifest["site"]["categories"]["labels"] = json!({"other":"Alternative"});
        let unknown = parse_listing(
            &doc.replace("SF", "unknown").replace("other", "missing"),
            &load(&manifest).unwrap().manifest,
        )
        .unwrap();
        assert_eq!(unknown[0].category_ids, Some(vec![]));
        manifest["site"]["categories"]["labels"] = json!({"bad/id":"Bad"});
        assert!(load(&manifest).is_err());
    }
}
