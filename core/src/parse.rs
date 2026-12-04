//! Zero-injection parsing. All text is extracted as plain strings through
//! clean_text; no HTML, attribute value, or script reaches the UI unescaped.
//! Selectors are supplied by a validated declarative plugin spec.

use crate::error::{CoreError, Result};
use crate::model::{Card, Detail, PluginManifest, SelectorRule, Source};
use crate::sanitize::{clean_text, clean_text_fragments};
use scraper::{ElementRef, Html, Selector};
use std::collections::{HashMap, HashSet};

fn compile(sel: &str) -> Result<Selector> {
    Selector::parse(sel).map_err(|e| CoreError::Parse(format!("selector {sel}: {e:?}")))
}

/// Compiled selectors for one manifest. Selectors come from the plugin spec and
/// never change during a single parse, so compile each once up front instead of
/// recompiling it for every card (previously ~5N Selector::parse calls per page).
struct RuleSet {
    compiled: HashMap<String, Selector>,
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

    fn selector(&self, key: &str) -> Result<&Selector> {
        self.compiled
            .get(key)
            .ok_or_else(|| CoreError::Parse(format!("missing selector: {key}")))
    }

    /// Owned rule plus the selector compiled from it, borrowed from this set.
    fn rule_and_selector<'a>(
        &'a self,
        m: &PluginManifest,
        key: &str,
    ) -> Result<(SelectorRule, &'a Selector)> {
        Ok((self.rule(m, key)?.clone(), self.selector(key)?))
    }
}

