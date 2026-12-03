use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct Card {
    pub id: String,
    pub title: String,
    pub thumb: String,
    pub duration: String,
    pub badges: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Source {
    pub label: String,
    pub url: String,
    pub quality: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct Detail {
    pub id: String,
    pub title: String,
    pub poster: String,
    pub description: String,
    pub sources: Vec<Source>,
    pub tags: Vec<String>,
    pub related: Vec<Card>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Settings {
    pub bridge_url: String,
    pub autoplay: bool,
    pub quality: u32,
    pub hide_watched: bool,
    pub download_dir: String,
    pub enabled_plugins: Vec<String>,
    pub confirmed_domains: Vec<String>,
    /// Theme selection: "system", "light", or "dark".
    #[serde(default)]
    pub theme_mode: String,
    /// Color palette id: "dynamic", "indigo", "ocean", "forest", "rose",
    /// "amber", or "slate". Defaults to dynamic color.
    #[serde(default = "default_palette")]
    pub palette: String,
    /// Reduce blue light with a warm overlay.
    #[serde(default)]
    pub eye_comfort: bool,
    /// Load card thumbnails through the allowlisted native channel.
    #[serde(default)]
    pub show_images: bool,
    /// Transport selection: "direct", "relay", or "auto" (direct then relay).
    #[serde(default)]
    pub connection_mode: String,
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
    pub extract: String,
    pub multiple: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SiteSpec {
    pub domains: Vec<String>,
    pub endpoints: BTreeMap<String, String>,
    pub selectors: BTreeMap<String, SelectorRule>,
    /// Hosts allowed to serve media in detail pages. Empty means no media.
    #[serde(default)]
    pub media_hosts: Vec<String>,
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
/// remote URL: playback and verification derive the app-private path from the
/// title, so nothing here can widen the network allowlist.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct DownloadRecord {
    pub title: String,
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
