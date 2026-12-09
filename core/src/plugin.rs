//! Declarative plugin validation. Plugins are data, never code. The validator
//! is deliberately strict: any field outside the documented grammar is a hard
//! rejection, so a plugin cannot smuggle behaviour through an unused field.

use crate::error::{CoreError, Result};
use crate::model::{InstalledPlugin, PluginKind, PluginManifest};
use crate::sanitize::{clean_text, valid_host};
use regex::Regex;
use sha2::{Digest, Sha256};
use std::borrow::Cow;
use std::sync::OnceLock;

const FEATURE_EXTENSION_POINTS: &[&str] = &[
    "category_map",
    "sort",
    "filter",
    "duration_range",
    "home_shortcut",
    "theme",
    "metadata",
];

const DOCUMENT_OPERATIONS: &[&str] = &["home", "search", "detail", "tag", "author", "related"];
const JSON_SELECTORS_REQUIRED: &[&str] = &[
    "card",
    "cardTitle",
    "cardId",
    "detailTitle",
    "playerSource",
    "playerUrl",
];
const HTML_SELECTORS_REQUIRED: &[&str] = &[
    "card",
    "cardTitle",
    "cardLink",
    "detailTitle",
    "playerSource",
];
const OPTIONAL_SELECTORS: &[&str] = &["cardThumb", "cardBadge", "cardDuration", "cardAuthor"];