/// Collect only the values the v1 field consumes. A single-match rule
/// still stops on the first matched element, even when its value is empty.
fn apply_rule(
    element: &ElementRef,
    rule: &SelectorRule,
    sel: &Selector,
    limit: usize,
) -> Result<Vec<String>> {
    let mut out = Vec::new();
    for node in element.select(sel) {
        let value = if rule.extract == "text" {
            clean_text_fragments(node.text(), 300)
        } else if let Some(attr) = rule.extract.strip_prefix("attr:") {
            clean_text(node.value().attr(attr).unwrap_or(""), 1024)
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
    Ok(out)
}

fn card_from(element: &ElementRef, m: &PluginManifest, rules: &RuleSet) -> Result<Card> {
    let title = {
        let (rule, sel) = rules.rule_and_selector(m, "cardTitle")?;
        apply_rule(element, &rule, sel, 1)?
            .into_iter()
            .next()
            .unwrap_or_default()
    };
    if title.is_empty() {
        return Err(CoreError::Parse("card has no title".into()));
    }
    let link = {
        let (rule, sel) = rules.rule_and_selector(m, "cardLink")?;
        apply_rule(element, &rule, sel, 1)?
            .into_iter()
            .next()
            .unwrap_or_default()
    };
    let thumb = rules
        .rule_and_selector(m, "cardThumb")
        .ok()
        .and_then(|(rule, sel)| apply_rule(element, &rule, sel, 1).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let duration = rules
        .rule_and_selector(m, "cardDuration")
        .ok()
        .and_then(|(rule, sel)| apply_rule(element, &rule, sel, 1).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let author = rules
        .rule_and_selector(m, "cardAuthor")
        .ok()
        .and_then(|(r, sel)| apply_rule(element, &r, sel, 1).ok())
        .and_then(|values| values.into_iter().next())
        .map(|value| clean_text(&value, 100))
        .unwrap_or_default();
    let id = extract_video_id(&link).unwrap_or_else(|| clean_text(&title, 64));
    let mut badges = Vec::new();
    if let Ok((rule, sel)) = rules.rule_and_selector(m, "cardBadge") {
        if let Ok(values) = apply_rule(element, &rule, sel, 4) {
            badges = values;
        }
    }
    Ok(Card {
        id,
        title,
        thumb,
        duration,
        badges,
        author,
        source_id: String::new(),
        source_checksum: String::new(),
    })
}

/// Return the watch id from an html-escaped or raw watch link. Only the exact
/// `watch?v=` query form is recognized; anything else is treated as untrusted.
pub fn extract_video_id(link: &str) -> Option<String> {
    let marker = "watch?v=";
    let i = link.find(marker)?;
    let raw = &link[i + marker.len()..];
    let id: String = raw
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .collect();
    if id.is_empty() {
        None
    } else {
        Some(clean_text(&id, 64))
    }
}

pub fn parse_listing(html: &str, m: &PluginManifest) -> Result<Vec<Card>> {
    if let Some(site) = &m.site {
        match site.document_format.as_str() {
            "json" => return crate::json_parse::listing(html, site),
            "html" => {}
            _ => return Err(CoreError::Parse("unknown document format".into())),
        }
    }
    let doc = Html::parse_document(html);
    let rules = RuleSet::new(m)?;
    let card_sel = rules.selector("card")?;
    let mut cards = Vec::new();
    let mut seen = HashSet::new();
    for element in doc.select(card_sel) {
        match card_from(&element, m, &rules) {
            Ok(card) => {
                if seen.insert(card.id.clone()) {
                    cards.push(card);
                }
            }
            Err(CoreError::Parse(reason)) if reason == "card has no title" => {}
            Err(e) => return Err(e),
        }
    }
    Ok(cards)
}

pub fn parse_detail(html: &str, m: &PluginManifest) -> Result<Detail> {
    if let Some(site) = &m.site {
        match site.document_format.as_str() {
            "json" => return crate::json_parse::detail(html, site),
            "html" => {}
            _ => return Err(CoreError::Parse("unknown document format".into())),
        }
    }
    let doc = Html::parse_document(html);
    let rules = RuleSet::new(m)?;
    let title = {
        let (rule, sel) = rules.rule_and_selector(m, "detailTitle")?;
        apply_rule(&doc.root_element(), &rule, sel, 1)?
            .into_iter()
            .next()
            .unwrap_or_default()
    };
    if title.is_empty() {
        return Err(CoreError::Parse("detail has no title".into()));
    }

    let mut sources = Vec::new();
    let media_hosts = m
        .site
        .as_ref()
        .map(|site| site.media_hosts.as_slice())
        .unwrap_or_default();
    if let Ok(sel) = rules.selector("playerSource") {
        let mut seen = HashSet::new();
        for node in doc.select(sel) {
            let url = node
                .value()
                .attr("src")
                .map(|s| clean_text(s, 2048))
                .unwrap_or_default();
            // Filter declared media hosts here. Current user confirmation
            // is checked when the host authorizes a media action.
            if seen.contains(&url) || crate::net::assert_allowlisted(&url, media_hosts).is_err() {
                continue;
            }
            seen.insert(url.clone());
            let label = node
                .value()
                .attr("size")
                .map(|s| clean_text(s, 16))
                .unwrap_or_default();
            let quality = Source::numeric_quality(&label);
            sources.push(Source {
                label,
                url,
                quality,
            });
        }
    }
    sources.sort_by_key(|s| std::cmp::Reverse(s.quality));

    let poster = rules
        .rule_and_selector(m, "detailPoster")
        .ok()
        .and_then(|(r, sel)| apply_rule(&doc.root_element(), &r, sel, 1).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let description = rules
        .rule_and_selector(m, "detailDescription")
        .ok()
        .and_then(|(r, sel)| apply_rule(&doc.root_element(), &r, sel, 1).ok())
        .and_then(|v| v.into_iter().next())
        .unwrap_or_default();
    let author = rules
        .rule_and_selector(m, "detailAuthor")
        .ok()
        .and_then(|(r, sel)| apply_rule(&doc.root_element(), &r, sel, 1).ok())
        .and_then(|values| values.into_iter().next())
        .map(|value| clean_text(&value, 100))
        .unwrap_or_default();
    let mut tags = Vec::new();
    if let Ok((r, sel)) = rules.rule_and_selector(m, "detailTag") {
        if let Ok(values) = apply_rule(&doc.root_element(), &r, sel, 12) {
            tags = values;
        }
    }
    let mut related = Vec::new();
    if let Ok((r, sel)) = rules.rule_and_selector(m, "relatedCard") {
        if let Ok(values) = apply_rule(&doc.root_element(), &r, sel, 12) {
            for v in values {
                let related_title = clean_text(&v, 200);
                if related_title.is_empty() {
                    continue;
                }
                if !related.iter().any(|c: &Card| c.title == related_title) {
                    related.push(Card {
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

    Ok(Detail {
        id,
        title,
        poster,
        description,
        sources,
        tags,
        author,
        related,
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
}
