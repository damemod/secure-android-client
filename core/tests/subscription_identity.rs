use secure_core::{model::Settings, storage};

struct TestRoot(std::path::PathBuf);

impl Drop for TestRoot {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

#[test]
fn legacy_subscription_stays_unbound_and_round_trips_through_settings_storage() {
    let path = std::env::temp_dir().join(format!("subscription-identity-{}", std::process::id()));
    std::fs::create_dir(&path).unwrap();
    let root = TestRoot(path);
    let legacy = r#"{"subscriptions":[{"source_id":"site.one","kind":"tag","name":"Art"}]}"#;
    std::fs::write(root.0.join("settings.json"), legacy).unwrap();
    let mut settings = storage::load_settings(&root.0).unwrap();
    assert_eq!(settings.subscriptions.len(), 1);
    assert_eq!(settings.subscriptions[0].source_installation_id, "");
    assert_eq!(settings.subscriptions[0].source_checksum, "");
    settings.subscriptions[0].source_installation_id = "installation-1".into();
    settings.subscriptions[0].source_checksum = "digest-1".into();
    storage::save_settings(&root.0, &settings).unwrap();
    assert_eq!(storage::load_settings(&root.0).unwrap(), settings);
    let bytes = std::fs::read(root.0.join("settings.json")).unwrap();
    let loaded: Settings = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(
        loaded.subscriptions[0].source_installation_id,
        "installation-1"
    );
    assert_eq!(loaded.subscriptions[0].source_checksum, "digest-1");
}
