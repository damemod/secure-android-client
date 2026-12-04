use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct Card {
    pub id: String,
    pub title: String,
    pub thumb: String,
    pub duration: String,
    pub badges: Vec<String>,
    #[serde(default)]
    pub author: String,
    #[serde(default)]
    pub source_id: String,
    #[serde(default)]
    pub source_checksum: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Source {
    pub label: String,
    pub url: String,
    pub quality: u32,
}

impl Source {
    /// Android decodes this field as a signed Int. Unrepresentable or
    /// nonnumeric labels remain displayable but rank as unknown quality.
    pub(crate) fn numeric_quality(label: &str) -> u32 {
        label
            .parse::<i32>()
            .ok()
            .and_then(|value| u32::try_from(value).ok())
            .unwrap_or(0)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct Detail {
    pub id: String,
    pub title: String,
    pub poster: String,
    pub description: String,
    pub sources: Vec<Source>,
    pub tags: Vec<String>,
    #[serde(default)]
    pub author: String,
    pub related: Vec<Card>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Subscription {
    pub source_id: String,
    pub kind: String,
    pub name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
// Kotlin's serializer may omit fields whose value equals its default. Missing
// fields fall back to Settings::default(), keeping the JNI contract symmetric
// and reading on-disk settings that predate a newly added field.
#[serde(default)]
pub struct Settings {
    pub bridge_url: String,
    pub autoplay: bool,
    pub quality: u32,
    pub hide_watched: bool,
    pub download_dir: String,
    pub enabled_plugins: Vec<String>,
    pub confirmed_domains: Vec<String>,
    /// Theme selection: "system", "light", or "dark".
    pub theme_mode: String,
    /// Color palette id: "dynamic", "indigo", "ocean", "forest", "rose",
    /// "amber", or "slate". Defaults to dynamic color.
    pub palette: String,
    /// Reduce blue light with a warm overlay.
    pub eye_comfort: bool,
    /// Load card thumbnails through the allowlisted native channel.
    pub show_images: bool,
    /// Transport selection: "direct", "relay", or "auto" (direct then relay).
    pub connection_mode: String,
    /// User-managed literal keywords, used only for local presentation.
    pub blocked_terms: Vec<String>,
    pub blocked_tags: Vec<String>,
    pub blocked_authors: Vec<String>,
    pub subscriptions: Vec<Subscription>,
}

fn default_palette() -> String {
    "dynamic".into()
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            bridge_url: String::new(),
            autoplay: false,
            quality: 720,
            hide_watched: true,
            download_dir: String::new(),
            enabled_plugins: Vec::new(),
            confirmed_domains: Vec::new(),
            theme_mode: "system".into(),
            palette: default_palette(),
            eye_comfort: false,
            show_images: false,
            connection_mode: "direct".into(),
            blocked_terms: Vec::new(),
            blocked_tags: Vec::new(),
            blocked_authors: Vec::new(),
            subscriptions: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum PluginKind {
    Site,
    Feature,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SelectorRule {
    pub selector: String,
    /// Either "text" or "attr:<name>" where name is a lowercase HTML attribute.
    /// Kept as a string so the validator can enforce the grammar explicitly.
    /// Defaults to "text" when omitted; unknown fields are still rejected.
    #[serde(default = "default_extract")]
    pub extract: String,
    /// Defaults to a single match when omitted.
    #[serde(default)]
    pub multiple: bool,
}

fn default_extract() -> String {
    "text".into()
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SiteSpec {
    /// The host fetch remains the same; only the local parser changes.
    #[serde(
        default = "default_document_format",
        skip_serializing_if = "is_html_format"
    )]
    pub document_format: String,
    pub domains: Vec<String>,
    pub endpoints: BTreeMap<String, String>,
    pub selectors: BTreeMap<String, SelectorRule>,
    /// Hosts allowed to serve media in detail pages. Empty means no media.
    #[serde(default)]
    pub media_hosts: Vec<String>,
}

fn default_document_format() -> String {
    "html".into()
}

fn is_html_format(value: &str) -> bool {
    value == "html"
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct FeatureSpec {
    pub extension_point: String,
    pub label: String,
    #[serde(default)]
    pub config: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct PluginManifest {
    pub schema: String,
    pub id: String,
    pub name: String,
    pub version: String,
    pub kind: PluginKind,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub permissions: Vec<String>,
    pub site: Option<SiteSpec>,
    pub feature: Option<FeatureSpec>,
}

/// A completed local media item shown in the offline library. It carries no
/// remote URL: playback and verification use an app-private storage key.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct DownloadRecord {
    pub title: String,
    #[serde(default)]
    pub storage_key: String,
    pub quality: u32,
    pub total: u64,
    pub created_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct InstalledPlugin {
    pub manifest: PluginManifest,
    pub checksum: String,
    pub domain_confirmed: bool,
    pub enabled: bool,
}
