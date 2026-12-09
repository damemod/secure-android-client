use secure_core::{
    parse::{self, article::BlockKind},
    plugin,
};
use serde_json::json;

const HTML: &str = include_str!("../../examples/plugins/article-html.json");
const JSON: &str = include_str!("../../examples/plugins/article-json.json");
const HTML_DETAIL: &str = include_str!("../../examples/fixtures/article/detail.html");
const JSON_DETAIL: &str = include_str!("../../examples/fixtures/article/detail.json");

#[test]
fn html_and_json_sources_publish_the_same_typed_data_without_playback() {
    for (manifest, listing, body) in [
        (
            HTML,
            include_str!("../../examples/fixtures/article/listing.html"),
            HTML_DETAIL,
        ),
        (
            JSON,
            include_str!("../../examples/fixtures/article/listing.json"),
            JSON_DETAIL,
        ),
    ] {
        let plugin = plugin::import_manifest(manifest.as_bytes()).unwrap();
        let cards = parse::parse_listing(listing, &plugin.manifest).unwrap();
        assert_eq!(
            cards
                .iter()
                .map(|card| card.id.as_str())
                .collect::<Vec<_>>(),
            ["entry-1"]
        );
        let detail = parse::parse_detail(body, &plugin.manifest).unwrap();
        assert_eq!(detail.title, "A field note");
        assert_eq!(detail.author, "Science desk");
        assert!(
            detail.sources.is_empty() && detail.episodes.is_empty() && detail.related.is_empty()
        );
        assert!(detail.poster.is_empty() && detail.id.is_empty());
        let blocks = detail.article_blocks.unwrap();
        assert_eq!(
            blocks.iter().map(|b| b.kind).collect::<Vec<_>>(),
            [
                BlockKind::Heading,
                BlockKind::Paragraph,
                BlockKind::Quote,
                BlockKind::ListItem
            ]
        );
        assert_eq!(blocks[1].text, "We saw a rare visitor.");
        assert!(!blocks.iter().any(|b| b.text.contains("Unrelated")));
    }
}

#[test]
fn article_sources_cannot_claim_media_or_use_untyped_routes() {
    let original: serde_json::Value = serde_json::from_str(HTML).unwrap();
    for (field, replacement) in [
        (
            "catalog_detail_v1",
            json!({"id":"article_detail","title":"Article","direct_play":true}),
        ),
        ("catalog_detail_v1", json!(null)),
        ("media_hosts", json!(["example.invalid"])),
        (
            "article_body_v1",
            json!({"format":"article_json1","blocks":"/article/blocks"}),
        ),
        (
            "article_body_v1",
            json!({"format":"article_html1","body_id":"#entry"}),
        ),
        ("card_id_attribute", json!(null)),
    ] {
        let mut draft = original.clone();
        draft["site"][field] = replacement;
        assert!(
            plugin::import_manifest(&serde_json::to_vec(&draft).unwrap()).is_err(),
            "{field}"
        );
    }
    let mut draft = original.clone();
    draft["permissions"] = json!(["network:example.invalid", "media:example.invalid"]);
    assert!(plugin::import_manifest(&serde_json::to_vec(&draft).unwrap()).is_err());
    let mut draft = original;
    draft["site"]["selectors"]["playerSource"] = json!({"selector":"source","extract":"attr:src"});
    assert!(plugin::import_manifest(&serde_json::to_vec(&draft).unwrap()).is_err());
}

#[test]
fn article_rejects_invalid_body_instead_of_publishing_partial_detail() {
    let html = plugin::import_manifest(HTML.as_bytes()).unwrap();
    for body in [
        "<h1>Title</h1><article id='entry'><script>invalid</script></article>".into(),
        format!("{HTML_DETAIL}<article id='entry'><p>duplicate</p></article>"),
        format!(
            "{HTML_DETAIL}{}",
            " ".repeat(parse::article::DOCUMENT_BYTES)
        ),
    ] {
        assert!(parse::parse_detail(&body, &html.manifest).is_err());
    }
    let jp = plugin::import_manifest(JSON.as_bytes()).unwrap();
    let mut body: serde_json::Value = serde_json::from_str(JSON_DETAIL).unwrap();
    body["article"]["blocks"][3]["url"] = json!("https://example.invalid/hidden");
    assert!(parse::parse_detail(&body.to_string(), &jp.manifest).is_err());
}

#[test]
fn feed_is_home_only_and_keeps_details_in_their_declared_format() {
    let manifest = include_bytes!("../../examples/plugins/article-feed.json");
    let plugin = plugin::import_manifest(manifest).unwrap();
    for feed in [
        include_str!("../../examples/fixtures/article/catalog.rss.xml"),
        include_str!("../../examples/fixtures/article/catalog.atom.xml"),
    ] {
        let home = parse::parse_home(feed, &plugin.manifest).unwrap();
        assert_eq!(
            home.cards
                .iter()
                .map(|card| card.id.as_str())
                .collect::<Vec<_>>(),
            ["entry-1", "entry-2"]
        );
        assert!(home.cards.iter().all(|card| card.thumb.is_empty()));
    }
    let article = parse::parse_detail(HTML_DETAIL, &plugin.manifest).unwrap();
    assert_eq!(article.article_blocks.unwrap().len(), 4);
    let search = include_str!("../../examples/fixtures/article/listing.html");
    assert_eq!(
        parse::parse_listing(search, &plugin.manifest)
            .unwrap()
            .len(),
        1
    );

    let mut invalid: serde_json::Value = serde_json::from_slice(manifest).unwrap();
    invalid["site"]["feed_catalog_v1"]["path_prefix"] = json!("/unsafe/../");
    assert!(plugin::import_manifest(&serde_json::to_vec(&invalid).unwrap()).is_err());
    invalid["site"]["feed_catalog_v1"]["path_prefix"] = json!("/story/");
    invalid["site"]["domains"] = json!(["example.invalid", "second.invalid"]);
    invalid["permissions"] = json!(["network:example.invalid", "network:second.invalid"]);
    assert!(plugin::import_manifest(&serde_json::to_vec(&invalid).unwrap()).is_err());
}
