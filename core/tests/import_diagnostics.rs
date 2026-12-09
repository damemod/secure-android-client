use secure_core::plugin::{diagnose_import, MANIFEST_BYTES};
use serde_json::{json, Value};
use std::{fs, process::Command};

#[test]
fn cli_reports_only_native_schema_locations_and_stable_rules() {
    let path = std::env::temp_dir().join(format!("plugin-diag-{}", std::process::id()));
    fs::create_dir(&path).unwrap();
    let input = path.join("private-file-marker");
    let feature = include_str!("../../examples/plugins/title-sort.json");
    let site = include_str!("../../examples/plugins/site-template.json");
    let cases = [
        ("{".to_string(), "invalid_json", ""),
        (
            site.replacen('{', r#"{"theme":{"palette":"forest"},"#, 1),
            "unexpected_descriptor",
            "/theme",
        ),
        (
            feature.replacen(
                '{',
                r#"{"presentation":{"layout":"list","metadata":"sheet"},"#,
                1,
            ),
            "unexpected_descriptor",
            "/presentation",
        ),
        (
            site.replace(r#""schema": "1""#, r#""schema": "2""#),
            "unsupported_schema",
            "/schema",
        ),
        (
            feature.replace("\"schema\":", "\"private-marker\": true, \"schema\":"),
            "unknown_field",
            "",
        ),
        (
            feature.replace("\"label\":", "\"private-marker\": true, \"label\":"),
            "unknown_field",
            "",
        ),
        (
            feature.replace("\"by\":", r#""b\u0079":"private-marker", "by":"#),
            "duplicate_field",
            "",
        ),
        (
            feature.replace("\"sort\"", "\"private-marker\""),
            "unknown_extension",
            "/feature/extension_point",
        ),
        (
            feature.replace("\"by\": \"title\"", "\"by\": \"private-marker\""),
            "invalid_configuration",
            "/feature/config",
        ),
        (
            site.replace("network:", "media:"),
            "permission_mismatch",
            "/permissions",
        ),
        (" ".repeat(MANIFEST_BYTES + 1), "manifest_too_large", ""),
    ];
    for (raw, rule, path) in cases {
        fs::write(&input, &raw).unwrap();
        let result = Command::new(env!("CARGO_BIN_EXE_plugin-check"))
            .arg("validate")
            .arg(&input)
            .output()
            .unwrap();
        assert_eq!(result.status.code(), Some(2));
        assert!(result.stderr.is_empty());
        let public: Value = serde_json::from_slice(&result.stdout).unwrap();
        assert_eq!(public, json!(diagnose_import(raw.as_bytes()).unwrap_err()));
        assert_eq!(public["rule"], rule);
        assert_eq!(public["path"], path);
        assert!(!public.to_string().contains("private"));
    }
    fs::remove_dir_all(path).unwrap();
}
