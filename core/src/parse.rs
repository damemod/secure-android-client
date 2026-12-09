//! Zero-injection parsing. All text is extracted as plain strings through
//! clean_text; no HTML, attribute value, or script reaches the UI unescaped.
//! Selectors are supplied by a validated declarative plugin spec.

use crate::error::{CoreError, Result};
use crate::model::{
    Card, Detail, Episode, EpisodeSpec, HomeContent, PluginManifest, SelectorRule, Source,
    MAX_EPISODE_ROWS,
};
use crate::plugin::quote_legacy_numeric_attributes;
use crate::sanitize::{clean_text, clean_text_chars, has_visible_text};
use scraper::{ElementRef, Html, Selector};
use std::cell::Cell;
use std::collections::{HashMap, HashSet};

mod markup_budget;

pub mod article;
pub(crate) mod feed;

const MAX_SCAN_WORK: usize = 1_000_000;

struct ScanBudget(Cell<Option<usize>>);

impl ScanBudget {
    fn spend(&self, cost: usize) -> bool {
        let remaining = self.0.get().and_then(|left| left.checked_sub(cost));
        self.0.set(remaining);
        remaining.is_some()
    }

    fn check(&self) -> Result<()> {
        self.0.get().map(|_| ()).ok_or_else(html_budget_error)
    }
}

fn html_budget_error() -> CoreError {
    CoreError::HtmlWorkLimit
}

fn parse_html(input: &str) -> Result<Html> {
    if input.len() as u64 > crate::net::DOCUMENT_READ_CAP || !markup_budget::within_budget(input) {
        return Err(html_budget_error());
    }
    Ok(Html::parse_document(input))
}

fn document_matches<'a>(
    doc: &'a Html,
    selector: &'a CompiledSelector,
    budget: &'a ScanBudget,
) -> impl Iterator<Item = ElementRef<'a>> + 'a {
    // Keep the same node order and parent test as Html::select.
    doc.tree
        .nodes()
        .take_while(|_| budget.spend(1))
        .filter_map(ElementRef::wrap)
        .filter(move |node| node.parent().is_some() && selector.matches(node, None, budget))
}

struct CompiledSelector {
    inner: Selector,
    scans_classes: bool,
}

impl CompiledSelector {
    fn matches(&self, node: &ElementRef, scope: Option<ElementRef>, budget: &ScanBudget) -> bool {
        if self.scans_classes && !budget.spend(node.value().attr("class").map_or(0, str::len)) {
            return false;
        }
        self.inner.matches_with_scope(node, scope)
    }
}

fn compile(sel: &str) -> Result<CompiledSelector> {
    // Old registry entries may contain a legacy unquoted numeric attribute
    // value in an optional selector. Compile the quoted equivalent while
    // keeping the stored manifest bytes intact.
    let quoted = quote_legacy_numeric_attributes(sel);
    let inner =
        Selector::parse(&quoted).map_err(|_| CoreError::Parse("invalid selector".into()))?;
    Ok(CompiledSelector {
        inner,
        scans_classes: sel.contains('.'),
    })
}

/// Compiled selectors for one manifest. Selectors come from the plugin spec and
/// never change during a single parse, so compile each once up front instead of
/// recompiling it for every card (previously ~5N Selector::parse calls per page).
struct RuleSet {
    compiled: HashMap<String, CompiledSelector>,
}

impl RuleSet {
    fn new(m: &PluginManifest) -> Result<Self> {
        let mut compiled = HashMap::new();
        if let Some(site) = m.site.as_ref() {
            for (key, rule) in &site.selectors {
                // A selector that fails to compile is treated as absent. The
                // original lazy path swallowed such failures for optional
                // fields via `.ok()`; keep that behavior. Required fields still
                // fail later through selector(), matching rule()'s error.
                if let Ok(sel) = compile(&rule.selector) {
                    compiled.insert(key.clone(), sel);
                }
            }
        }
        Ok(Self { compiled })
    }

