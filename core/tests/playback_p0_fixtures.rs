use secure_core::{
    parse::{parse_detail, parse_listing},
    plugin::import_manifest,
};

const MANIFEST: &[u8] = include_bytes!("fixtures/playback_p0/current/manifest.json");
const LISTING: &str = include_str!("fixtures/playback_p0/current/listing.json");
const DETAIL_A: &str = include_str!("fixtures/playback_p0/current/detail-a.json");
const DETAIL_B: &str = include_str!("fixtures/playback_p0/current/detail-b.json");
const SEARCH_B: &str = include_str!("fixtures/playback_p0/current/search-b.json");

#[test]
fn synthetic_listing_keeps_two_distinct_ids_and_skips_incomplete_rows() {
    let source = import_manifest(MANIFEST).unwrap();
    assert!(!source.enabled);
    assert!(!source.domain_confirmed);

    let cards = parse_listing(LISTING, &source.manifest).unwrap();
    assert_eq!(cards.len(), 2);
    assert_eq!(cards[0].id, "work-a");
    assert_eq!(cards[0].title, "Amber Skies");
    assert_eq!(cards[1].id, "work-b");
    assert_eq!(cards[1].title, "Blue Tides");
    assert_eq!(cards[1].author, "Bo Reed");
    assert_eq!(cards[1].badges, ["Oceans"]);
}

#[test]
fn same_response_recommendation_remains_a_title_and_search_resolves_the_work() {
    let source = import_manifest(MANIFEST).unwrap();
    let a = parse_detail(DETAIL_A, &source.manifest).unwrap();
    let b = parse_detail(DETAIL_B, &source.manifest).unwrap();
    assert_eq!(a.title, "Amber Skies");
    assert_eq!(a.author, "Ada Vale");
    assert_eq!(a.tags, ["Clouds"]);
    assert_eq!(b.title, "Blue Tides");
    assert_eq!(b.author, "Bo Reed");
    assert_eq!(b.tags, ["Oceans"]);
    assert_eq!(a.sources.len(), 1);
    assert_eq!(b.sources.len(), 1);
    assert!(a.sources[0].url.ends_with("/work-a.mp4"));
    assert!(b.sources[0].url.ends_with("/work-b.mp4"));

    let [label] = a.related.as_slice() else {
        panic!("expected one legacy recommendation label");
    };
    assert_eq!(label.title, "Blue Tides");
    assert_eq!(label.id, label.title);
    assert!(label.source_id.is_empty());
    assert!(b.related.is_empty());

    let found = parse_listing(SEARCH_B, &source.manifest).unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].title, label.title);
    assert_eq!(found[0].id, "work-b");
}
