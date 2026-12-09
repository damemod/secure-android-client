use serde_json::{json, Value};
use std::{fs, process::Command};

#[test]
fn related_fixture_diagnostics_use_source_rules_and_report_only_counts() {
    let dir = std::env::temp_dir().join(format!("related-authoring-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let manifest_path = dir.join("source.json");
    let response_path = dir.join("document.json");
    let mut manifest: Value =
        serde_json::from_str(include_str!("fixtures/playback_p0/current/manifest.json")).unwrap();
    manifest["site"]["endpoints"]["related"] = json!("https://{domain}/related?work={id}");
    fs::write(&manifest_path, manifest.to_string()).unwrap();
    let body = json!({"data":{"items":[
        {"id":"work-a", "title":"private current"},
        {"id":"work-b", "title":"private result"},
        {"id":"work-b", "title":"duplicate"},
        {"id":"bad/path", "title":"invalid"},
        {"id":"bad id", "title":"invalid"}
    ]}});
    fs::write(&response_path, body.to_string()).unwrap();
    let invoke = |origin: &str| {
        Command::new(env!("CARGO_BIN_EXE_plugin-check"))
            .arg(&manifest_path)
            .arg("related")
            .arg(&response_path)
            .arg(origin)
            .output()
            .unwrap()
    };
    let result = invoke("work-a");
    assert!(result.status.success());
    assert!(result.stderr.is_empty());
    assert_eq!(
        serde_json::from_slice::<Value>(&result.stdout).unwrap(),
        json!({
            "parsed": 4, "invalid_ids": 2, "current_work": 1, "eligible": 1
        })
    );
    assert!(!String::from_utf8_lossy(&result.stdout).contains("private"));
    assert!(!String::from_utf8_lossy(&result.stdout).contains("work-"));
    for invalid in ["", "bad/path", "中", &"a".repeat(129)] {
        let result = invoke(invalid);
        assert_eq!(result.status.code(), Some(2));
        assert!(result.stdout.is_empty());
        assert!(!String::from_utf8_lossy(&result.stderr).contains(invalid) || invalid.is_empty());
    }
    fs::write(&response_path, "{").unwrap();
    assert_eq!(invoke("work-a").status.code(), Some(2));
    manifest["site"]["endpoints"]
        .as_object_mut()
        .unwrap()
        .remove("related");
    fs::write(&manifest_path, manifest.to_string()).unwrap();
    assert_eq!(invoke("work-a").status.code(), Some(2));

    let mut html: Value =
        serde_json::from_str(include_str!("../../examples/plugins/site-template.json")).unwrap();
    html["site"]["endpoints"]["related"] = json!("https://{domain}/related?work={id}");
    html["site"]["card_id_attribute"] = json!("data-id");
    fs::write(&manifest_path, html.to_string()).unwrap();
    fs::write(&response_path, r#"<div class="video-item" data-id="work-a"><b class="title">Current</b></div><div class="video-item" data-id="work-b"><b class="title">Other</b></div><div class="video-item" data-id="bad/path"><b class="title">Invalid</b></div>"#).unwrap();
    let result = invoke("work-a");
    assert!(result.status.success());
    assert_eq!(
        serde_json::from_slice::<Value>(&result.stdout).unwrap(),
        json!({
            "parsed": 2, "invalid_ids": 0, "current_work": 1, "eligible": 1
        })
    );
    fs::remove_dir_all(dir).unwrap();
}
