#![cfg(feature = "authoring-schema")]

use secure_core::plugin::{compile_intent, import_manifest};
use serde_json::{json, Value};
use std::process::Command;

#[test]
fn compile_bundled_intents_to_deterministic_importable_local_features() {
    for point in ["sort", "filter"] {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join(format!("../examples/intents/{point}.json"));
        let run = || {
            Command::new(env!("CARGO_BIN_EXE_plugin-check"))
                .arg("compile-intent")
                .arg(&path)
                .output()
                .unwrap()
        };
        let result = run();
        assert!(result.status.success());
        assert_eq!(run().stdout, result.stdout);
        let manifest = import_manifest(&result.stdout).unwrap().manifest;
        assert!(manifest.permissions.is_empty());
        assert!(manifest.site.is_none());
        let spec = manifest.feature.unwrap();
        assert_eq!(spec.extension_point, point);
        assert!(spec.mount.is_none());
        let compiled = serde_json::to_value(spec.config).unwrap();
        let intent: Value = serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
        assert_eq!(compiled, intent["action"][point]);
    }
}

#[test]
fn reject_unknown_extra_missing_and_ambiguous_operands() {
    let base: Value =
        serde_json::from_str(include_str!("../../examples/intents/sort.json")).unwrap();
    for action in [
        json!({"fetch":{"url":"private-marker"}}),
        json!({"sort":{"by":"unknown","order":"asc"}}),
        json!({"sort":{"by":"title","order":"asc","extra":true}}),
        json!({"sort":{"by":"title"}}),
        json!({"sort":{"by":"title","order":"asc"},"filter":{"key":"badges","mode":"exclude","contains":"x"}}),
        json!({"filter":{"key":"badges","mode":"exclude","contains":" "}}),
    ] {
        let mut source = base.clone();
        source["action"] = action;
        assert!(compile_intent(&serde_json::to_vec(&source).unwrap()).is_err());
    }
    for patch in [json!({"id":"invalid id"}), json!({"permissions":[]})] {
        let mut source = base.clone();
        source
            .as_object_mut()
            .unwrap()
            .extend(patch.as_object().unwrap().clone());
        assert!(compile_intent(&serde_json::to_vec(&source).unwrap()).is_err());
    }
}

#[test]
fn schema_html_attributes_match_runtime_importer() {
    let schema = secure_core::plugin::authoring_schema();
    let id_rule =
        &schema["$defs"]["SiteSpec"]["properties"]["card_id_attribute"]["allOf"][0]["then"];
    let id_grammar = regex::Regex::new(id_rule["pattern"].as_str().unwrap()).unwrap();
    let prefix = regex::Regex::new(id_rule["anyOf"][1]["pattern"].as_str().unwrap()).unwrap();
    let id_name = id_rule["anyOf"][0]["const"].as_str().unwrap();
    let id_forbidden = regex::Regex::new(id_rule["not"]["pattern"].as_str().unwrap()).unwrap();
    let extract_pattern = schema["$defs"]["SiteSpec"]["allOf"]
        .as_array()
        .unwrap()
        .iter()
        .find_map(|c| {
            c.pointer("/else/properties/selectors/additionalProperties/properties/extract/pattern")
        })
        .unwrap()
        .as_str()
        .unwrap();
    let extract = regex::Regex::new(extract_pattern).unwrap();
    let extract_forbidden = schema["$defs"]["SiteSpec"]["allOf"]
        .as_array()
        .unwrap()
        .iter()
        .find_map(|c| {
            c.pointer(
                "/else/properties/selectors/additionalProperties/properties/extract/not/pattern",
            )
        })
        .unwrap()
        .as_str()
        .unwrap();
    let extract_forbidden = regex::Regex::new(extract_forbidden).unwrap();
    let original: Value =
        serde_json::from_slice(include_bytes!("../../examples/plugins/site-template.json"))
            .unwrap();
    for value in [
        "",
        "id",
        "data-",
        "data-abc",
        "class",
        "ID",
        "data-foo_",
        "data-foo\n",
        "data-0123456789012345678901234567",
    ] {
        let mut manifest = original.clone();
        manifest["site"]["card_id_attribute"] = value.into();
        let accepted = import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_ok();
        assert_eq!(
            id_grammar.is_match(value)
                && !id_forbidden.is_match(value)
                && (value == id_name || prefix.is_match(value)),
            accepted,
            "id {value:?}"
        );
    }
    for value in [
        "text",
        "attr:id",
        "attr:data-pic",
        "attr:",
        "attr:UPPER",
        "",
        "js",
        "attr:has_space",
        "text\n",
    ] {
        let mut manifest = original.clone();
        manifest["site"]["selectors"]["cardTitle"]["extract"] = value.into();
        let accepted = import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_ok();
        assert_eq!(
            extract.is_match(value) && !extract_forbidden.is_match(value),
            accepted,
            "extract {value:?}"
        );
    }
}

#[test]
fn schema_endpoint_scheme_matches_importer() {
    let schema = secure_core::plugin::authoring_schema();
    let pattern = schema["$defs"]["SiteSpec"]["properties"]["endpoints"]["additionalProperties"]
        ["pattern"]
        .as_str()
        .unwrap();
    let pattern = regex::Regex::new(pattern).unwrap();
    let source: Value =
        serde_json::from_slice(include_bytes!("../../examples/plugins/site-template.json"))
            .unwrap();
    for scheme in ["https://", "http://", "HTTPS://", "ftp://", ""] {
        let endpoint = format!("{scheme}{{domain}}/home");
        let mut manifest = source.clone();
        manifest["site"]["endpoints"]["home"] = endpoint.as_str().into();
        let accepted = import_manifest(&serde_json::to_vec(&manifest).unwrap()).is_ok();
        assert_eq!(
            pattern.is_match(&endpoint),
            accepted,
            "endpoint {endpoint:?}"
        );
    }
}