// Share operand spellings between runtime configuration checks and the
// optional compiler; enabling authoring does not widen the import grammar.
macro_rules! operands {
    ($catalog:ident, $ty:ident, {$($variant:ident => $token:literal),+}) => {
        const $catalog: &[&str] = &[$($token),+];
        #[cfg(feature = "authoring-schema")]
        #[derive(serde::Deserialize, serde::Serialize)]
        enum $ty { $(#[serde(rename = $token)] $variant),+ }
    };
}
operands!(SORT_FIELDS, SortField, {Title => "title", Duration => "duration", Author => "author"});
operands!(SORT_ORDERS, SortOrder, {Ascending => "asc", Descending => "desc"});
operands!(FILTER_FIELDS, FilterField, {Title => "title", Duration => "duration", Badges => "badges", Author => "author"});
operands!(FILTER_MODES, FilterMode, {Include => "include", Exclude => "exclude"});

#[cfg(feature = "authoring-schema")]
mod intent;
#[cfg(feature = "authoring-schema")]
pub use intent::compile_intent;

const BOOLEAN_CHOICES: &[&str] = &["true", "false"];
const SORT_KEYS: &[&str] = &["by", "order"];
const FILTER_KEYS: &[&str] = &["key", "contains", "mode"];
const DURATION_KEYS: &[&str] = &["min-seconds", "max-seconds", "include-unknown"];
const CATEGORY_KEYS: &[&str] = &["from", "to"];
const SHORTCUT_KEYS: &[&str] = &["query"];

#[cfg(feature = "authoring-schema")]
pub(crate) fn feature_extension_point_schema(
    _: &mut schemars::SchemaGenerator,
) -> schemars::Schema {
    schemars::json_schema!({"type": "string", "enum": FEATURE_EXTENSION_POINTS})
}

#[cfg(feature = "authoring-schema")]
pub fn authoring_schema() -> serde_json::Value {
    use serde_json::{json, Map, Value};

    let generator = schemars::generate::SchemaSettings::draft2020_12()
        .for_deserialize()
        .into_generator();
    let generated = generator.into_root_schema_for::<PluginManifest>();
    let mut schema = serde_json::to_value(generated).expect("schema is serializable");
    schema["properties"]["id"]["pattern"] = json!(id_re().as_str());
    // JSON Schema regex uses ASCII digits, consistent with new authoring examples.
    // Legacy parser's Unicode support, duplicate keys and all semantics still
    // belong to the runtime importer.
    schema["properties"]["version"]["pattern"] = json!(r"^[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}$");
    let variants = [
        ("site", "site", "1", false),
        ("feature", "feature", "1", false),
        ("presentation", "presentation", "2", true),
        ("theme", "theme", "2", true),
    ];
    schema["oneOf"] = Value::Array(
        variants
            .iter()
            .map(|(kind, active, version, visual)| {
                let mut properties = Map::new();
                properties.insert("kind".into(), json!({"const": kind}));
                properties.insert("schema".into(), json!({"const": version}));
                for (_, block, _, _) in variants {
                    properties.insert(
                        block.into(),
                        json!({"type": if block == *active {"object"} else {"null"}}),
                    );
                }
                if *visual {
                    properties.insert("permissions".into(), json!({"maxItems": 0}));
                }
                json!({"required": [active], "properties": properties})
            })
            .collect(),
    );
    schema["$defs"]["FeatureSpec"]["allOf"] = feature_authoring_conditions();
    let detail_fields = &mut schema["$defs"]["PresentationSpec"]["properties"]["detail_fields"];
    detail_fields["minItems"] = json!(1);
    detail_fields["maxItems"] = json!(3);
    detail_fields["uniqueItems"] = json!(true);
    // Both authoring forms are alternative plans; null still means absent.
    schema["$defs"]["PresentationSpec"]["allOf"] = json!([{
        "if":{"required":["detail_layout"],"properties":{"detail_layout":{"type":"object"}}},
        "then":{"properties":{"detail_fields":{"type":"null"}}}
    },{
        "if":{"required":["detail_metadata_slot_v1"],"properties":{"detail_metadata_slot_v1":{"type":"object"}}},
        "then":{"properties":{"detail_fields":{"type":"null"},"detail_layout":{"type":"null"}}}
    }]);
    for variant in schema["$defs"]["DetailLayoutNode"]["oneOf"]
        .as_array_mut()
        .expect("node variants")
    {
        if matches!(
            variant["properties"]["type"]["const"].as_str(),
            Some("column" | "row")
        ) {
            variant["properties"]["children"]["minItems"] = json!(1);
            variant["properties"]["children"]["maxItems"] = json!(8);
        }
    }
    // Count literal slash separators, not escaped slashes within segments.
    let pointer_pattern = format!(r"^(/([^/~]|~[01])*){{0,{JSON_POINTER_SEGMENTS}}}$");
    let pointer_controls = r"[\x00-\x1f\x7f-\x9f]";
    let groups = &mut schema["$defs"]["HomeGroups"];
    groups["anyOf"] = json!([
        {"required":["categories"],"properties":{"categories":{"type":"string"}}},
        {"required":["announcements"],"properties":{"announcements":{"type":"string"}}}
    ]);
    for field in ["categories", "announcements"] {
        groups["properties"][field]["pattern"] = json!(pointer_pattern);
        groups["properties"][field]["not"] = json!({"pattern":pointer_controls});
        groups["properties"][field]["maxLength"] = json!(JSON_POINTER_BYTES);
    }
    let catalog = &mut schema["$defs"]["CatalogDetailPage"]["properties"];
    catalog["id"]["pattern"] = json!("^[a-z][a-z0-9_]{0,31}$");
    catalog["id"]["not"] = json!({"enum": ["settings", "back", "permissions", "privacy"]});
    catalog["title"]["minLength"] = json!(1);
    catalog["title"]["maxLength"] = json!(160);
    schema["$defs"]["LocalPages"]["properties"]["version"]["const"] = json!(1);
    schema["$defs"]["LocalPages"]["properties"]["pages"]["minItems"] = json!(2);
    schema["$defs"]["LocalPages"]["properties"]["pages"]["maxItems"] = json!(12);
    schema["$defs"]["LocalPage"]["properties"]["title"]["maxLength"] = json!(160);
    schema["$defs"]["LocalPage"]["properties"]["body"]["maxLength"] = json!(1600);
    schema["$defs"]["LocalPage"]["properties"]["links"]["maxItems"] = json!(6);
    schema["$defs"]["LocalPageLink"]["properties"]["label"]["maxLength"] = json!(160);
    schema["$defs"]["FeedCatalog"]["properties"]["path_prefix"]["pattern"] =
        json!(r"^/(?:[A-Za-z0-9_-]+/)*$");
    schema["$defs"]["FeedCatalog"]["properties"]["path_prefix"]["maxLength"] = json!(128);
    let site = &mut schema["$defs"]["SiteSpec"];
    site["properties"]["document_format"]["enum"] = json!(["html", "json"]);
    // The importer validates HTML attribute names using this same grammar.
    // A JSON null is still accepted when the optional field is absent.
    let attr_grammar = attr_name_re()
        .as_str()
        .trim_start_matches('^')
        .trim_end_matches('$');
    site["properties"]["card_id_attribute"]["allOf"] = json!([{
        "if": {"type": "string"},
        "then": {"pattern": attr_name_re().as_str(),
            "not": {"pattern": r"[\r\n\u2028\u2029]"},
            "anyOf": [{"const": "id"}, {"pattern": "^data-"}]
        }
    }]);
    site["properties"]["domains"]["minItems"] = json!(1);
    site["properties"]["domains"]["maxItems"] = json!(8);
    site["properties"]["endpoints"]["minProperties"] = json!(1);
    site["properties"]["endpoints"]["propertyNames"] = json!({"enum":DOCUMENT_OPERATIONS});
    // Runtime validates authority and placeholders; schema can rule out an
    // insecure transport without claiming to validate the complete URL.
    site["properties"]["endpoints"]["additionalProperties"]["pattern"] = json!("^https://");
    site["properties"]["max_age_seconds"]["propertyNames"] = json!({"enum":DOCUMENT_OPERATIONS});
    site["properties"]["max_age_seconds"]["additionalProperties"]["maximum"] = json!(86400);
    let html_without_link: Vec<_> = HTML_SELECTORS_REQUIRED
        .iter()
        .filter(|key| **key != "cardLink")
        .collect();
    site["allOf"] = json!([{
        "if":{"required":["document_format"],"properties":{"document_format":{"const":"json"}}},
        "then":{"properties":{
            "card_id_attribute":{"type":"null"},
            "selectors":{"additionalProperties":{"properties":{
                "extract":{"const":"text"}, "selector":{"pattern":pointer_pattern,"not":{"pattern":pointer_controls},"maxLength":JSON_POINTER_BYTES}
            }}}
        }, "allOf":[{
            "if":{"required":["article_body_v1"],"properties":{"article_body_v1":{"type":"object"}}},
            "then":{"properties":{"selectors":{"required":["card","cardTitle","cardId","detailTitle"]}}},
            "else":{"properties":{"selectors":{"required":JSON_SELECTORS_REQUIRED}}}
        }]},
        "else":{
            "if":{"required":["article_body_v1"],"properties":{"article_body_v1":{"type":"object"}}},
            "then":{"required":["card_id_attribute"],"properties":{
                "card_id_attribute":{"type":"string"},
                "selectors":{"required":["card","cardTitle","detailTitle"]}
            }},
            "else":{
                "if":{"required":["card_id_attribute"],"properties":{"card_id_attribute":{"type":"string"}}},
                "then":{"properties":{"selectors":{"required":html_without_link}}},
                "else":{"properties":{"selectors":{"required":HTML_SELECTORS_REQUIRED}}}
            }
        }
    }, {
        "if":{"required":["article_body_v1"],"properties":{"article_body_v1":{"type":"object"}}},
        "then":{"required":["catalog_detail_v1"],"properties":{
            "catalog_detail_v1":{"type":"object","properties":{"direct_play":{"const":false}}},
            "media_hosts":{"maxItems":0},
            "episodes":{"type":"null"},
            "recommendations":{"type":"null"},
            "detail_sections":{"type":"null"},
            "endpoints":{"not":{"required":["related"]}},
            "selectors":{"propertyNames":{"not":{"pattern":"^(player|relatedCard$)"}}}
        }}
    }, {
        "if": {
            "required": ["selectors"],
            "properties": {"selectors": {"required": ["playerSource"]}}
        },
        "then": {"required": ["media_hosts"], "properties": {"media_hosts": {"minItems": 1}}}
    }, {
        "if": {"required":["home_groups"],"properties":{"home_groups":{"type":"object"}}},
        "then": {"required":["document_format"],"properties":{
            "document_format":{"const":"json"},
            "endpoints":{"required":["home"]},
            "selectors":{"required":["card"],"properties":{"card":{"required":["multiple"],"properties":{
                "multiple":{"const":true}
            }}}}
        }}
    }, {
        "if": {"required":["home_groups"],"properties":{"home_groups":{
            "type":"object","required":["categories"],"properties":{"categories":{"type":"string"}}
        }}},
        "then": {"required":["categories"],"properties":{"categories":{"type":"object"}}}
    }]);
    site["allOf"].as_array_mut().expect("site conditions").push(json!({
        "if":{"required":["feed_catalog_v1"],"properties":{"feed_catalog_v1":{"type":"object"}}},
        "then":{"required":["article_body_v1"],"properties":{
            "article_body_v1":{"type":"object"},
            "home_groups":{"type":"null"},
            "domains":{"minItems":1,"maxItems":1}
        }}
    }));
    // JSON extraction is constrained above. HTML has the same validator
    // for every selector, including optional ones.
    site["allOf"]
        .as_array_mut()
        .expect("site conditions")
        .push(json!({
            "if":{"required":["document_format"],"properties":{"document_format":{"const":"json"}}},
            "else":{"properties":{"selectors":{"additionalProperties":{"properties":{
                "extract":{"pattern":format!("^(text|attr:{attr_grammar})$"),
                "not":{"pattern":r"[\r\n\u2028\u2029]"}}
            }}}}}
        }));
    schema
}

#[cfg(feature = "authoring-schema")]
fn feature_authoring_conditions() -> serde_json::Value {
    use serde_json::{json, Map, Value};

    // Shared choices are matched as ASCII case-insensitive in the importer.
    let choice = |allowed: &[&str]| {
        let alternatives = allowed
            .iter()
            .map(|word| {
                word.bytes()
                    .map(|b| {
                        format!(
                            "[{}{}]",
                            char::from(b.to_ascii_lowercase()),
                            char::from(b.to_ascii_uppercase())
                        )
                    })
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join("|");
        json!({"type":"string","pattern":format!("^({alternatives})$")})
    };
    let branch = |point: &str,
                  keys: &[&str],
                  fields: Vec<Value>,
                  required: &[&str],
                  extra: Option<Value>| {
        assert_eq!(keys.len(), fields.len());
        let props: Map<String, Value> =
            keys.iter().copied().map(String::from).zip(fields).collect();
        let mut config = json!({"type":"object","properties":props,"additionalProperties":false,"required":required});
        if let Some(extra) = extra {
            config["anyOf"] = extra;
        }
        json!({
            "if": {"properties":{"extension_point":{"const":point}}},
            "then":{"required":["config"], "properties":{"config":config}}
        })
    };
    let duration = json!({"type":"string", "pattern":"^[0-9]{1,10}$"});
    let text = json!({"type":"string","minLength":1});
    json!([
        branch("sort", SORT_KEYS, vec![choice(SORT_FIELDS),choice(SORT_ORDERS)], &["by"], None),
        branch("filter", FILTER_KEYS, vec![choice(FILTER_FIELDS),text.clone(),choice(FILTER_MODES)], &["key","contains"], None),
        branch("duration_range", DURATION_KEYS, vec![duration.clone(),duration,choice(BOOLEAN_CHOICES)], &[], Some(json!([{"required":["min-seconds"]},{"required":["max-seconds"]}]))),
        branch("category_map", CATEGORY_KEYS, vec![text.clone(),text], CATEGORY_KEYS, None),
        branch("home_shortcut", SHORTCUT_KEYS, vec![json!({"type":"string","minLength":1,"maxLength":40})], SHORTCUT_KEYS, None),
        {"if":{"properties":{"extension_point":{"const":"category_map"}}},"then":{"required":["mount"],"properties":{"mount":{"type":"string"}}}}
    ])
}

#[cfg(feature = "authoring-schema")]
pub fn authoring_samples() -> Result<serde_json::Value> {
    use serde_json::json;

    let html_selectors = json!({
        "card":{"selector":".item","multiple":true}, "cardTitle":{"selector":".title"},
        "cardLink":{"selector":"a","extract":"attr:href"},
        "detailTitle":{"selector":"h1"}, "playerSource":{"selector":"source","extract":"attr:src","multiple":true}
    });
    let json_selectors = json!({
        "card":{"selector":"/items","multiple":true}, "cardTitle":{"selector":"/title"},
        "cardId":{"selector":"/id"}, "detailTitle":{"selector":"/title"},
        "playerSource":{"selector":"/sources","multiple":true}, "playerUrl":{"selector":"/url"}
    });
    let mut samples = vec![];
    for (format, selectors) in [("html", html_selectors), ("json", json_selectors)] {
        samples.push(json!({
            "schema":"1", "id":format!("com.example.{format}-source"), "name":format!("{format} example"),
            "version":"1.0.0", "kind":"site", "permissions":["network:example.invalid","media:media.example.invalid"],
            "site": {"document_format":format, "domains":["example.invalid"], "media_hosts":["media.example.invalid"], "endpoints":{"home":"https://{domain}/"}, "selectors": selectors}
        }));
    }
    samples.extend([
        json!({
            "schema":"1","id":"com.example.feature","name":"Title sort","version":"1.0.0","kind":"feature",
            "feature":{"extension_point":"sort","label":"Titles","config":{"by":SORT_FIELDS[0],"order":SORT_ORDERS[0]}}
        }),
        json!({
            "schema":"2","id":"com.example.layout","name":"List layout","version":"1.0.0","kind":"presentation",
            "presentation":{"layout":"list","metadata":"sheet"}
        }),
        json!({
            "schema":"2","id":"com.example.theme","name":"Ocean theme","version":"1.0.0","kind":"theme",
            "theme":{"palette":"ocean"}
        }),
    ]);
    for sample in &samples {
        import_manifest(&serde_json::to_vec(sample)?)?;
    }
    Ok(json!(samples))
}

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

fn placeholder_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\{(domain|query|page|id)\}").unwrap())
}

/// Validate the restricted CSS subset: tag names, `.class`, `#id`, and
/// `[attr]` / `[attr="value"]` only. Everything that could select outside a
/// subtree or invoke scripting is rejected, including unquoted attribute
/// values. Legacy registry records may carry an optional unquoted numeric
/// selector; compatibility is handled separately via SelectorCompat.
pub fn validate_selector(sel: &str) -> Result<()> {
    validate_selector_mode(sel, SelectorCompat::Strict)
}

fn validate_selector_mode(sel: &str, compat: SelectorCompat) -> Result<()> {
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
    static STRICT: OnceLock<Regex> = OnceLock::new();
    static STORED: OnceLock<Regex> = OnceLock::new();
    let (attr, grammar) = match compat {
        SelectorCompat::Strict => (r#"\[[a-z][a-z0-9-]{0,31}(="[a-z0-9_-]{1,64}")?\]"#, &STRICT),
        SelectorCompat::LegacyOptional => (
            r#"\[[a-z][a-z0-9-]{0,31}(=("[a-z0-9_-]{1,64}"|[a-z][a-z0-9_-]{0,63}))?\]"#,
            &STORED,
        ),
    };
    let grammar = grammar
        .get_or_init(|| Regex::new(&format!("^({tag}|({tag})?({class}|{id}|{attr})+)$")).unwrap());
    if !grammar.is_match(sel) || scraper::Selector::parse(sel).is_err() {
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

/// Site-local text pages. The sole page without a body is the existing
/// catalog (the entry); every edge is an explicit native navigation control.
fn validate_local_pages(plan: &crate::model::LocalPages) -> Result<()> {
    fn valid_id(id: &str) -> bool {
        (1..=32).contains(&id.len())
            && id.as_bytes()[0].is_ascii_lowercase()
            && id
                .bytes()
                .all(|ch| ch.is_ascii_lowercase() || ch.is_ascii_digit() || ch == b'_')
            && !matches!(id, "settings" | "back" | "permissions" | "privacy")
    }
    fn text(s: &str, max: usize) -> bool {
        !s.is_empty() && s.len() <= max && clean_text(s, max) == s
    }
    let error = || CoreError::PluginInvalid("invalid local page plan".into());
    if plan.version != 1 || !(2..=12).contains(&plan.pages.len()) {
        return Err(error());
    }
    let mut pages = std::collections::BTreeMap::new();
    for page in &plan.pages {
        let body_valid = match page.body.as_deref() {
            None => page.id == plan.entry,
            Some(body) => page.id != plan.entry && text(body, 1600),
        };
        if !valid_id(&page.id)
            || !text(&page.title, 160)
            || !body_valid
            || page.links.len() > 6
            || pages.insert(page.id.as_str(), page).is_some()
        {
            return Err(error());
        }
    }
    for page in &plan.pages {
        let mut links = std::collections::BTreeSet::new();
        for link in &page.links {
            if !valid_id(&link.id)
                || !text(&link.label, 160)
                || link.target == page.id
                || !pages.contains_key(link.target.as_str())
                || !links.insert(link.id.as_str())
            {
                return Err(error());
            }
        }
    }
    let mut seen = std::collections::BTreeSet::new();
    let mut pending = vec![plan.entry.as_str()];
    while let Some(id) = pending.pop() {
        if seen.insert(id) {
            let page = pages.get(id).ok_or_else(error)?;
            pending.extend(page.links.iter().map(|link| link.target.as_str()));
        }
    }
    if seen.len() != pages.len() {
        return Err(error());
    }
    Ok(())
}

const JSON_POINTER_SEGMENTS: usize = 16;
const JSON_POINTER_BYTES: usize = 160;

/// A bounded JSON Pointer addresses data only; it cannot execute expressions.
pub(crate) fn validate_json_pointer(pointer: &str) -> Result<()> {
    if pointer.len() > JSON_POINTER_BYTES
        || (!pointer.is_empty() && !pointer.starts_with('/'))
        || pointer.bytes().filter(|&b| b == b'/').count() > JSON_POINTER_SEGMENTS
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

pub(crate) fn validate_home_groups(site: &crate::model::SiteSpec) -> Result<()> {
    validate_home_groups_at(site, &mut Location::default())
}

fn validate_home_groups_at(site: &crate::model::SiteSpec, at: &mut Location) -> Result<()> {
    let Some(groups) = &site.home_groups else {
        return Ok(());
    };
    at.set("/site/home_groups", "invalid_home_groups");
    if site.document_format != "json" || !site.endpoints.contains_key("home") {
        return Err(CoreError::PluginInvalid(
            "home groups require a JSON home endpoint".into(),
        ));
    }
    if groups.categories.is_none() && groups.announcements.is_none() {
        return Err(CoreError::PluginInvalid(
            "home groups require a group pointer".into(),
        ));
    }
    at.set("/site/selectors/card", "invalid_home_groups");
    let Some(card) = site
        .selectors
        .get("card")
        .filter(|rule| rule.extract == "text" && rule.multiple)
    else {
        return Err(CoreError::PluginInvalid(
            "home groups require a multiple card selector".into(),
        ));
    };
    validate_json_pointer(&card.selector)?;
    if let Some(pointer) = &groups.categories {
        at.set("/site/home_groups/categories", "invalid_home_groups");
        if site.categories.is_none() {
            return Err(CoreError::PluginInvalid(
                "home category labels require a static category dictionary".into(),
            ));
        }
        validate_json_pointer(pointer)?;
    }
    if let Some(pointer) = &groups.announcements {
        at.set("/site/home_groups/announcements", "invalid_home_groups");
        validate_json_pointer(pointer)?;
    }
    Ok(())
}

/// Validate a manifest before any part of it reaches the runtime.
pub fn validate_manifest(m: &PluginManifest) -> Result<()> {
    validate_manifest_at(m, &mut Location::default())
}

// Only program literals may be used here. Map keys, URLs, selectors and field
// values supplied by authors must never become part of a public diagnostic.
#[derive(Default)]
struct Location {
    pointer: &'static str,
    rule: &'static str,
}

impl Location {
    fn set(&mut self, pointer: &'static str, rule: &'static str) {
        *self = Self { pointer, rule };
    }
}

// Layouts only describe host-owned metadata. Budget both total size and depth
// before these nodes can reach the native renderer.
fn valid_detail_layout(root: &crate::model::DetailLayoutNode) -> bool {
    use crate::model::DetailLayoutNode;
    let mut nodes = vec![(root, 1usize)];
    let mut count = 0usize;
    while let Some((node, depth)) = nodes.pop() {
        count += 1;
        if count > 64 || depth > 8 {
            return false;
        }
        match node {
            DetailLayoutNode::Column { children } | DetailLayoutNode::Row { children } => {
                if children.is_empty() || children.len() > 8 {
                    return false;
                }
                nodes.extend(children.iter().map(|child| (child, depth + 1)));
            }
            DetailLayoutNode::Field { .. } => {}
            DetailLayoutNode::WhenPresent { child, .. } => nodes.push((child, depth + 1)),
        }
    }
    true
}

fn validate_manifest_at(m: &PluginManifest, at: &mut Location) -> Result<()> {
    validate_manifest_with_selector_compat(m, at, SelectorCompat::Strict)
}

/// Selector compatibility for records already accepted by an older importer.
/// Only optional selectors may use a legacy unquoted numeric attribute value;
/// new imports and all non-optional rules remain strict.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum SelectorCompat {
    Strict,
    LegacyOptional,
}

fn legacy_unquoted_numeric_attribute(selector: &str) -> bool {
    matches!(quote_legacy_numeric_attributes(selector), Cow::Owned(_))
}

pub(crate) fn quote_legacy_numeric_attributes(selector: &str) -> Cow<'_, str> {
    let mut rewritten = Cow::Borrowed(selector);
    let mut search_from = 0;
    while let Some(offset) = rewritten[search_from..].find('[') {
        let bracket = search_from + offset;
        let Some(relative_end) = rewritten[bracket..].find(']') else {
            return Cow::Borrowed(selector);
        };
        let end = bracket + relative_end;
        let attribute = &rewritten[bracket + 1..end];
        search_from = end + 1;
        let Some((name, value)) = attribute.split_once('=') else {
            continue;
        };
        if !attr_name_re().is_match(name)
            || value.is_empty()
            || !value.bytes().all(|byte| byte.is_ascii_digit())
        {
            continue;
        }
        let old = format!("[{attribute}]");
        let quoted = format!("[{name}=\"{value}\"]");
        if scraper::Selector::parse(&rewritten.replacen(&old, &quoted, 1)).is_ok() {
            rewritten = rewritten.replacen(&old, &quoted, 1).into();
            search_from = bracket + quoted.len();
        }
    }
    rewritten
}

fn validate_manifest_with_selector_compat(
    m: &PluginManifest,
    at: &mut Location,
    selector_compat: SelectorCompat,
) -> Result<()> {
    at.set("/schema", "unsupported_schema");
    let visual = matches!(m.kind, PluginKind::Presentation | PluginKind::Theme);
    if m.schema != if visual { "2" } else { "1" } {
        return Err(CoreError::PluginInvalid("unsupported schema".into()));
    }
    if !visual && (m.presentation.is_some() || m.theme.is_some()) {
        at.set(
            if m.presentation.is_some() {
                "/presentation"
            } else {
                "/theme"
            },
            "unexpected_descriptor",
        );
        return Err(CoreError::PluginInvalid(
            "unexpected visual descriptor".into(),
        ));
    }
    at.set("/id", "invalid_id");
    if !id_re().is_match(&m.id) {
        return Err(CoreError::PluginInvalid("invalid id".into()));
    }
    at.set("/name", "invalid_name");
    if m.name.is_empty() || m.name.chars().count() > 80 {
        return Err(CoreError::PluginInvalid("invalid name".into()));
    }
    at.set("/version", "invalid_version");
    if !version_re().is_match(&m.version) {
        return Err(CoreError::PluginInvalid("invalid version".into()));
    }
    at.set("/permissions", "invalid_permission");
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
        PluginKind::Presentation | PluginKind::Theme => {
            at.set("", "invalid_visual_capabilities");
            if m.site.is_some() || m.feature.is_some() || !m.permissions.is_empty() {
                return Err(CoreError::PluginInvalid(
                    "visual packages cannot request capabilities".into(),
                ));
            }
            at.set(
                if m.kind == PluginKind::Presentation {
                    "/presentation"
                } else {
                    "/theme"
                },
                "invalid_visual_descriptor",
            );
            let valid = match (&m.kind, &m.presentation, &m.theme) {
                (PluginKind::Presentation, Some(p), None) => {
                    !(p.detail_fields.is_some() && p.detail_layout.is_some())
                        && p.detail_metadata_slot_v1.as_ref().is_none_or(|slot| {
                            p.detail_fields.is_none()
                                && p.detail_layout.is_none()
                                && match slot {
                                    crate::model::DetailMetadataSlotPatch::Remove {} => true,
                                    crate::model::DetailMetadataSlotPatch::Replace { layout } => {
                                        valid_detail_layout(layout)
                                    }
                                }
                        })
                        && p.detail_layout.as_ref().is_none_or(valid_detail_layout)
                        && p.detail_fields.as_ref().is_none_or(|fields| {
                            !fields.is_empty()
                                && fields.len() <= 3
                                && fields
                                    .iter()
                                    .collect::<std::collections::HashSet<_>>()
                                    .len()
                                    == fields.len()
                        })
                        && p.page_layouts.iter().all(|(page, layout)| {
                            matches!(page.as_str(), "home" | "search")
                                && matches!(layout.as_str(), "grid" | "list" | "table")
                        })
                        && matches!(p.layout.as_str(), "grid" | "list" | "table")
                        && matches!(p.metadata.as_str(), "sheet" | "dialog" | "menu")
                }
                (PluginKind::Theme, None, Some(t)) => matches!(
                    t.palette.as_str(),
                    "indigo" | "ocean" | "forest" | "rose" | "amber" | "slate"
                ),
                _ => false,
            };
            if !valid {
                return Err(CoreError::PluginInvalid("invalid visual package".into()));
            }
        }
        PluginKind::Site => {
            at.set("/site", "missing_descriptor");
            let site = m
                .site
                .as_ref()
                .ok_or_else(|| CoreError::PluginInvalid("site spec missing".into()))?;
            at.set("/feature", "unexpected_descriptor");
            if m.feature.is_some() {
                return Err(CoreError::PluginInvalid(
                    "site plugin has feature spec".into(),
                ));
            }
            if let Some(plan) = &site.local_pages {
                at.set("/site/local_pages", "invalid_local_pages");
                if !site.endpoints.contains_key("home") {
                    return Err(CoreError::PluginInvalid(
                        "local pages require a home endpoint".into(),
                    ));
                }
                validate_local_pages(plan)?;
            }
            if let Some(page) = &site.catalog_detail_v1 {
                at.set("/site/catalog_detail_v1", "invalid_catalog_detail");
                let id = page.id.as_bytes();
                if !(1..=32).contains(&id.len())
                    || !id[0].is_ascii_lowercase()
                    || !id
                        .iter()
                        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || *b == b'_')
                    || matches!(
                        page.id.as_str(),
                        "settings" | "back" | "permissions" | "privacy"
                    )
                    || page.title.trim().is_empty()
                    || page.title.len() > 160
                    || clean_text(&page.title, 160) != page.title
                    || !site.endpoints.contains_key("home")
                    || !site.endpoints.contains_key("detail")
                    || site
                        .local_pages
                        .as_ref()
                        .is_some_and(|plan| plan.pages.iter().any(|p| p.id == page.id))
                {
                    return Err(CoreError::PluginInvalid(
                        "invalid catalog detail destination".into(),
                    ));
                }
            }
            at.set("/site/document_format", "unsupported_document_format");
            if !["html", "json"].contains(&site.document_format.as_str()) {
                return Err(CoreError::PluginInvalid("unknown document format".into()));
            }
            if let Some(recipe) = &site.article_body_v1 {
                at.set("/site/article_body_v1", "invalid_article_body");
                let permitted = site
                    .catalog_detail_v1
                    .as_ref()
                    .is_some_and(|page| !page.direct_play)
                    && site.media_hosts.is_empty()
                    && declared_media.is_empty()
                    && site.episodes.is_none()
                    && site.recommendations.is_none()
                    && site.detail_sections.is_none()
                    && !site.endpoints.contains_key("related")
                    && !site
                        .selectors
                        .keys()
                        .any(|key| key.starts_with("player") || key == "relatedCard");
                if !permitted {
                    return Err(CoreError::PluginInvalid(
                        "article requires a read-only named detail route".into(),
                    ));
                }
                let valid_format = match recipe {
                    crate::parse::article::ArticleRecipe::ArticleHtml1 { body_id } => {
                        site.document_format == "html"
                            && crate::parse::article::validate_body_id(body_id).is_ok()
                    }
                    crate::parse::article::ArticleRecipe::ArticleJson1 { blocks } => {
                        site.document_format == "json" && validate_json_pointer(blocks).is_ok()
                    }
                };
                if !valid_format {
                    return Err(CoreError::PluginInvalid(
                        "invalid article body selector".into(),
                    ));
                }
            }
            if let Some(feed) = &site.feed_catalog_v1 {
                at.set("/site/feed_catalog_v1", "invalid_feed_catalog");
                if site.article_body_v1.is_none()
                    || site.home_groups.is_some()
                    || site.domains.len() != 1
                    || !crate::parse::feed::valid_prefix(&feed.path_prefix)
                {
                    return Err(CoreError::PluginInvalid(
                        "feed requires a single-domain article source".into(),
                    ));
                }
            }
            at.set("/site/domains", "invalid_domains");
            if site.domains.is_empty() || site.domains.len() > 8 {
                return Err(CoreError::PluginInvalid("domain count".into()));
            }
            for d in &site.domains {
                at.set("/site/domains", "invalid_domain");
                if !valid_host(d) {
                    return Err(CoreError::PluginInvalid(format!("invalid domain: {d}")));
                }
                at.set("/permissions", "permission_mismatch");
                if !declared_network.contains(&d.as_str()) {
                    return Err(CoreError::PluginInvalid(format!(
                        "domain not declared in permissions: {d}"
                    )));
                }
            }
            // A plugin declaring a player source must declare where media may
            // come from; otherwise any https URL could be injected as a source.
            at.set("/site/media_hosts", "missing_media_hosts");
            if site.selectors.contains_key("playerSource") && site.media_hosts.is_empty() {
                return Err(CoreError::PluginInvalid("media hosts missing".into()));
            }
            for h in &site.media_hosts {
                at.set("/site/media_hosts", "invalid_media_host");
                if !valid_host(h) {
                    return Err(CoreError::PluginInvalid(format!("invalid media host: {h}")));
                }
                at.set("/permissions", "permission_mismatch");
                if !declared_media.contains(&h.as_str()) {
                    return Err(CoreError::PluginInvalid(format!(
                        "media host not declared in permissions: {h}"
                    )));
                }
            }
            at.set("/site/endpoints", "invalid_endpoints");
            if site.endpoints.is_empty() || site.endpoints.len() > 16 {
                return Err(CoreError::PluginInvalid("endpoint count".into()));
            }
            at.set("/site/max_age_seconds", "invalid_freshness");
            if site.max_age_seconds.iter().any(|(operation, seconds)| {
                !site.endpoints.contains_key(operation) || *seconds > 86400
            }) {
                return Err(CoreError::PluginInvalid(
                    "invalid document freshness declaration".into(),
                ));
            }
            at.set("/site/card_id_attribute", "invalid_id_attribute");
            if let Some(attr) = &site.card_id_attribute {
                if site.document_format != "html"
                    || (attr != "id" && !attr.starts_with("data-"))
                    || !attr_name_re().is_match(attr)
                {
                    return Err(CoreError::PluginInvalid(
                        "invalid HTML card ID attribute".into(),
                    ));
                }
            }
            at.set("/site/categories", "invalid_categories");
            if let Some(recipe) = &site.categories {
                if recipe.labels.is_empty()
                    || recipe.labels.len() > 64
                    || recipe.labels.iter().any(|(k, v)| {
                        k.is_empty()
                            || k.len() > 64
                            || !k
                                .bytes()
                                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
                            || v.is_empty()
                            || v.len() > 128
                            || clean_text(v, 64) != *v
                    })
                {
                    return Err(CoreError::PluginInvalid(
                        "invalid category dictionary".into(),
                    ));
                }
                if site.document_format == "json" {
                    validate_json_pointer(&recipe.field)?;
                } else if !recipe.field.starts_with("data-")
                    || !attr_name_re().is_match(&recipe.field)
                {
                    return Err(CoreError::PluginInvalid(
                        "category requires a data attribute".into(),
                    ));
                }
            }
            validate_home_groups_at(site, at)?;
            at.set("/site/detail_sections", "invalid_sections");
            if let Some(policy) = &site.detail_sections {
                if policy.rules.len() > 16
                    || policy.rules.iter().any(|rule| {
                        rule.content_id.is_none() && rule.tag.is_none()
                            || rule.content_id.as_ref().is_some_and(|s| {
                                s.is_empty()
                                    || s.len() > 128
                                    || !s.bytes().all(|b| {
                                        b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_')
                                    })
                            })
                            || rule.tag.as_ref().is_some_and(|s| {
                                s.is_empty() || s.len() > 64 || clean_text(s, 64) != *s
                            })
                    })
                {
                    return Err(CoreError::PluginInvalid(
                        "invalid detail section rule".into(),
                    ));
                }
            }
            at.set("/site/endpoints", "invalid_endpoint");
            for (key, tmpl) in &site.endpoints {
                if !DOCUMENT_OPERATIONS.contains(&key.as_str()) {
                    return Err(CoreError::PluginInvalid("unknown endpoint".into()));
                }
                validate_endpoint(tmpl, &site.domains)?;
                if matches!(key.as_str(), "tag" | "author") {
                    // Only a complete query parameter value can vary. The
                    // parsed metadata cannot become a host, path or key.
                    let value_slot = tmpl.split_once('?').is_some_and(|(_, query)| {
                        query.split('&').any(|pair| {
                            pair.split_once('=').is_some_and(|(name, value)| {
                                !name.is_empty() && !name.contains(['{', '}']) && value == "{query}"
                            })
                        })
                    });
                    if !value_slot
                        || tmpl.matches("{query}").count() != 1
                        || tmpl.contains("{id}")
                        || tmpl.contains("{page}")
                    {
                        return Err(CoreError::PluginInvalid("invalid metadata endpoint".into()));
                    }
                }
            }
            if site.catalog_detail_v1.is_some() {
                at.set("/site/catalog_detail_v1", "invalid_catalog_detail");
                if (site.document_format == "html" && site.card_id_attribute.is_none())
                    || !site
                        .endpoints
                        .get("detail")
                        .is_some_and(|route| distinct_detail_targets(route, &site.domains[0]))
                {
                    return Err(CoreError::PluginInvalid(
                        "catalog detail requires a stable item identity".into(),
                    ));
                }
            }
            if let Some(tmpl) = site.endpoints.get("related") {
                // Point diagnostics at the related template itself. Reaching
                // this branch means catalog_detail_v1 already passed its own
                // check, so leaving `at` on that field would send authors to
                // a field that validated successfully.
                at.set("/site/endpoints/related", "invalid_related_endpoint");
                // The source's current work ID is a single complete query value.
                // It cannot modify the host, path, query key, or other slots.
                let id_value = tmpl.split_once('?').is_some_and(|(_, query)| {
                    query.split('&').any(|pair| {
                        pair.split_once('=').is_some_and(|(name, value)| {
                            !name.is_empty() && !name.contains(['{', '}']) && value == "{id}"
                        })
                    })
                });
                if !id_value
                    || tmpl.matches("{id}").count() != 1
                    || tmpl.contains("{query}")
                    || tmpl.contains("{page}")
                    || (site.document_format == "html" && site.card_id_attribute.is_none())
                    || !site
                        .endpoints
                        .get("detail")
                        .is_some_and(|route| distinct_detail_targets(route, &site.domains[0]))
                {
                    return Err(CoreError::PluginInvalid("invalid related endpoint".into()));
                }
            }
            for (episodes, recommendations) in
                [(&site.episodes, false), (&site.recommendations, true)]
            {
                let Some(episodes) = episodes else { continue };
                at.set(
                    if recommendations {
                        "/site/recommendations"
                    } else {
                        "/site/episodes"
                    },
                    "invalid_content_reference",
                );
                if let Some(group) = &episodes.group {
                    if recommendations {
                        return Err(CoreError::PluginInvalid(
                            "group is only valid for episodes".into(),
                        ));
                    }
                    if site.document_format == "json" {
                        validate_json_pointer(group)?;
                    } else if !group.starts_with("data-") || !attr_name_re().is_match(group) {
                        return Err(CoreError::PluginInvalid(
                            "episode group requires a data attribute".into(),
                        ));
                    }
                }
                if let Some(thumb) = &episodes.thumb {
                    if !recommendations {
                        return Err(CoreError::PluginInvalid(
                            "episode thumbnail unsupported".into(),
                        ));
                    }
                    if site.document_format == "json" {
                        validate_json_pointer(thumb)?;
                    } else if !thumb.starts_with("data-") || !attr_name_re().is_match(thumb) {
                        return Err(CoreError::PluginInvalid(
                            "recommendation thumbnail requires a data attribute".into(),
                        ));
                    }
                }
                if !site
                    .endpoints
                    .get("detail")
                    .is_some_and(|route| distinct_detail_targets(route, &site.domains[0]))
                {
                    return Err(CoreError::PluginInvalid(
                        "content references require a distinct detail endpoint per ID".into(),
                    ));
                }
                if site.document_format == "json" {
                    validate_json_pointer(&episodes.items)?;
                    validate_json_pointer(&episodes.id)?;
                    validate_json_pointer(&episodes.title)?;
                } else {
                    validate_selector_mode(&episodes.items, selector_compat)?;
                    validate_selector_mode(&episodes.title, selector_compat)?;
                    if (episodes.id != "id" && !episodes.id.starts_with("data-"))
                        || !attr_name_re().is_match(&episodes.id)
                    {
                        return Err(CoreError::PluginInvalid(
                            "episode ID attribute must be id or data-*".into(),
                        ));
                    }
                }
            }
            at.set("/site/field_aliases", "invalid_aliases");
            for (key, aliases) in &site.field_aliases {
                let rule = site
                    .selectors
                    .get(key)
                    .ok_or_else(|| CoreError::PluginInvalid("alias without selector".into()))?;
                if site.document_format != "json"
                    || !matches!(
                        key.as_str(),
                        "cardTitle"
                            | "cardDuration"
                            | "cardBadge"
                            | "cardAuthor"
                            | "detailTitle"
                            | "detailDescription"
                            | "detailAuthor"
                            | "detailTag"
                    )
                    || !(1..=3).contains(&aliases.len())
                {
                    return Err(CoreError::PluginInvalid(
                        "invalid display field aliases".into(),
                    ));
                }
                for (i, path) in aliases.iter().enumerate() {
                    validate_json_pointer(path)?;
                    if path.is_empty() || path == &rule.selector || aliases[..i].contains(path) {
                        return Err(CoreError::PluginInvalid(
                            "duplicate or empty display path".into(),
                        ));
                    }
                }
            }
            at.set("/site/selectors", "invalid_selector");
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
                } else if let Err(error) = validate_selector_mode(&rule.selector, selector_compat) {
                    let legacy_optional = selector_compat == SelectorCompat::LegacyOptional
                        && OPTIONAL_SELECTORS.contains(&key.as_str())
                        && legacy_unquoted_numeric_attribute(&rule.selector)
                        && validate_extract(&rule.extract).is_ok();
                    if !legacy_optional {
                        return Err(error);
                    }
                } else {
                    validate_extract(&rule.extract)?;
                }
            }
            let required = if site.document_format == "json" {
                JSON_SELECTORS_REQUIRED
            } else {
                HTML_SELECTORS_REQUIRED
            };
            at.set("/site/selectors", "missing_selector");
            for &required in required {
                if (required == "cardLink" && site.card_id_attribute.is_some())
                    || (site.article_body_v1.is_some() && required.starts_with("player"))
                {
                    continue;
                }
                if !site.selectors.contains_key(required) {
                    return Err(CoreError::PluginInvalid(format!(
                        "missing required selector: {required}"
                    )));
                }
            }
        }
        PluginKind::Feature => {
            at.set("/permissions", "invalid_feature_permissions");
            if !declared_network.is_empty() || !declared_media.is_empty() {
                return Err(CoreError::PluginInvalid(
                    "feature plugins cannot declare network or media access".into(),
                ));
            }
            at.set("/feature", "missing_descriptor");
            let feature = m
                .feature
                .as_ref()
                .ok_or_else(|| CoreError::PluginInvalid("feature spec missing".into()))?;
            at.set("/site", "unexpected_descriptor");
            if m.site.is_some() {
                return Err(CoreError::PluginInvalid(
                    "feature plugin has site spec".into(),
                ));
            }
            at.set("/feature/mount", "invalid_mount");
            if let Some(mount) = &feature.mount {
                if !matches!(mount.as_str(), "home" | "search" | "listing")
                    || !matches!(
                        feature.extension_point.as_str(),
                        "sort" | "filter" | "duration_range" | "category_map"
                    )
                    || !m.permissions.is_empty()
                {
                    return Err(CoreError::PluginInvalid("unsupported local mount".into()));
                }
            }
            // Mounted effects are a new contract. Validate it on registry reload as well as import.
            at.set("/feature/config", "invalid_configuration");
            if feature.mount.is_some() {
                validate_new_feature_config(m)?;
            }
            at.set("/feature/mount", "missing_mount");
            if feature.extension_point == "category_map" && feature.mount.is_none() {
                return Err(CoreError::PluginInvalid(
                    "category map requires a local mount".into(),
                ));
            }
            at.set("/feature/extension_point", "unknown_extension");
            if !FEATURE_EXTENSION_POINTS.contains(&feature.extension_point.as_str()) {
                return Err(CoreError::PluginInvalid("unknown extension point".into()));
            }
            at.set("/feature/label", "invalid_label");
            if feature.label.is_empty() || feature.label.chars().count() > 40 {
                return Err(CoreError::PluginInvalid("invalid feature label".into()));
            }
            at.set("/feature/config", "invalid_configuration");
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

fn distinct_detail_targets(route: &str, domain: &str) -> bool {
    // An ID embedded inside a percent escape can collapse distinct IDs after
    // URL normalization (for example %2e and %2E both become a dot segment).
    // Expand the other detail placeholders before checking the ID boundary.
    let expanded = route
        .replace("{domain}", domain)
        .replace("{query}", "")
        .replace("{page}", "1");
    for (index, _) in expanded.match_indices("{id}") {
        let before = &expanded.as_bytes()[..index];
        if before.last() == Some(&b'%')
            || (before.len() >= 2
                && before[before.len() - 2] == b'%'
                && before[before.len() - 1].is_ascii_hexdigit())
        {
            return false;
        }
    }
    let target = |id| url::Url::parse(&expanded.replace("{id}", id)).ok();
    matches!((target("item-a"), target("item-b")), (Some(a), Some(b)) if a != b)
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
            known_keys(SORT_KEYS)
                && choice("by", SORT_FIELDS, false)
                && choice("order", SORT_ORDERS, true)
        }
        "filter" => {
            known_keys(FILTER_KEYS)
                && choice("key", FILTER_FIELDS, false)
                && cfg.get("contains").is_some_and(|value| !value.is_empty())
                && choice("mode", FILTER_MODES, true)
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
            known_keys(DURATION_KEYS)
                && (min.is_some() || max.is_some())
                && (!cfg.contains_key("min-seconds") || min.is_some())
                && (!cfg.contains_key("max-seconds") || max.is_some())
                && min.unwrap_or(0) <= max.unwrap_or(u32::MAX)
                && choice("include-unknown", BOOLEAN_CHOICES, true)
        }
        "category_map" => {
            known_keys(CATEGORY_KEYS)
                && ["from", "to"].iter().all(|k| {
                    cfg.get(*k)
                        .is_some_and(|s| !s.is_empty() && s.len() <= 80 && clean_text(s, 80) == *s)
                })
        }
        "home_shortcut" => {
            known_keys(SHORTCUT_KEYS)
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
pub const MANIFEST_BYTES: usize = 256 * 1024;

/// The public failure envelope is shared by Android and the offline CLI.
/// `path` points to a known schema field; the empty pointer means the root.
#[derive(Debug, serde::Serialize, thiserror::Error)]
#[error("manifest rejected")]
pub struct ImportDiagnostic {
    ok: bool,
    code: &'static str,
    rule: &'static str,
    path: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    line: Option<usize>,
    #[serde(skip_serializing_if = "Option::is_none")]
    column: Option<usize>,
}

impl ImportDiagnostic {
    pub fn too_large() -> Self {
        Self {
            ok: false,
            code: "input_error",
            rule: "manifest_too_large",
            path: "",
            line: None,
            column: None,
        }
    }
}

pub fn diagnose_import(raw: &[u8]) -> std::result::Result<InstalledPlugin, ImportDiagnostic> {
    let mut at = Location::default();
    import_at(raw, &mut at).map_err(|error| {
        if raw.len() > MANIFEST_BYTES {
            return ImportDiagnostic::too_large();
        }
        let (code, rule, line, column) = match error {
            CoreError::Json(e) => {
                use serde_json::error::Category;
                let (code, rule) = match e.classify() {
                    Category::Syntax | Category::Eof => ("invalid_json", "invalid_json"),
                    Category::Io => ("input_error", "input_error"),
                    Category::Data => {
                        // Serde's own fixed prefixes identify the kind of error.
                        // Never publish its message: it can include arbitrary input.
                        let reason = e.to_string();
                        let rule = if reason.starts_with("unknown field `") {
                            "unknown_field"
                        } else if reason.starts_with("duplicate field `")
                            || reason.starts_with("duplicate manifest key at line ")
                        {
                            "duplicate_field"
                        } else if reason.starts_with("missing field `") {
                            "missing_field"
                        } else {
                            "invalid_field_type"
                        };
                        ("invalid_manifest_structure", rule)
                    }
                };
                (code, rule, Some(e.line()), Some(e.column()))
            }
            CoreError::PluginInvalid(_) => ("invalid_manifest", at.rule, None, None),
            _ => ("validation_error", "validation_error", None, None),
        };
        ImportDiagnostic {
            ok: false,
            code,
            rule,
            path: at.pointer,
            line,
            column,
        }
    })
}

pub fn import_manifest(raw: &[u8]) -> Result<InstalledPlugin> {
    import_at(raw, &mut Location::default())
}

fn import_at(raw: &[u8], at: &mut Location) -> Result<InstalledPlugin> {
    if raw.len() > MANIFEST_BYTES {
        return Err(CoreError::PluginInvalid(
            "manifest exceeds size limit".into(),
        ));
    }
    let manifest: PluginManifest = serde_json::from_slice(raw)?;
    normalize_manifest_with_selector_compat(manifest, at, SelectorCompat::Strict)
}

/// Revalidate a manifest already decoded from a size-bounded local registry.
/// External imports must continue through import_at and its raw byte limit.
pub(crate) fn revalidate_stored_manifest(manifest: PluginManifest) -> Result<InstalledPlugin> {
    normalize_manifest_with_selector_compat(
        manifest,
        &mut Location::default(),
        SelectorCompat::LegacyOptional,
    )
}

fn normalize_manifest_with_selector_compat(
    mut manifest: PluginManifest,
    at: &mut Location,
    selector_compat: SelectorCompat,
) -> Result<InstalledPlugin> {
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
    validate_manifest_with_selector_compat(&manifest, at, selector_compat)?;
    at.set("/feature/config", "invalid_configuration");
    validate_new_feature_config(&manifest)?;
    // Hash the sanitized, canonical manifest, not the raw import text: reload
    // re-serializes the stored manifest, so both paths must hash the same bytes.
    let canonical = serde_json::to_vec(&manifest)?;
    Ok(InstalledPlugin {
        installation_id: String::new(),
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
    fn import_rejects_duplicate_endpoint_and_selector_keys() {
        let valid = site_json("example.invalid");
        let duplicate_endpoint = valid.replace(
            r#""home":"https://{domain}/""#,
            r#""home":"https://{domain}/","hom\u0065":"https://{domain}/other""#,
        );
        let duplicate_selector = valid.replace(
            r#""cardTitle":{"selector":".title","extract":"text","multiple":false},"#,
            r#""cardTitle":{"selector":".old"},"cardTitle":{"selector":".title"},"#,
        );
        for invalid in [duplicate_endpoint, duplicate_selector] {
            assert_ne!(invalid, valid);
            let error = import_manifest(invalid.as_bytes()).unwrap_err();
            assert!(error.to_string().contains("duplicate manifest key"));
        }
    }

    #[test]
    fn import_rejects_duplicate_feature_config_keys() {
        let valid = include_str!("../../examples/plugins/title-sort.json");
        let invalid = valid.replace(r#""title""#, r#""author", "by": "title""#);
        assert_ne!(invalid, valid);
        let error = import_manifest(invalid.as_bytes()).unwrap_err();
        assert!(error.to_string().contains("duplicate manifest key"));
        assert!(import_manifest(valid.as_bytes()).is_ok());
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
    fn selector_subset_rejects_unquoted_values_but_legacy_quote_helper_normalizes() {
        // New validation stays strict: unquoted attribute values are rejected.
        assert!(validate_selector("img[data-size=1]").is_err());
        assert!(validate_selector("img[data-kind=hd]").is_err());
        assert!(validate_selector("img[data-size=1.5]").is_err());
        assert!(validate_selector("img[data-size='1']").is_err());
        assert!(validate_selector("img[data-size=http]").is_err());
        // Quoted values within the bounded ASCII alphabet are valid.
        assert!(validate_selector("img[data-size=\"1\"]").is_ok());
        assert!(validate_selector("img[data-size=\"99\"]").is_ok());
        // The legacy helper only quotes bounded numeric values and reports a
        // change so the compatibility path can recognise them.
        assert_eq!(
            quote_legacy_numeric_attributes("img[data-size=1]").as_ref(),
            "img[data-size=\"1\"]"
        );
        assert!(legacy_unquoted_numeric_attribute("img[data-size=1]"));
        assert!(!legacy_unquoted_numeric_attribute("img[data-size=\"1\"]"));
        assert!(!legacy_unquoted_numeric_attribute("img[data-size=1.5]"));
        assert!(!legacy_unquoted_numeric_attribute("img[data-size=http]"));
    }

    #[test]
    fn legacy_optional_selector_revalidates_but_strict_import_rejects() {
        let raw = site_json("example.invalid").replace(
            r#""playerSource":{"selector":"source","extract":"attr:src","multiple":true}"#,
            r#""playerSource":{"selector":"source","extract":"attr:src","multiple":true},"cardThumb":{"selector":"img[data-size=1]","extract":"attr:src","multiple":false}"#,
        );
        let error = import_manifest(raw.as_bytes()).unwrap_err();
        assert!(error
            .to_string()
            .contains("selector outside allowed subset"));

        let manifest: PluginManifest = serde_json::from_str(&raw).unwrap();
        let revalidated = revalidate_stored_manifest(manifest).unwrap();
        assert_eq!(
            revalidated.manifest.site.as_ref().unwrap().selectors["cardThumb"].selector,
            "img[data-size=1]"
        );
    }

    #[test]
    fn stored_card_selector_with_unquoted_word_retains_its_checksum() {
        let raw = site_json("example.invalid").replace(".video-item", "div[data-kind=hd]");
        assert!(import_manifest(raw.as_bytes()).is_err());
        let old: PluginManifest = serde_json::from_str(&raw).unwrap();
        let checksum = checksum(&serde_json::to_vec(&old).unwrap());
        let stored = revalidate_stored_manifest(old).unwrap();
        assert_eq!(stored.checksum, checksum);
    }

    #[test]
    fn legacy_compat_never_waives_required_or_non_numeric_rules() {
        let raw = site_json("example.invalid").replace(
            r#""card":{"selector":".video-item","extract":"text","multiple":true}"#,
            r#""card":{"selector":"div[data-size=1]","extract":"text","multiple":true}"#,
        );
        let manifest: PluginManifest = serde_json::from_str(&raw).unwrap();
        assert!(revalidate_stored_manifest(manifest).is_err());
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
