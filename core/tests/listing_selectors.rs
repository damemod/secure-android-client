// Intent: verify the listing selectors extract cards, ids, titles, thumbs and
// durations from a representative DOM, and that stale selectors match nothing.
// Uses the repository's real parse functions; the fixture is an inline,
// neutralized sample of the layout structure (no real site data embedded).
use secure_core::parse::parse_listing;
use secure_core::plugin::import_manifest;

// Representative markup with the layout classes the selectors target.
// Domains are placeholders; only the DOM shape matters to the parser.
const SAMPLE: &str = r#"
<div class="home-row horizontal-row">
  <div class="video-item-container">
    <div class="horizontal-card">
      <a href="https://site.example.invalid/watch?v=409571" class="video-link">
        <div class="thumb-container">
          <img class="main-thumb" src="https://media.example.invalid/image/thumbnail/409571l.jpg?secure=x" loading="lazy">
          <div class="duration">02:54</div>
        </div>
        <div class="title">Sample Title One</div>
      </a>
    </div>
  </div>
  <div class="video-item-container">
    <div class="horizontal-card">
      <a href="https://site.example.invalid/watch?v=409570" class="video-link">
        <div class="thumb-container">
          <img class="main-thumb" src="https://media.example.invalid/image/thumbnail/409570l.jpg?secure=y" loading="lazy">
          <div class="duration">11:20</div>
        </div>
        <div class="title">Sample Title Two</div>
      </a>
    </div>
  </div>
</div>
"#;

fn manifest_with(selectors_json: &str, detail_title: &str) -> serde_json::Value {
    serde_json::from_str(&format!(
        r#"{{
          "schema":"1","id":"com.example.provider.v1","name":"T","version":"1.0.0",
          "kind":"site",
          "permissions":["network:site.example.invalid","media:media.example.invalid"],
          "site":{{
            "domains":["site.example.invalid"],
            "media_hosts":["media.example.invalid"],
            "endpoints":{{
              "home":"https://site.example.invalid/",
              "search":"https://site.example.invalid/search?query={{query}}",
              "detail":"https://site.example.invalid/watch?v={{id}}"
            }},
            "selectors":{}
          }}
        }}"#,
        selectors_json.replace("__DETAIL_TITLE__", detail_title)
    ))
    .unwrap()
}

fn good_selectors() -> &'static str {
    r#"{
      "card":{"selector":".horizontal-card","extract":"text","multiple":true},
      "cardTitle":{"selector":".title","extract":"text","multiple":false},
      "cardLink":{"selector":"a.video-link","extract":"attr:href","multiple":false},
      "cardThumb":{"selector":"img.main-thumb","extract":"attr:src","multiple":false},
      "cardDuration":{"selector":".duration","extract":"text","multiple":false},
      "detailTitle":{"selector":"__DETAIL_TITLE__","extract":"text","multiple":false},
      "playerSource":{"selector":"source","extract":"attr:src","multiple":true}
    }"#
}

#[test]
fn listing_selectors_yield_cards_with_correct_fields() {
    let m = import_manifest(
        manifest_with(good_selectors(), "h3.video-details-wrapper")
            .to_string()
            .as_bytes(),
    )
    .expect("current manifest must validate");
    let cards = parse_listing(SAMPLE, &m.manifest).expect("parse ok");
    assert_eq!(cards.len(), 2, "expected two cards, got {}", cards.len());
    let first = &cards[0];
    assert_eq!(first.title, "Sample Title One");
    assert_eq!(first.id, "409571");
    assert!(first.thumb.contains("media.example.invalid"));
    assert_eq!(first.duration, "02:54");
}

#[test]
fn stale_selectors_yield_no_cards() {
    // Regression probe: an outdated selector set must match nothing, proving
    // the passing test above depends on the correct selectors.
    let stale = r#"{
      "card":{"selector":".card-mobile-panel","extract":"text","multiple":true},
      "cardTitle":{"selector":".card-mobile-title","extract":"text","multiple":false},
      "cardLink":{"selector":"a","extract":"attr:href","multiple":false},
      "detailTitle":{"selector":"h4","extract":"text","multiple":false},
      "playerSource":{"selector":"source","extract":"attr:src","multiple":true}
    }"#;
    let m = import_manifest(manifest_with(stale, "h4").to_string().as_bytes())
        .expect("manifest still structurally valid");
    let cards = parse_listing(SAMPLE, &m.manifest).expect("parse ok");
    assert_eq!(cards.len(), 0, "stale selectors should match nothing");
}

#[test]
fn omitted_selector_fields_default_independently_during_listing_parse() {
    let mut manifest = manifest_with(good_selectors(), "h3.video-details-wrapper");
    let selectors = &mut manifest["site"]["selectors"];
    selectors["cardTitle"] = serde_json::json!({"selector": ".title"});
    // Attribute extraction must still work when only `multiple` is omitted.
    selectors["cardLink"] = serde_json::json!({"selector": "a.video-link", "extract": "attr:href"});
    // Multiple badges must survive when only `extract` is omitted.
    selectors["cardBadge"] = serde_json::json!({"selector": ".badge", "multiple": true});

    let html = SAMPLE.replace(
        "<div class=\"title\">Sample Title One</div>",
        "<div class=\"title\">Sample Title One</div>
         <span class=\"badge\">Drama</span><span class=\"badge\">New</span>",
    );
    let installed = import_manifest(manifest.to_string().as_bytes()).unwrap();
    let cards = parse_listing(&html, &installed.manifest).unwrap();

    assert_eq!(cards.len(), 2);
    assert_eq!(cards[0].title, "Sample Title One");
    assert_eq!(cards[0].id, "409571");
    assert_eq!(cards[0].badges, ["Drama", "New"]);
    assert!(cards[1].badges.is_empty());

    // With the same markup and no `multiple` flag, only the first badge is collected.
    manifest["site"]["selectors"]["cardBadge"] = serde_json::json!({"selector": ".badge"});
    let installed = import_manifest(manifest.to_string().as_bytes()).unwrap();
    let cards = parse_listing(&html, &installed.manifest).unwrap();
    assert_eq!(cards[0].badges, ["Drama"]);
}

#[test]
fn selector_defaults_do_not_relax_manifest_validation() {
    for rule in [
        serde_json::json!({"selector": ".title", "unknown": true}),
        serde_json::json!({"selector": ".title", "extract": ""}),
        serde_json::json!({"selector": ".title", "multiple": null}),
    ] {
        let mut manifest = manifest_with(good_selectors(), "h3.video-details-wrapper");
        manifest["site"]["selectors"]["cardTitle"] = rule.clone();
        assert!(
            import_manifest(manifest.to_string().as_bytes()).is_err(),
            "accepted invalid selector rule: {rule}"
        );
    }
}
