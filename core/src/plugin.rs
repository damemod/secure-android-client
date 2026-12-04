//! Declarative plugin validation. Plugins are data, never code. The validator
//! is deliberately strict: any field outside the documented grammar is a hard
//! rejection, so a plugin cannot smuggle behaviour through an unused field.

use crate::error::{CoreError, Result};
use crate::model::{InstalledPlugin, PluginKind, PluginManifest};
use crate::sanitize::{clean_text, valid_host};
use regex::Regex;
use sha2::{Digest, Sha256};
use std::sync::OnceLock;

fn id_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^[a-z0-9][a-z0-9._-]{2,79}$").unwrap())
}

fn version_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^\d{1,5}\.\d{1,5}\.\d{1,5}$").unwrap())
}

fn attr_name_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^[a-z][a-z0-9-]{0,31}$").unwrap())
}

fn endpoint_key_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"^(home|search|detail)$").unwrap())
}

fn placeholder_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\{(domain|query|page|id)\}").unwrap())
}

/// Validate the restricted CSS subset: tag names, `.class`, `#id`, and
/// `[attr]` / `[attr="value"]` only. Everything that could select outside a
/// subtree or invoke scripting is rejected.
pub fn validate_selector(sel: &str) -> Result<()> {
    if sel.is_empty() || sel.len() > 160 {
        return Err(CoreError::PluginInvalid("selector length".into()));
    }
    // Reject the dangerous syntax up front with explicit reasons.
    for ch in [
        '*', '>', '+', '~', ',', ':', '(', ')', '\'', '\\', ' ', '\t', '\n',
    ] {
        if sel.contains(ch) {
            return Err(CoreError::PluginInvalid(format!(
                "selector contains disallowed character: {ch:?}"
            )));
        }
    }
    for op in ["~=", "^=", "$=", "*=", "|="] {
        if sel.contains(op) {
            return Err(CoreError::PluginInvalid("attribute operator".into()));
        }
    }
    // Compound grammar: optional tag, then zero or more .class/#id/[attr].
    let tag = r"[a-z][a-z0-9-]{0,31}";
    let class = r"\.[a-z_][a-z0-9_-]{0,63}";
    let id = r"#[a-z_][a-z0-9_-]{0,63}";
    let attr = r"\[[a-z][a-z0-9-]{0,31}(=[a-z0-9_-]{1,64})?\]";
    static GRAMMAR: OnceLock<Regex> = OnceLock::new();
    let grammar = GRAMMAR
        .get_or_init(|| Regex::new(&format!("^({tag}|({tag})?({class}|{id}|{attr})+)$")).unwrap());
    if !grammar.is_match(sel) {
        return Err(CoreError::PluginInvalid(format!(
            "selector outside allowed subset: {sel}"
        )));
    }
    Ok(())
}

fn validate_extract(extract: &str) -> Result<()> {
    if extract == "text" {
        return Ok(());
    }
    if let Some(name) = extract.strip_prefix("attr:") {
        if attr_name_re().is_match(name) {
            return Ok(());
        }
    }
    Err(CoreError::PluginInvalid(format!(
        "invalid extract: {extract}"
    )))
}

/// A bounded JSON Pointer addresses data only; it cannot execute expressions.
fn validate_json_pointer(pointer: &str) -> Result<()> {
    if pointer.len() > 160
        || (!pointer.is_empty() && !pointer.starts_with('/'))
        || pointer.bytes().filter(|&b| b == b'/').count() > 16
        || pointer.chars().any(char::is_control)
    {
        return Err(CoreError::PluginInvalid("invalid JSON pointer".into()));
    }
    let mut bytes = pointer.bytes();
    while let Some(byte) = bytes.next() {
        if byte == b'~' && !matches!(bytes.next(), Some(b'0' | b'1')) {
            return Err(CoreError::PluginInvalid(
                "invalid JSON pointer escape".into(),
            ));
        }
    }
    Ok(())
}

