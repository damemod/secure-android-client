use secure_core::bridge::build_relay_url;
use secure_core::model::Settings;
use serde_json::json;
use std::borrow::Cow::Borrowed;
use url::Url;

#[test]
fn sparse_settings_preserve_explicit_values_and_default_omitted_fields() {
    // A client that omits defaults can send only the user's overrides.
    let settings: Settings = serde_json::from_value(json!({
        "quality": 1080,
        "hide_watched": false,
        "bridge_url": "https://relay.example.invalid/fetch?url=",
        "connection_mode": "relay",
        "confirmed_domains": ["media.example.invalid"],
        "show_images": true
    }))
    .unwrap();

    assert_eq!(settings.quality, 1080);
    assert!(!settings.hide_watched);
    assert_eq!(
        settings.bridge_url,
        "https://relay.example.invalid/fetch?url="
    );
    assert_eq!(settings.connection_mode, "relay");
    assert!(serde_json::to_value(&settings)
        .unwrap()
        .get("confirmed_domains")
        .is_none());
    assert!(settings.show_images);

    assert!(!settings.autoplay);
    assert!(settings.download_dir.is_empty());
    assert!(settings.enabled_plugins.is_empty());
    assert_eq!(settings.theme_mode, "system");
    assert_eq!(settings.palette, "dynamic");
    assert!(!settings.eye_comfort);
    assert!(settings.blocked_terms.is_empty());
}

#[test]
fn malformed_settings_values_are_not_treated_as_omitted() {
    for input in [
        json!({"quality": null}),
        json!({"hide_watched": "false"}),
        json!({"theme_mode": ["dark"]}),
    ] {
        assert!(
            serde_json::from_value::<Settings>(input.clone()).is_err(),
            "accepted malformed settings: {input}"
        );
    }
}

#[test]
fn relay_url_replaces_existing_target_without_changing_other_parameters() {
    let target = "https://media.example.invalid/watch?q=a%2Bb&label=日本語#part-2";
    for base in [
        "https://relay.example.invalid/fetch?mode=raw&url=previous&format=a%2Bb",
        "https://relay.example.invalid/fetch?mode=raw&url&format=a%2Bb",
    ] {
        let built = Url::parse(&build_relay_url(base, target).unwrap()).unwrap();
        assert_eq!(built.path(), "/fetch");
        assert_eq!(built.fragment(), None);
        assert_eq!(
            built.query_pairs().collect::<Vec<_>>(),
            [
                (Borrowed("mode"), Borrowed("raw")),
                (Borrowed("url"), Borrowed(target)),
                (Borrowed("format"), Borrowed("a+b"))
            ]
        );
    }
}

#[test]
fn relay_url_appends_target_when_only_similarly_named_parameters_exist() {
    let target = "https://media.example.invalid/video";
    let base = "https://relay.example.invalid/fetch?callback_url=original&url_mode=raw";
    let built = Url::parse(&build_relay_url(base, target).unwrap()).unwrap();

    assert_eq!(
        built.query_pairs().collect::<Vec<_>>(),
        [
            (Borrowed("callback_url"), Borrowed("original")),
            (Borrowed("url_mode"), Borrowed("raw")),
            (Borrowed("url"), Borrowed(target)),
        ]
    );
}

#[test]
fn blocked_terms_are_preserved_in_local_settings() {
    let settings: Settings =
        serde_json::from_value(json!({"blocked_terms": ["spoilers", "幕后"]})).unwrap();
    let restored =
        serde_json::from_slice::<Settings>(&serde_json::to_vec(&settings).unwrap()).unwrap();
    assert_eq!(restored.blocked_terms, ["spoilers", "幕后"]);
}

#[test]
fn old_card_and_detail_data_default_new_author_fields() {
    use secure_core::model::{Card, Detail};
    let card: Card = serde_json::from_value(json!({
        "id":"one", "title":"Title", "thumb":"", "duration":"", "badges":[]
    }))
    .unwrap();
    let detail: Detail = serde_json::from_value(json!({
        "id":"one", "title":"Title", "poster":"", "description":"",
        "sources":[], "tags":[], "related":[]
    }))
    .unwrap();
    assert!(card.author.is_empty());
    assert!(detail.author.is_empty());
}

#[test]
fn metadata_rules_and_subscriptions_round_trip_settings() {
    let settings: Settings = serde_json::from_value(json!({
        "blocked_tags": ["science"], "blocked_authors": ["alice"],
        "subscriptions": [{"source_id":"com.example.site", "kind":"tag", "name":"Science"}]
    }))
    .unwrap();
    let restored: Settings =
        serde_json::from_slice(&serde_json::to_vec(&settings).unwrap()).unwrap();
    assert_eq!(settings, restored);
    assert!(serde_json::from_value::<Settings>(json!({"subscriptions":"invalid"})).is_err());
}