    fn rule<'a>(&self, m: &'a PluginManifest, key: &str) -> Result<&'a SelectorRule> {
        m.site
            .as_ref()
            .and_then(|s| s.selectors.get(key))
            .ok_or_else(|| CoreError::Parse(format!("missing selector: {key}")))
    }

    fn selector(&self, key: &str) -> Result<&CompiledSelector> {
        self.compiled
            .get(key)
            .ok_or_else(|| CoreError::Parse(format!("missing selector: {key}")))
    }

    /// Owned rule plus the selector compiled from it, borrowed from this set.
    fn rule_and_selector<'a>(
        &'a self,
        m: &PluginManifest,
        key: &str,
    ) -> Result<(SelectorRule, &'a CompiledSelector)> {
        Ok((self.rule(m, key)?.clone(), self.selector(key)?))
    }
}

fn field_matches<'a>(
    element: &'a ElementRef<'a>,
    sel: &'a CompiledSelector,
    budget: &'a ScanBudget,
) -> impl Iterator<Item = ElementRef<'a>> + 'a {
    element
        .descendants()
        .skip(1)
        .take_while(|_| budget.spend(1))
        .filter_map(ElementRef::wrap)
        .filter(|node| sel.matches(node, Some(*element), budget))
}

/// Collect only the values the v1 field consumes. A single-match rule
/// still stops on the first matched element, even when its value is empty.
fn apply_rule(
    element: &ElementRef,
    rule: &SelectorRule,
    sel: &CompiledSelector,
    limit: usize,
    budget: &ScanBudget,
) -> Result<Vec<String>> {
    let mut out = Vec::new();
    for node in field_matches(element, sel, budget) {
        let value = if rule.extract == "text" {
            let fragments = node
                .descendants()
                .skip(1)
                .take_while(|_| budget.spend(1))
                .filter_map(|child| child.value().as_text().map(|text| &**text));
            let chars = fragments
                .flat_map(str::chars)
                .take_while(|ch| budget.spend(ch.len_utf8()));
            clean_text_chars(chars, 300, 64)
        } else if let Some(attr) = rule.extract.strip_prefix("attr:") {
            let value = node.value().attr(attr).unwrap_or("");
            clean_text_chars(
                value.chars().take_while(|ch| budget.spend(ch.len_utf8())),
                1024,
                value.len().min(2048),
            )
        } else {
            return Err(CoreError::Parse(format!(
                "unknown extract mode: {}",
                rule.extract
            )));
        };
        if !value.is_empty() {
            out.push(value);
        }
        if !rule.multiple || out.len() == limit {
            break;
        }
    }
    budget.check()?;
    Ok(out)
}

enum ListingLinkId {
    Missing,
    Invalid,
    Found(String),
}

impl ListingLinkId {
    fn from_value(value: &str) -> Self {
        match watch_id(value) {
            Ok(None) => Self::Missing,
            Ok(Some(id)) => Self::Found(id.to_owned()),
            Err(()) => Self::Invalid,
        }
    }
}

fn listing_link_id(
    element: &ElementRef,
    rule: &SelectorRule,
    sel: &CompiledSelector,
    budget: &ScanBudget,
) -> Result<ListingLinkId> {
    let attr = rule.extract.strip_prefix("attr:");
    for node in field_matches(element, sel, budget) {
        let mut text;
        let raw = if let Some(attr) = attr {
            let raw = node.value().attr(attr).unwrap_or("");
            if !budget.spend(raw.len()) {
                return Err(html_budget_error());
            }
            raw
        } else {
            text = String::new();
            for child in node.descendants().skip(1) {
                if !budget.spend(1) {
                    return Err(html_budget_error());
                }
                if let Some(fragment) = child.value().as_text() {
                    if !budget.spend(fragment.len()) {
                        return Err(html_budget_error());
                    }
                    text.push_str(fragment);
                }
            }
            text.as_str()
        };
        // The budget covers the raw attribute or text before searching it.
        // Display cleanup must neither splice nor truncate an identity.
        if !rule.multiple || has_visible_text(raw) {
            return Ok(ListingLinkId::from_value(raw));
        }
    }
    budget.check()?;
    Ok(ListingLinkId::Missing)
}