/// Validate a manifest before any part of it reaches the runtime.
pub fn validate_manifest(m: &PluginManifest) -> Result<()> {
    if m.schema != "1" {
        return Err(CoreError::PluginInvalid("unsupported schema".into()));
    }
    if !id_re().is_match(&m.id) {
        return Err(CoreError::PluginInvalid("invalid id".into()));
    }
    if m.name.is_empty() || m.name.chars().count() > 80 {
        return Err(CoreError::PluginInvalid("invalid name".into()));
    }
    if !version_re().is_match(&m.version) {
        return Err(CoreError::PluginInvalid("invalid version".into()));
    }
    let mut declared_network: Vec<&str> = Vec::new();
    let mut declared_media: Vec<&str> = Vec::new();
    for p in &m.permissions {
        if let Some(host) = p.strip_prefix("network:") {
            if !valid_host(host) {
                return Err(CoreError::PluginInvalid(
                    "invalid network permission".into(),
                ));
            }
            declared_network.push(host);
        } else if let Some(host) = p.strip_prefix("media:") {
            if !valid_host(host) {
                return Err(CoreError::PluginInvalid("invalid media permission".into()));
            }
            declared_media.push(host);
        } else if p != "storage:local" {
            return Err(CoreError::PluginInvalid(format!("unknown permission: {p}")));
        }
    }

    match m.kind {
        PluginKind::Site => {
            let site = m
                .site
                .as_ref()
                .ok_or_else(|| CoreError::PluginInvalid("site spec missing".into()))?;
            if m.feature.is_some() {
                return Err(CoreError::PluginInvalid(
                    "site plugin has feature spec".into(),
                ));
            }
            if !["html", "json"].contains(&site.document_format.as_str()) {
                return Err(CoreError::PluginInvalid("unknown document format".into()));
            }
            if site.domains.is_empty() || site.domains.len() > 8 {
                return Err(CoreError::PluginInvalid("domain count".into()));
            }
            for d in &site.domains {
                if !valid_host(d) {
                    return Err(CoreError::PluginInvalid(format!("invalid domain: {d}")));
                }
                if !declared_network.contains(&d.as_str()) {
                    return Err(CoreError::PluginInvalid(format!(
                        "domain not declared in permissions: {d}"
                    )));
                }
            }
            // A plugin declaring a player source must declare where media may
            // come from; otherwise any https URL could be injected as a source.
            if site.selectors.contains_key("playerSource") && site.media_hosts.is_empty() {
                return Err(CoreError::PluginInvalid("media hosts missing".into()));
            }
            for h in &site.media_hosts {
                if !valid_host(h) {
                    return Err(CoreError::PluginInvalid(format!("invalid media host: {h}")));
                }
                if !declared_media.contains(&h.as_str()) {
                    return Err(CoreError::PluginInvalid(format!(
                        "media host not declared in permissions: {h}"
                    )));
                }
            }
            if site.endpoints.is_empty() || site.endpoints.len() > 16 {
                return Err(CoreError::PluginInvalid("endpoint count".into()));
            }
            for (key, tmpl) in &site.endpoints {
                if !endpoint_key_re().is_match(key) {
                    return Err(CoreError::PluginInvalid("unknown endpoint".into()));
                }
                validate_endpoint(tmpl, &site.domains)?;
            }
            for (key, rule) in &site.selectors {
                if key.is_empty() || key.len() > 64 {
                    return Err(CoreError::PluginInvalid("selector key".into()));
                }
                if site.document_format == "json" {
                    validate_json_pointer(&rule.selector)?;
                    if rule.extract != "text" {
                        return Err(CoreError::PluginInvalid(
                            "JSON extraction must be text".into(),
                        ));
                    }
                } else {
                    validate_selector(&rule.selector)?;
                    validate_extract(&rule.extract)?;
                }
            }
            let required: &[&str] = if site.document_format == "json" {
                &[
                    "card",
                    "cardTitle",
                    "cardId",
                    "detailTitle",
                    "playerSource",
                    "playerUrl",
                ]
            } else {
                &[
                    "card",
                    "cardTitle",
                    "cardLink",
                    "detailTitle",
                    "playerSource",
                ]
            };
            for &required in required {
                if !site.selectors.contains_key(required) {
                    return Err(CoreError::PluginInvalid(format!(
                        "missing required selector: {required}"
                    )));
                }
            }
        }
        PluginKind::Feature => {
            if !declared_network.is_empty() || !declared_media.is_empty() {
                return Err(CoreError::PluginInvalid(
                    "feature plugins cannot declare network or media access".into(),
                ));
            }
            let feature = m
                .feature
                .as_ref()
                .ok_or_else(|| CoreError::PluginInvalid("feature spec missing".into()))?;
            if m.site.is_some() {
                return Err(CoreError::PluginInvalid(
                    "feature plugin has site spec".into(),
                ));
            }
            if ![
                "sort",
                "filter",
                "duration_range",
                "home_shortcut",
                "theme",
                "metadata",
            ]
            .contains(&feature.extension_point.as_str())
            {
                return Err(CoreError::PluginInvalid("unknown extension point".into()));
            }
            if feature.label.is_empty() || feature.label.chars().count() > 40 {
                return Err(CoreError::PluginInvalid("invalid feature label".into()));
            }
            if feature.config.len() > 16 {
                return Err(CoreError::PluginInvalid("too many config keys".into()));
            }
            // Config keys and values are attacker-controlled and may be shown
            // in a future feature UI. Restrict the grammar and bound lengths
            // now so no new sink can be introduced without validation.
            for (key, value) in &feature.config {
                if !attr_name_re().is_match(key) || key.len() > 64 || value.chars().count() > 200 {
                    return Err(CoreError::PluginInvalid("invalid config entry".into()));
                }
            }
        }
    }
    Ok(())
}

