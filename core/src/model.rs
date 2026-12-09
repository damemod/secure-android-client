use serde::{de, Deserialize, Deserializer, Serialize};
use std::collections::BTreeMap;
use std::fmt;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct Card {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub category_ids: Option<Vec<String>>,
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

/// Complete Home content parsed from one listing document.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
pub struct HomeContent {
    pub cards: Vec<Card>,
    pub category_labels: BTreeMap<String, String>,
    pub announcements: Vec<String>,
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
    #[serde(default)]
    pub episodes: Vec<Episode>,
    #[serde(default)]
    pub recommendations: Vec<Episode>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub article_blocks: Option<Vec<crate::parse::article::ArticleBlock>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ContentReference {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub group: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub thumb: String,
    pub id: String,
    pub title: String,
}

pub(crate) const MAX_EPISODE_ROWS: usize = 200;

pub type Episode = ContentReference;

pub(crate) fn valid_content_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 128
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

impl ContentReference {
    pub(crate) fn from_raw_id(id: &str, title: String) -> Option<Self> {
        if title.is_empty() || !valid_content_id(id) {
            return None;
        }
        Some(Self {
            group: String::new(),
            thumb: String::new(),
            id: id.into(),
            title,
        })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct PackIdentity {
    pub id: String,
    pub installation_id: String,
    pub checksum: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct PackBinding {
    pub kind: PluginKind,
    pub pack: PackIdentity,
    #[serde(default)]
    pub source: Option<PackIdentity>,
    #[serde(default)]
    pub option: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Subscription {
    pub source_id: String,
    pub kind: String,
    pub name: String,
    #[serde(default)]
    pub source_installation_id: String,
    #[serde(default)]
    pub source_checksum: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
// Kotlin's serializer may omit fields whose value equals its default. Missing
// fields fall back to Settings::default(), keeping the JNI contract symmetric
// and reading on-disk settings that predate a newly added field.
#[serde(default)]
pub struct Settings {
    pub bridge_url: String,
    pub relay_https_only: bool,
    pub autoplay: bool,
    pub quality: u32,
    pub hide_watched: bool,
    pub download_dir: String,
    pub enabled_plugins: Vec<String>,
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
    pub pack_bindings: Vec<PackBinding>,
    pub paused_visual_packs: Vec<PackIdentity>,
}

fn default_palette() -> String {
    "dynamic".into()
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            bridge_url: String::new(),
            relay_https_only: true,
            autoplay: false,
            quality: 720,
            hide_watched: true,
            download_dir: String::new(),
            enabled_plugins: Vec::new(),
            theme_mode: "system".into(),
            palette: default_palette(),
            eye_comfort: false,
            show_images: false,
            connection_mode: "direct".into(),
            blocked_terms: Vec::new(),
            blocked_tags: Vec::new(),
            blocked_authors: Vec::new(),
            subscriptions: Vec::new(),
            pack_bindings: Vec::new(),
            paused_visual_packs: Vec::new(),
        }
    }
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum PluginKind {
    Site,
    Feature,
    Presentation,
    Theme,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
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

// Derived struct fields already reject duplicates. The manifest's dynamic
// maps need the same rule; a plain BTreeMap silently replaces earlier keys.
fn unique_manifest_map<'de, D, V>(deserializer: D) -> Result<BTreeMap<String, V>, D::Error>
where
    D: Deserializer<'de>,
    V: Deserialize<'de>,
{
    struct MapVisitor<V>(std::marker::PhantomData<V>);

    impl<'de, V: Deserialize<'de>> de::Visitor<'de> for MapVisitor<V> {
        type Value = BTreeMap<String, V>;

        fn expecting(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
            formatter.write_str("an object with unique manifest keys")
        }

        fn visit_map<A: de::MapAccess<'de>>(self, mut input: A) -> Result<Self::Value, A::Error> {
            let mut values = BTreeMap::new();
            while let Some(key) = input.next_key()? {
                match values.entry(key) {
                    std::collections::btree_map::Entry::Occupied(_) => {
                        return Err(de::Error::custom("duplicate manifest key"));
                    }
                    std::collections::btree_map::Entry::Vacant(entry) => {
                        entry.insert(input.next_value()?);
                    }
                }
            }
            Ok(values)
        }
    }

    deserializer.deserialize_map(MapVisitor(std::marker::PhantomData))
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SiteSpec {
    #[serde(
        default,
        skip_serializing_if = "BTreeMap::is_empty",
        deserialize_with = "unique_manifest_map"
    )]
    pub field_aliases: BTreeMap<String, Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card_id_attribute: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub categories: Option<CategoryRecipe>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub home_groups: Option<HomeGroups>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub local_pages: Option<LocalPages>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub catalog_detail_v1: Option<CatalogDetailPage>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub article_body_v1: Option<crate::parse::article::ArticleRecipe>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub feed_catalog_v1: Option<FeedCatalog>,
    /// The host fetch remains the same; only the local parser changes.
    #[serde(
        default = "default_document_format",
        skip_serializing_if = "is_html_format"
    )]
    pub document_format: String,
    pub domains: Vec<String>,
    #[serde(deserialize_with = "unique_manifest_map")]
    pub endpoints: BTreeMap<String, String>,
    #[serde(deserialize_with = "unique_manifest_map")]
    pub selectors: BTreeMap<String, SelectorRule>,
    /// Hosts allowed to serve media in detail pages. Empty means no media.
    #[serde(default)]
    pub media_hosts: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub episodes: Option<EpisodeSpec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub recommendations: Option<EpisodeSpec>,
    #[serde(
        default,
        skip_serializing_if = "BTreeMap::is_empty",
        deserialize_with = "unique_manifest_map"
    )]
    pub max_age_seconds: BTreeMap<String, u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detail_sections: Option<SectionPolicy>,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FeedCatalog {
    /// A source-owned path prefix reduces feed links to the same typed ID
    /// that an HTML or JSON catalog would provide.
    pub path_prefix: String,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct CatalogDetailPage {
    pub id: String,
    pub title: String,
    #[serde(default, skip_serializing_if = "is_false")]
    pub direct_play: bool,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct LocalPages {
    pub version: u8,
    pub entry: String,
    pub pages: Vec<LocalPage>,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct LocalPage {
    pub id: String,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub body: Option<String>,
    pub links: Vec<LocalPageLink>,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct LocalPageLink {
    pub id: String,
    pub label: String,
    pub target: String,
}

/// A bounded source-local dictionary. Category values do not grant navigation.
#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct CategoryRecipe {
    pub field: String,
    #[serde(deserialize_with = "unique_manifest_map")]
    pub labels: BTreeMap<String, String>,
}

/// Document root JSON pointers to optional groups on Home.
#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct HomeGroups {
    /// Array of rows with the exact declared category ID and a display label.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub categories: Option<String>,
    /// Array of plain text notices in source order.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub announcements: Option<String>,
}

/// Local, ordered rules; no field can construct a request.
#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SectionPolicy {
    pub rules: Vec<SectionRule>,
    pub otherwise: SectionMode,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct SectionRule {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tag: Option<String>,
    pub show: SectionMode,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum SectionMode {
    Episodes,
    Recommendations,
    Both,
    Neither,
}

/// Field meanings depend only on the site's declared document format.
#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct EpisodeSpec {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thumb: Option<String>,
    pub items: String,
    pub id: String,
    pub title: String,
}

fn default_document_format() -> String {
    "html".into()
}

fn is_html_format(value: &str) -> bool {
    value == "html"
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct FeatureSpec {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mount: Option<String>,
    #[cfg_attr(
        feature = "authoring-schema",
        schemars(schema_with = "crate::plugin::feature_extension_point_schema")
    )]
    pub extension_point: String,
    pub label: String,
    #[serde(default, deserialize_with = "unique_manifest_map")]
    pub config: BTreeMap<String, String>,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub presentation: Option<PresentationSpec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub theme: Option<ThemeSpec>,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct PresentationSpec {
    #[serde(
        default,
        skip_serializing_if = "BTreeMap::is_empty",
        deserialize_with = "unique_manifest_map"
    )]
    pub page_layouts: BTreeMap<String, String>,
    pub layout: String,
    pub metadata: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub home_category_placement: Option<HomeCategoryPlacement>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detail_fields: Option<Vec<DetailField>>,
    /// Native metadata layout; player and navigation are not part of this tree.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detail_layout: Option<DetailLayoutNode>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detail_metadata_slot_v1: Option<DetailMetadataSlotPatch>,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum DetailMetadataSlotPatch {
    Remove {},
    Replace { layout: DetailLayoutNode },
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Hash)]
#[serde(rename_all = "snake_case")]
pub enum DetailField {
    Description,
    Author,
    Tags,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum DetailLayoutNode {
    Column {
        children: Vec<DetailLayoutNode>,
    },
    Row {
        children: Vec<DetailLayoutNode>,
    },
    Field {
        field: DetailField,
    },
    WhenPresent {
        field: DetailField,
        child: Box<DetailLayoutNode>,
    },
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum HomeCategoryPlacement {
    Top,
    Rail,
}

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct ThemeSpec {
    pub palette: String,
}

/// A completed local media item shown in the offline library. It carries no
/// remote URL: playback and verification use an app-private storage key.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
pub struct DownloadRecord {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub generation: String,
    #[serde(default)]
    pub source_id: String,
    pub title: String,
    #[serde(default)]
    pub storage_key: String,
    pub quality: u32,
    pub total: u64,
    pub created_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct InstalledPlugin {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub installation_id: String,
    pub manifest: PluginManifest,
    pub checksum: String,
    pub domain_confirmed: bool,
    pub enabled: bool,
}

fn is_false(value: &bool) -> bool {
    !*value
}