fn card_from(
    element: &ElementRef,
    m: &PluginManifest,
    rules: &RuleSet,
    budget: &ScanBudget,
) -> Result<Option<Card>> {
    let title = {
        let (rule, sel) = rules.rule_and_selector(m, "cardTitle")?;
        apply_rule(element, &rule, sel, 1, budget)?
            .into_iter()
            .next()
            .unwrap_or_default()
    };
    if title.is_empty() {
        return Ok(None);
    }
    let id = if let Some(attr) = m.site.as_ref().and_then(|s| s.card_id_attribute.as_deref()) {
        let Some(id) = element
            .value()
            .attr(attr)
            .filter(|id| crate::model::valid_content_id(id))
        else {
            return Ok(None);
        };
        id.to_owned()
    } else {
        let (rule, sel) = rules.rule_and_selector(m, "cardLink")?;
        match listing_link_id(element, &rule, sel, budget)? {
            ListingLinkId::Found(id) => id,
            ListingLinkId::Missing => clean_text(&title, 64),
            ListingLinkId::Invalid => return Ok(None),
        }
    };
    let thumb = rules
        .rule_and_selector(m, "cardThumb")
        .ok()
        .and_then(|(rule, sel)| apply_rule(element, &rule, sel, 1, budget).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let duration = rules
        .rule_and_selector(m, "cardDuration")
        .ok()
        .and_then(|(rule, sel)| apply_rule(element, &rule, sel, 1, budget).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let author = rules
        .rule_and_selector(m, "cardAuthor")
        .ok()
        .and_then(|(r, sel)| apply_rule(element, &r, sel, 1, budget).ok())
        .and_then(|values| values.into_iter().next())
        .map(|value| clean_text(&value, 100))
        .unwrap_or_default();
    let mut badges = Vec::new();
    if let Ok((rule, sel)) = rules.rule_and_selector(m, "cardBadge") {
        if let Ok(values) = apply_rule(element, &rule, sel, 4, budget) {
            badges = values;
        }
    }
    budget.check()?;
    let category_ids = m
        .site
        .as_ref()
        .and_then(|s| s.categories.as_ref())
        .map(|recipe| {
            element
                .value()
                .attr(recipe.field.as_str())
                .filter(|raw| raw.len() <= 260)
                .into_iter()
                .flat_map(str::split_ascii_whitespace)
                .take(4)
                .filter(|id| recipe.labels.contains_key(*id))
                .map(str::to_owned)
                .collect()
        });
    Ok(Some(Card {
        category_ids,
        id,
        title,
        thumb,
        duration,
        badges,
        author,
        source_id: String::new(),
        source_checksum: String::new(),
    }))
}

/// Return the watch id from an html-escaped or raw watch link. Only the exact
/// `watch?v=` query form is recognized; anything else is treated as untrusted.
pub fn extract_video_id(link: &str) -> Option<String> {
    watch_id(link).ok().flatten().map(str::to_owned)
}

// No marker preserves the legacy title fallback. A present malformed value
// must not create a different identity through a prefix or title fallback.
// Validate the raw extracted text: trimming could turn `watch?v=abc  ` into a
// different, publishable identity while `watch?v=abc &x=1` stays invalid, and
// both forms must be rejected.
fn watch_id(link: &str) -> std::result::Result<Option<&str>, ()> {
    let Some((_, tail)) = link.split_once("watch?v=") else {
        return Ok(None);
    };
    let id = tail.split(['&', '#']).next().unwrap_or_default();
    if id.is_empty()
        || id.len() > 64
        || !id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
    {
        return Err(());
    }
    Ok(Some(id))
}

pub fn parse_home(raw: &str, m: &PluginManifest) -> Result<HomeContent> {
    if let Some(site) = &m.site {
        if let Some(plan) = &site.feed_catalog_v1 {
            let [domain] = site.domains.as_slice() else {
                return Err(CoreError::Parse("feed requires one source domain".into()));
            };
            return feed::home(raw, domain, &plan.path_prefix);
        }
        if let Some(groups) = &site.home_groups {
            crate::plugin::validate_home_groups(site)?;
            return crate::json_parse::home(raw, site, groups);
        }
    }
    Ok(HomeContent {
        cards: parse_listing(raw, m)?,
        ..HomeContent::default()
    })
}

pub fn parse_listing(html: &str, m: &PluginManifest) -> Result<Vec<Card>> {
    if let Some(site) = &m.site {
        match site.document_format.as_str() {
            "json" => return crate::json_parse::listing(html, site),
            "html" => {}
            _ => return Err(CoreError::Parse("unknown document format".into())),
        }
    }
    let doc = parse_html(html)?;
    let budget = ScanBudget(Cell::new(Some(MAX_SCAN_WORK)));
    let rules = RuleSet::new(m)?;
    let card_sel = rules.selector("card")?;
    let mut cards = Vec::new();
    let mut seen = HashSet::new();
    for element in document_matches(&doc, card_sel, &budget) {
        if let Some(card) = card_from(&element, m, &rules, &budget)? {
            if seen.insert(card.id.clone()) {
                cards.push(card);
            }
        }
    }
    budget.check()?;
    Ok(cards)
}

fn episodes(
    doc: &Html,
    spec: &EpisodeSpec,
    budget: &ScanBudget,
    limit: usize,
) -> Result<Vec<Episode>> {
    let rows = compile(&spec.items)?;
    let title = compile(&spec.title)?;
    let rule = SelectorRule {
        selector: String::new(),
        extract: "text".into(),
        multiple: false,
    };
    let mut seen = HashSet::new();
    let mut episodes = Vec::new();
    for row in document_matches(doc, &rows, budget).take(limit) {
        let Some(id) = row.value().attr(&spec.id) else {
            continue;
        };
        if id.len() > 128 || seen.contains(id) {
            continue;
        }
        let Some(label) = apply_rule(&row, &rule, &title, 1, budget)?
            .into_iter()
            .next()
        else {
            continue;
        };
        if let Some(mut episode) = Episode::from_raw_id(id, clean_text(&label, 120)) {
            if let Some(raw) = spec
                .group
                .as_ref()
                .and_then(|key| row.value().attr(key.as_str()))
                .filter(|raw| raw.len() <= 256)
            {
                episode.group = clean_text(raw, 64);
            }
            if let Some(raw) = spec
                .thumb
                .as_ref()
                .and_then(|attr| row.value().attr(attr.as_str()))
                .filter(|s| s.len() <= 1024)
            {
                episode.thumb = raw.to_owned();
            }
            seen.insert(episode.id.clone());
            episodes.push(episode);
        }
    }
    budget.check()?;
    Ok(episodes)
}

pub fn parse_detail(html: &str, m: &PluginManifest) -> Result<Detail> {
    let article_recipe = m
        .site
        .as_ref()
        .and_then(|site| site.article_body_v1.as_ref());
    if article_recipe.is_some() {
        article::guard_size(html)?;
    }
    if let Some(site) = &m.site {
        match site.document_format.as_str() {
            "json" => return crate::json_parse::detail(html, site),
            "html" => {}
            _ => return Err(CoreError::Parse("unknown document format".into())),
        }
    }
    let doc = parse_html(html)?;
    let budget = ScanBudget(Cell::new(Some(MAX_SCAN_WORK)));
    let rules = RuleSet::new(m)?;
    let title = {
        let (rule, sel) = rules.rule_and_selector(m, "detailTitle")?;
        apply_rule(&doc.root_element(), &rule, sel, 1, &budget)?
            .into_iter()
            .next()
            .unwrap_or_default()
    };
    if title.is_empty() {
        return Err(CoreError::Parse("detail has no title".into()));
    }

    if let Some(article) = article_recipe {
        let article::ArticleRecipe::ArticleHtml1 { body_id } = article else {
            return Err(CoreError::Parse(
                "article format does not match document".into(),
            ));
        };
        let optional_text = |field, limit| {
            rules
                .rule_and_selector(m, field)
                .ok()
                .and_then(|(rule, sel)| {
                    apply_rule(&doc.root_element(), &rule, sel, limit, &budget).ok()
                })
                .unwrap_or_default()
        };
        let author = optional_text("detailAuthor", 1)
            .first()
            .map(|value| clean_text(value, 100))
            .unwrap_or_default();
        let tags = optional_text("detailTag", 12);
        budget.check()?;
        return Ok(Detail {
            title,
            author,
            tags,
            article_blocks: Some(article::html_blocks(body_id, &doc)?),
            ..Detail::default()
        });
    }

    let mut sources = Vec::new();
    let media_hosts = m
        .site
        .as_ref()
        .map(|site| site.media_hosts.as_slice())
        .unwrap_or_default();
    if let Ok(sel) = rules.selector("playerSource") {
        let mut seen = HashSet::new();
        for node in document_matches(&doc, sel, &budget) {
            let raw_url = node.value().attr("src").unwrap_or_default();
            if !budget.spend(raw_url.len()) {
                return Err(html_budget_error());
            }
            let url = clean_text(raw_url, 2048);
            // Filter declared media hosts here. Current user confirmation
            // is checked when the host authorizes a media action.
            if seen.contains(&url) || crate::net::assert_allowlisted(&url, media_hosts).is_err() {
                continue;
            }
            seen.insert(url.clone());
            let raw_label = node.value().attr("size").unwrap_or_default();
            if !budget.spend(raw_label.len()) {
                return Err(html_budget_error());
            }
            let label = clean_text(raw_label, 16);
            let quality = Source::numeric_quality(&label);
            sources.push(Source {
                label,
                url,
                quality,
            });
        }
    }
    budget.check()?;
    sources.sort_by_key(|s| std::cmp::Reverse(s.quality));

    let poster = rules
        .rule_and_selector(m, "detailPoster")
        .ok()
        .and_then(|(r, sel)| apply_rule(&doc.root_element(), &r, sel, 1, &budget).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let description = rules
        .rule_and_selector(m, "detailDescription")
        .ok()
        .and_then(|(r, sel)| apply_rule(&doc.root_element(), &r, sel, 1, &budget).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let author = rules
        .rule_and_selector(m, "detailAuthor")
        .ok()
        .and_then(|(r, sel)| apply_rule(&doc.root_element(), &r, sel, 1, &budget).ok())
        .and_then(|values| values.into_iter().next())
        .map(|value| clean_text(&value, 100))
        .unwrap_or_default();
    let mut tags = Vec::new();
    if let Ok((r, sel)) = rules.rule_and_selector(m, "detailTag") {
        if let Ok(values) = apply_rule(&doc.root_element(), &r, sel, 12, &budget) {
            tags = values;
        }
    }
    let mut related = Vec::new();
    if let Ok((r, sel)) = rules.rule_and_selector(m, "relatedCard") {
        if let Ok(values) = apply_rule(&doc.root_element(), &r, sel, 12, &budget) {
            for v in values {
                let related_title = clean_text(&v, 200);
                if related_title.is_empty() {
                    continue;
                }
                if !related.iter().any(|c: &Card| c.title == related_title) {
                    related.push(Card {
                        category_ids: None,
                        id: clean_text(&related_title, 64),
                        title: related_title,
                        thumb: String::new(),
                        duration: String::new(),
                        badges: Vec::new(),
                        author: String::new(),
                        source_id: String::new(),
                        source_checksum: String::new(),
                    });
                }
            }
        }
    }

    let id = sources
        .first()
        .and_then(|s| {
            s.url
                .split('/')
                .next_back()
                .map(|p| clean_text(p.split('?').next().unwrap_or(""), 64))
        })
        .unwrap_or_else(|| clean_text(&title, 64));

    budget.check()?;
    Ok(Detail {
        id,
        title,
        poster,
        description,
        sources,
        tags,
        author,
        related,
        recommendations: match m
            .site
            .as_ref()
            .and_then(|site| site.recommendations.as_ref())
        {
            Some(spec) => episodes(&doc, spec, &budget, 32)?,
            None => Vec::new(),
        },
        article_blocks: None,
        episodes: match m.site.as_ref().and_then(|site| site.episodes.as_ref()) {
            Some(spec) => episodes(&doc, spec, &budget, MAX_EPISODE_ROWS)?,
            None => Vec::new(),
        },
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::plugin::import_manifest;

    fn manifest() -> PluginManifest {
        let raw = r#"{
          "schema":"1","id":"com.example.site.v1","name":"Example","version":"1.0.0",
          "kind":"site","permissions":["network:example.invalid","media:media.example.invalid"],
          "site":{
            "domains":["example.invalid"],
            "media_hosts":["media.example.invalid"],
            "endpoints":{"home":"https://{domain}/"},
            "selectors":{
              "card":{ "selector":".video-item","extract":"text","multiple":true },
              "cardTitle":{ "selector":".name","extract":"text","multiple":false },
              "cardLink":{ "selector":"a","extract":"attr:href","multiple":false },
              "detailTitle":{ "selector":"h1","extract":"text","multiple":false },
              "playerSource":{ "selector":"source","extract":"attr:src","multiple":true }
            }
          }
        }"#;
        import_manifest(raw.as_bytes()).unwrap().manifest
    }

    #[test]
    fn html_markup_limit_rejects_before_dom_construction() {
        let oversized = "<div>".repeat(markup_budget::MAX_MARKUP_STARTS + 1);
        assert!(matches!(
            parse_html(&oversized),
            Err(CoreError::HtmlWorkLimit)
        ));
    }

    #[test]
    fn optional_field_budget_failure_rejects_the_entire_detail() {
        let mut plugin = manifest();
        plugin.site.as_mut().unwrap().selectors.insert(
            "detailDescription".into(),
            SelectorRule {
                selector: "p".into(),
                extract: "text".into(),
                multiple: false,
            },
        );
        let input = format!("<h1>Example</h1><p>{}</p>", " ".repeat(MAX_SCAN_WORK));
        assert!(matches!(
            parse_detail(&input, &plugin),
            Err(CoreError::HtmlWorkLimit)
        ));
    }

    #[test]
    fn class_match_charges_attribute_bytes_even_when_no_cards_match() {
        let html = format!("<div class='{}'></div>", "x ".repeat(MAX_SCAN_WORK / 2 + 1));
        assert!(parse_listing(&html, &manifest()).is_err());
    }

    #[test]
    fn long_description_charges_only_characters_actually_cleaned() {
        let mut plugin = manifest();
        plugin.site.as_mut().unwrap().selectors.insert(
            "detailDescription".into(),
            SelectorRule {
                selector: "p".into(),
                extract: "text".into(),
                multiple: false,
            },
        );
        let input = format!("<h1>Example</h1><p>{}</p>", "界".repeat(MAX_SCAN_WORK));
        assert_eq!(
            parse_detail(&input, &plugin).unwrap().description,
            "界".repeat(300)
        );
    }

    #[test]
    fn attribute_tails_do_not_spend_budget_but_scanned_whitespace_does() {
        let mut plugin = manifest();
        plugin.site.as_mut().unwrap().selectors.insert(
            "cardThumb".into(),
            SelectorRule {
                selector: "img".into(),
                extract: "attr:src".into(),
                multiple: false,
            },
        );
        let tail = "x".repeat(32 * 1024);
        let page: String = (0..40)
            .map(|i| format!(r#"<div class="video-item"><a href="watch?v=item{i}"><span class="name">Alpha</span></a><img src="{tail}"></div>"#))
            .collect();
        let cards = parse_listing(&page, &plugin).unwrap();
        assert_eq!(cards.len(), 40);
        assert_eq!(cards[0].thumb.len(), 1024);

        let whitespace = " ".repeat(MAX_SCAN_WORK);
        let expensive = format!(
            r#"<div class="video-item"><a href="watch?v=abc"><span class="name">Alpha</span></a><img src="{whitespace}"></div>"#
        );
        assert!(matches!(
            parse_listing(&expensive, &plugin),
            Err(CoreError::HtmlWorkLimit)
        ));
    }

    #[test]
    fn long_listing_links_keep_distinct_ids_after_the_display_cap() {
        let pad = "x".repeat(1100);
        let html: String = ["first", "second"]
            .iter()
            .map(|id| format!(
                r#"<div class="video-item"><a href="/{pad}/watch?v={id}"><span class="name">Same title</span></a></div>"#
            ))
            .collect();
        let rows = parse_listing(&html, &manifest()).unwrap();
        assert_eq!(
            rows.iter().map(|card| card.id.as_str()).collect::<Vec<_>>(),
            ["first", "second"]
        );
    }

    #[test]
    fn malformed_watch_links_never_alias_an_id_or_title_across_display_cap() {
        let pad = "x".repeat(1080);
        let huge_id = "z".repeat(65);
        let html = format!(
            r#"<div class="video-item"><a href="watch?v=ab{invisible}cd"><span class="name">short</span></a></div>
<div class="video-item"><a href="watch?v=ab{invisible}cd&amp;pad={pad}"><span class="name">long</span></a></div>
<div class="video-item"><a href="watch?v={huge_id}"><span class="name">oversize</span></a></div>
<div class="video-item"><a href="watch?v=ab&amp;pad={pad}"><span class="name">valid</span></a></div>
<div class="video-item"><a href="/unrecognized"><span class="name">Legacy title</span></a></div>"#,
            invisible = '\u{200b}',
        );
        let ids = parse_listing(&html, &manifest()).unwrap();
        assert_eq!(
            ids.iter().map(|card| card.id.as_str()).collect::<Vec<_>>(),
            ["ab", "Legacy title"],
        );
    }

    #[test]
    fn listing_link_text_never_uses_display_cleanup_for_identity() {
        let mut plugin = manifest();
        let link = plugin
            .site
            .as_mut()
            .unwrap()
            .selectors
            .get_mut("cardLink")
            .unwrap();
        link.selector = ".reference".into();
        link.extract = "text".into();
        let html = "<div class='video-item'><span class='name'>First</span><span class='reference'>watch?v=ab\u{200B}cd</span></div>
                    <div class='video-item'><span class='name'>Second</span><span class='reference'>watch?v=<b>abcd</b></span></div>
                    <div class='video-item'><span class='name'>Legacy fallback</span><span class='reference'>other</span></div>";
        let cards = parse_listing(html, &plugin).unwrap();
        assert_eq!(
            cards
                .iter()
                .map(|row| (row.id.as_str(), row.title.as_str()))
                .collect::<Vec<_>>(),
            [("abcd", "Second"), ("Legacy fallback", "Legacy fallback")]
        );
    }

    #[test]
    fn listing_link_text_charges_raw_bytes_to_the_shared_budget() {
        let mut plugin = manifest();
        let link = plugin
            .site
            .as_mut()
            .unwrap()
            .selectors
            .get_mut("cardLink")
            .unwrap();
        link.selector = ".reference".into();
        link.extract = "text".into();
        let padding = "x".repeat(MAX_SCAN_WORK);
        let html = format!(
            "<div class='video-item'><span class='name'>Title</span><span class='reference'>watch?v=one&amp;x={padding}</span></div>"
        );
        assert!(
            parse_html(&html).is_ok(),
            "fixture must reach field scanning"
        );
        assert!(matches!(
            parse_listing(&html, &plugin),
            Err(CoreError::HtmlWorkLimit)
        ));
    }

    #[test]
    fn long_listing_link_charges_the_shared_scan_budget() {
        let pad = "x".repeat(MAX_SCAN_WORK);
        let html = format!(
            r#"<div class="video-item"><a href="/{pad}/watch?v=valid"><span class="name">Title</span></a></div>"#
        );
        assert!(
            parse_html(&html).is_ok(),
            "fixture must reach selector scanning"
        );
        assert!(matches!(
            parse_listing(&html, &manifest()),
            Err(CoreError::HtmlWorkLimit)
        ));
    }

    #[test]
    fn inline_script_is_never_emitted_as_text() {
        let html = r#"
          <div class="video-item"><a href="watch?v=ok123"><span class="name">Alpha</span></a>
          <script>alert('tracker')</script></div>
          <div class="video-item"><a href="watch?v=ok456"><span class="name">Beta</span></a></div>
        "#;
        let cards = parse_listing(html, &manifest()).unwrap();
        assert_eq!(cards.len(), 2);
        assert_eq!(cards[0].title, "Alpha");
        assert_eq!(cards[1].title, "Beta");
        assert!(!cards.iter().any(|c| c.title.contains("alert")));
    }

    #[test]
    fn invisible_long_link_is_skipped_only_for_multi_match_rules() {
        let invisible = "\u{200b}".repeat(400);
        let html = format!(
            r#"<div class="video-item"><a href="{invisible}"><span class="name">Alpha</span></a><a href="watch?v=second">Second</a></div>"#
        );
        let mut plugin = manifest();
        let link = plugin
            .site
            .as_mut()
            .unwrap()
            .selectors
            .get_mut("cardLink")
            .unwrap();
        link.multiple = true;
        assert_eq!(parse_listing(&html, &plugin).unwrap()[0].id, "second");
        plugin
            .site
            .as_mut()
            .unwrap()
            .selectors
            .get_mut("cardLink")
            .unwrap()
            .multiple = false;
        assert_eq!(parse_listing(&html, &plugin).unwrap()[0].id, "Alpha");
    }

    #[test]
    fn duplicate_cards_collapse_and_empty_titles_are_skipped() {
        let html = r#"
          <div class="video-item"><a href="watch?v=one"><span class="name">A</span></a></div>
          <div class="video-item"><a href="watch?v=one"><span class="name">A</span></a></div>
          <div class="video-item"><a href="watch?v=two"><span></span></a></div>
        "#;
        let cards = parse_listing(html, &manifest()).unwrap();
        assert_eq!(cards.len(), 1);
        assert_eq!(cards[0].id, "one");
    }

    #[test]
    fn detail_sources_are_https_only_and_sorted_by_quality() {
        let html = r#"
          <h1>Title</h1>
          <video><source src="https://media.example.invalid/720.mp4" size="720">
          <source src="https://media.example.invalid/1080.mp4" size="1080">
          <source src="http://media.example.invalid/480.mp4" size="480">
          <source src="https://tracker.invalid/2160.mp4" size="2160"></video>
        "#;
        let d = parse_detail(html, &manifest()).unwrap();
        assert_eq!(d.sources.len(), 2);
        assert_eq!(d.sources[0].quality, 1080);
        assert_eq!(d.sources[1].quality, 720);
        assert!(!d.sources.iter().any(|s| s.url.contains("tracker.invalid")));
    }

    #[test]
    fn html_keeps_the_quality_label_but_stays_within_android_int() {
        let html = r#"<h1>Title</h1><video>
          <source src="https://media.example.invalid/a" size="2147483648">
          <source src="https://media.example.invalid/b" size="2147483647">
          <source src="https://media.example.invalid/c" size="4294967295">
          <source src="https://media.example.invalid/b" size="123">
          <source src="https://media.example.invalid/d" size="720">
        </video>"#;
        let detail = parse_detail(html, &manifest()).unwrap();
        let actual: Vec<_> = detail
            .sources
            .iter()
            .map(|s| (s.label.as_str(), s.quality))
            .collect();
        assert_eq!(
            actual,
            [
                ("2147483647", i32::MAX as u32),
                ("720", 720),
                ("2147483648", 0),
                ("4294967295", 0)
            ]
        );
    }

    #[test]
    fn optional_author_and_tags_are_plain_text_and_old_manifests_still_parse() {
        let html = r#"<div class="video-item"><a href="watch?v=id"><span class="name">A</span></a><span class="creator">Alice</span></div><h1>A</h1><span class="creator">Alice</span><span class="tag">Science</span>"#;
        let old = manifest();
        assert_eq!(parse_listing(html, &old).unwrap()[0].author, "");
        assert_eq!(parse_detail(html, &old).unwrap().author, "");
        let mut with_metadata = manifest();
        let selectors = &mut with_metadata.site.as_mut().unwrap().selectors;
        for (key, selector, multiple) in [
            ("cardAuthor", ".creator", false),
            ("detailAuthor", ".creator", false),
            ("detailTag", ".tag", true),
        ] {
            selectors.insert(
                key.to_string(),
                SelectorRule {
                    selector: selector.to_string(),
                    extract: "text".to_string(),
                    multiple,
                },
            );
        }
        assert_eq!(
            parse_listing(html, &with_metadata).unwrap()[0].author,
            "Alice"
        );
        let detail = parse_detail(html, &with_metadata).unwrap();
        assert_eq!(detail.author, "Alice");
        assert_eq!(detail.tags, ["Science"]);
    }

    #[test]
    fn related_titles_can_share_their_truncated_id() {
        let mut source = manifest();
        source.site.as_mut().unwrap().selectors.insert(
            "relatedCard".to_owned(),
            SelectorRule {
                selector: ".related".to_owned(),
                extract: "text".to_owned(),
                multiple: true,
            },
        );
        let prefix = "x".repeat(64);
        let html = format!(
            r#"<h1>Main</h1><div class="related">{prefix}A</div><div class="related">{prefix}B</div>"#
        );
        let related = parse_detail(&html, &source).unwrap().related;
        assert_eq!(related.len(), 2);
        assert_ne!(related[0].title, related[1].title);
        assert_eq!(related[0].id, related[1].id);
    }

    #[test]
    fn id_extraction_accepts_only_watch_query() {
        assert_eq!(extract_video_id("watch?v=abc_12"), Some("abc_12".into()));
        assert_eq!(extract_video_id("?v=abc"), None);
        assert_eq!(
            extract_video_id("https://x/watch?v=abc&x=1"),
            Some("abc".into())
        );
    }

    #[test]
    fn id_extraction_rejects_whitespace_in_the_raw_id() {
        assert_eq!(extract_video_id("watch?v=abc  "), None);
        assert_eq!(extract_video_id("watch?v=abc &x=1"), None);
        assert_eq!(extract_video_id(" watch?v=abc "), None);
        assert_eq!(extract_video_id("watch?v=abc#frag"), Some("abc".into()));
    }
}