fn validate_endpoint(template: &str, domains: &[String]) -> Result<()> {
    if template.len() > 512 {
        return Err(CoreError::PluginInvalid("endpoint too long".into()));
    }
    let rest = template
        .strip_prefix("https://")
        .ok_or_else(|| CoreError::PluginInvalid("endpoint not https".into()))?;
    if rest.contains('\\') || rest.chars().any(|ch| ch.is_control() || ch.is_whitespace()) {
        return Err(CoreError::PluginInvalid(
            "invalid endpoint character".into(),
        ));
    }
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    if authority.is_empty()
        || authority.contains('@')
        || authority.contains(['{', '}']) && authority != "{domain}"
    {
        return Err(CoreError::PluginInvalid(
            "invalid endpoint authority".into(),
        ));
    }
    let concrete = placeholder_re().replace_all(template, |caps: &regex::Captures| {
        if &caps[1] == "domain" {
            domains[0].as_str()
        } else {
            "placeholder"
        }
    });
    if concrete.contains(['{', '}']) {
        return Err(CoreError::PluginInvalid(
            "unknown endpoint placeholder".into(),
        ));
    }
    // Reuse the same HTTPS, host, credentials, port and fragment checks as fetch.
    crate::net::assert_allowlisted(&concrete, domains)
        .map(|_| ())
        .map_err(|err| CoreError::PluginInvalid(format!("endpoint: {err}")))
}

fn validate_new_feature_config(m: &PluginManifest) -> Result<()> {
    let Some(feature) = &m.feature else {
        return Ok(());
    };
    let cfg = &feature.config;
    let choice = |key, choices: &[&str], optional| match cfg.get(key) {
        Some(value) => choices
            .iter()
            .any(|choice| value.eq_ignore_ascii_case(choice)),
        None => optional,
    };
    let known_keys = |allowed: &[&str]| cfg.keys().all(|key| allowed.contains(&key.as_str()));
    let valid = match feature.extension_point.as_str() {
        "sort" => {
            known_keys(&["by", "order"])
                && choice("by", &["title", "duration", "author"], false)
                && choice("order", &["asc", "desc"], true)
        }
        "filter" => {
            known_keys(&["key", "contains", "mode"])
                && choice("key", &["title", "duration", "badges", "author"], false)
                && cfg.get("contains").is_some_and(|value| !value.is_empty())
                && choice("mode", &["include", "exclude"], true)
        }
        "duration_range" => {
            let parse_bound = |key: &str| {
                cfg.get(key).and_then(|value| {
                    (value.len() <= 10
                        && !value.is_empty()
                        && value.bytes().all(|b| b.is_ascii_digit()))
                    .then(|| value.parse::<u32>().ok())
                    .flatten()
                })
            };
            let min = parse_bound("min-seconds");
            let max = parse_bound("max-seconds");
            known_keys(&["min-seconds", "max-seconds", "include-unknown"])
                && (min.is_some() || max.is_some())
                && (!cfg.contains_key("min-seconds") || min.is_some())
                && (!cfg.contains_key("max-seconds") || max.is_some())
                && min.unwrap_or(0) <= max.unwrap_or(u32::MAX)
                && choice("include-unknown", &["true", "false"], true)
        }
        "home_shortcut" => {
            known_keys(&["query"])
                && cfg
                    .get("query")
                    .is_some_and(|value| !value.trim().is_empty() && value.chars().count() <= 40)
        }
        // Reserved descriptors have no execution path.
        _ => true,
    };
    if !valid {
        return Err(CoreError::PluginInvalid(format!(
            "invalid {} configuration",
            feature.extension_point
        )));
    }
    Ok(())
}

/// Compute a checksum over manifest bytes. Callers must pass the canonical
/// serialization of the sanitized, validated manifest so import and reload
/// hash identical bytes; hashing raw import text would differ on whitespace.
pub fn checksum(raw: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(raw);
    hex::encode(hasher.finalize())
}

/// Parse and validate in one step. Returns the manifest plus checksum.
pub fn import_manifest(raw: &[u8]) -> Result<InstalledPlugin> {
    if raw.len() > 256 * 1024 {
        return Err(CoreError::PluginInvalid(
            "manifest exceeds size limit".into(),
        ));
    }
    let mut manifest: PluginManifest = serde_json::from_slice(raw)?;
    // Sanitize every field that can reach the UI before it crosses JNI. A
    // plugin-controlled name with bidi/zero-width controls could otherwise
    // render as a fake system message in the plugin list.
    manifest.name = clean_text(&manifest.name, 80);
    manifest.description = clean_text(&manifest.description, 300);
    if let Some(feature) = manifest.feature.as_mut() {
        feature.label = clean_text(&feature.label, 40);
        for value in feature.config.values_mut() {
            *value = clean_text(value, 200);
        }
    }
    validate_manifest(&manifest)?;
    validate_new_feature_config(&manifest)?;
    // Hash the sanitized, canonical manifest, not the raw import text: reload
    // re-serializes the stored manifest, so both paths must hash the same bytes.
    let canonical = serde_json::to_vec(&manifest)?;
    Ok(InstalledPlugin {
        manifest,
        checksum: checksum(&canonical),
        domain_confirmed: false,
        enabled: false,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn site_json(domain: &str) -> String {
        format!(
            r#"{{
              "schema":"1","id":"com.example.provider.v1","name":"Example",
              "version":"1.0.0","kind":"site",
              "permissions":["network:{domain}","media:media.{domain}"],
              "site":{{
                "domains":["{domain}"],
                "media_hosts":["media.{domain}"],
                "endpoints":{{"home":"https://{{domain}}/"}},
                "selectors":{{
                  "card":{{"selector":".video-item","extract":"text","multiple":true}},
                  "cardTitle":{{"selector":".title","extract":"text","multiple":false}},
                  "cardLink":{{"selector":"a","extract":"attr:href","multiple":false}},
                  "detailTitle":{{"selector":"h1","extract":"text","multiple":false}},
                  "playerSource":{{"selector":"source","extract":"attr:src","multiple":true}}
                }}
              }}
            }}"#
        )
    }

    #[test]
    fn manifest_size_limit_applies_before_parsing() {
        let mut raw = site_json("example.invalid").into_bytes();
        raw.resize(256 * 1024, b' ');
        assert!(import_manifest(&raw).is_ok());
        raw.push(b' ');
        assert!(matches!(
            import_manifest(&raw),
            Err(CoreError::PluginInvalid(_))
        ));
    }

    #[test]
    fn valid_site_plugin_imports() {
        let plugin = import_manifest(site_json("example.invalid").as_bytes()).unwrap();
        assert_eq!(plugin.manifest.kind, PluginKind::Site);
        assert!(!plugin.domain_confirmed);
        assert!(!plugin.enabled);
        assert_eq!(plugin.checksum.len(), 64);
    }

    #[test]
    fn explicit_html_format_keeps_the_existing_canonical_checksum() {
        let implicit = site_json("example.invalid");
        let explicit = implicit.replace(
            "\"domains\":[",
            "\"document_format\":\"html\",\"domains\":[",
        );
        assert_eq!(
            import_manifest(implicit.as_bytes()).unwrap().checksum,
            import_manifest(explicit.as_bytes()).unwrap().checksum,
        );
    }

    #[test]
    fn undeclared_domain_is_rejected() {
        let raw = site_json("example.invalid")
            .replace("network:example.invalid", "network:other.invalid");
        assert!(import_manifest(raw.as_bytes()).is_err());
    }

    #[test]
    fn non_https_endpoint_is_rejected() {
        let raw = site_json("example.invalid").replace("https://{domain}/", "http://{domain}/");
        assert!(import_manifest(raw.as_bytes()).is_err());
    }

    #[test]
    fn selector_subset_is_enforced() {
        assert!(validate_selector(".video-item").is_ok());
        assert!(validate_selector("a[href]").is_ok());
        assert!(validate_selector("div#main").is_ok());
        assert!(validate_selector(".a > .b").is_err());
        assert!(validate_selector(".a:hover").is_err());
        assert!(validate_selector("*").is_err());
        assert!(validate_selector("a[href^=http]").is_err());
        assert!(validate_selector("a, b").is_err());
    }

    #[test]
    fn feature_plugin_imports() {
        let raw = r#"{
          "schema":"1","id":"com.example.sort.v1","name":"Sort","version":"1.0.0",
          "kind":"feature","feature":{"extension_point":"sort","label":"By title","config":{"by":"title"}}
        }"#;
        let plugin = import_manifest(raw.as_bytes()).unwrap();
        assert_eq!(plugin.manifest.kind, PluginKind::Feature);
    }

    #[test]
    fn local_author_and_duration_range_rules_are_strictly_validated() {
        let manifest = |point: &str, config: serde_json::Value| {
            serde_json::json!({
                "schema": "1", "id": "com.example.rule", "name": "Rule",
                "version": "1.0.0", "kind": "feature", "permissions": [],
                "feature": {"extension_point": point, "label": "Rule", "config": config}
            })
        };
        for (point, config) in [
            ("sort", serde_json::json!({"by":"author"})),
            (
                "filter",
                serde_json::json!({"key":"author", "contains":"Alice"}),
            ),
            (
                "duration_range",
                serde_json::json!({"min-seconds":"600", "max-seconds":"1800"}),
            ),
            (
                "duration_range",
                serde_json::json!({"max-seconds":"4294967295", "include-unknown":"true"}),
            ),
            ("home_shortcut", serde_json::json!({"query":"science"})),
        ] {
            assert!(
                import_manifest(&serde_json::to_vec(&manifest(point, config)).unwrap()).is_ok()
            );
        }
        for config in [
            serde_json::json!({}),
            serde_json::json!({"min-seconds":"1801", "max-seconds":"1800"}),
            serde_json::json!({"min-seconds":"4294967296"}),
            serde_json::json!({"min-seconds":"+1"}),
            serde_json::json!({"min-seconds":"1", "include-unknown":"maybe"}),
            serde_json::json!({"min-seconds":"1", "unexpected":"x"}),
        ] {
            assert!(import_manifest(
                &serde_json::to_vec(&manifest("duration_range", config)).unwrap()
            )
            .is_err());
        }
        for config in [
            serde_json::json!({}),
            serde_json::json!({"query":" "}),
            serde_json::json!({"query":"x".repeat(41)}),
            serde_json::json!({"query":"safe", "url":"https://other.invalid"}),
        ] {
            assert!(import_manifest(
                &serde_json::to_vec(&manifest("home_shortcut", config)).unwrap()
            )
            .is_err());
        }
        let mut shortcut = manifest("home_shortcut", serde_json::json!({"query":"science"}));
        shortcut["permissions"] = serde_json::json!(["network:example.invalid"]);
        assert!(import_manifest(&serde_json::to_vec(&shortcut).unwrap()).is_err());
    }

    #[test]
    fn description_is_sanitized_before_import() {
        // clean_text folds whitespace and strips control chars; verify the
        // sanitized value is written back instead of discarded.
        let raw = site_json("example.invalid").replace(
            "\"name\":\"Example\"",
            "\"name\":\"Example\",\"description\":\"line1\\n\\u0001line2   tail\"",
        );
        let plugin = import_manifest(raw.as_bytes()).unwrap();
        assert_eq!(plugin.manifest.description, "line1 line2 tail");
    }

    #[test]
    fn checksum_is_stable_across_whitespace_but_changes_with_content() {
        // Checksum must describe the manifest content, not its import bytes:
        // load_plugins re-serializes the stored manifest, so two imports that
        // differ only in formatting must yield the same checksum.
        let compact: String = site_json("example.invalid")
            .chars()
            .filter(|c| !c.is_whitespace())
            .collect();
        let spaced = site_json("example.invalid");
        let a = import_manifest(compact.as_bytes()).unwrap();
        let b = import_manifest(spaced.as_bytes()).unwrap();
        assert_eq!(a.manifest, b.manifest, "same semantics after sanitize");
        assert_eq!(a.checksum, b.checksum, "checksum ignores import whitespace");
        assert_eq!(
            a.checksum,
            checksum(&serde_json::to_vec(&a.manifest).unwrap()),
            "checksum matches canonical reload bytes"
        );

        // A content change must change the checksum, otherwise reload would
        // accept a tampered manifest whose checksum field was left intact.
        let changed = import_manifest(
            site_json("example.invalid")
                .replace("\"name\":\"Example\"", "\"name\":\"Changed\"")
                .as_bytes(),
        )
        .unwrap();
        assert_ne!(
            a.checksum, changed.checksum,
            "content change alters checksum"
        );
    }

    #[test]
    fn unknown_fields_are_rejected() {
        let raw = site_json("example.invalid")
            .replace("\"schema\":\"1\"", "\"schema\":\"1\",\"surprise\":true");
        assert!(import_manifest(raw.as_bytes()).is_err());
    }

    #[test]
    fn unknown_permission_is_rejected() {
        let raw = site_json("example.invalid").replace("network:example.invalid", "root:all");
        assert!(import_manifest(raw.as_bytes()).is_err());
    }
}
