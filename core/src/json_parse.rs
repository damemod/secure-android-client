//! Bounded JSON Pointer extraction for declarative site sources.
//! It interprets data only; all requests and media authorization stay in net.

use crate::error::{CoreError, Result};
use crate::model::{Card, Detail, SiteSpec, Source};
use crate::sanitize::clean_text;
use serde_json::Value;
use std::borrow::Cow;
use std::collections::HashSet;

const MAX_CARDS: usize = 500;
const MAX_SOURCES: usize = 32;
const MAX_TAGS: usize = 12;

fn selected<'a>(root: &'a Value, site: &SiteSpec, key: &str, limit: usize) -> Vec<&'a Value> {
    let Some(rule) = site.selectors.get(key) else {
        return Vec::new();
    };
    if rule.extract != "text" {
        return Vec::new();
    }
    let Some(value) = root.pointer(&rule.selector) else {
        return Vec::new();
    };
    match value {
        Value::Array(values) if rule.multiple => values.iter().take(limit).collect(),
        Value::Array(values) => values.first().into_iter().collect(),
        _ => vec![value],
    }
}

fn scalar(value: &Value, limit: usize) -> String {
    match value {
        Value::String(s) => clean_text(s, limit),
        Value::Number(n) => clean_text(&n.to_string(), limit),
        Value::Bool(v) => v.to_string(),
        _ => String::new(),
    }
}

fn text(root: &Value, site: &SiteSpec, key: &str, limit: usize) -> String {
    selected(root, site, key, 1)
        .first()
        .map(|v| scalar(v, limit))
        .unwrap_or_default()
}

fn texts(root: &Value, site: &SiteSpec, key: &str, count: usize, limit: usize) -> Vec<String> {
    selected(root, site, key, count)
        .into_iter()
        .map(|v| scalar(v, limit))
        .filter(|s| !s.is_empty())
        .collect()
}

fn card_id(root: &Value, site: &SiteSpec) -> String {
    let nodes = selected(root, site, "cardId", 1);
    let Some(value) = nodes.first() else {
        return String::new();
    };
    let raw = match value {
        Value::String(s) => Cow::Borrowed(s.as_str()),
        Value::Number(n) => Cow::Owned(n.to_string()),
        _ => return String::new(),
    };
    // Never truncate or normalize an identifier into a different video ID.
    if raw.chars().take(257).count() > 256 || clean_text(&raw, 256) != raw {
        String::new()
    } else {
        raw.into_owned()
    }
}

pub(crate) fn listing(raw: &str, site: &SiteSpec) -> Result<Vec<Card>> {
    let root: Value = serde_json::from_str(raw)?;
    let mut cards = Vec::new();
    let mut seen = HashSet::new();
    for node in selected(&root, site, "card", MAX_CARDS) {
        let id = card_id(node, site);
        let title = text(node, site, "cardTitle", 300);
        if id.is_empty() || title.is_empty() || !seen.insert(id.clone()) {
            continue;
        }
        cards.push(Card {
            id,
            title,
            thumb: text(node, site, "cardThumb", 1024),
            duration: text(node, site, "cardDuration", 300),
            badges: texts(node, site, "cardBadge", 4, 300),
            author: text(node, site, "cardAuthor", 100),
            source_id: String::new(),
            source_checksum: String::new(),
        });
    }
    Ok(cards)
}

pub(crate) fn detail(raw: &str, site: &SiteSpec) -> Result<Detail> {
    let root: Value = serde_json::from_str(raw)?;
    let title = text(&root, site, "detailTitle", 300);
    if title.is_empty() {
        return Err(CoreError::Parse("detail has no title".into()));
    }
    let mut sources = Vec::new();
    let mut seen = HashSet::new();
    for node in selected(&root, site, "playerSource", MAX_SOURCES) {
        let url = text(node, site, "playerUrl", 2048);
        if crate::net::assert_allowlisted(&url, &site.media_hosts).is_err()
            || !seen.insert(url.clone())
        {
            continue;
        }
        let label = text(node, site, "playerQuality", 16);
        // The Android model represents quality with a signed Int.
        let quality = label
            .parse::<u32>()
            .ok()
            .filter(|v| *v <= i32::MAX as u32)
            .unwrap_or(0);
        sources.push(Source {
            label,
            url,
            quality,
        });
    }
    sources.sort_by_key(|source| std::cmp::Reverse(source.quality));
    let id = sources
        .first()
        .and_then(|s| s.url.split('/').next_back())
        .map(|part| clean_text(part.split('?').next().unwrap_or(""), 64))
        .unwrap_or_else(|| clean_text(&title, 64));
    let mut related = Vec::new();
    for title in texts(&root, site, "relatedCard", MAX_TAGS, 200) {
        if !related.iter().any(|card: &Card| card.title == title) {
            related.push(Card {
                id: clean_text(&title, 64),
                title,
                ..Card::default()
            });
        }
    }
    Ok(Detail {
        id,
        title,
        poster: text(&root, site, "detailPoster", 1024),
        description: text(&root, site, "detailDescription", 300),
        sources,
        tags: texts(&root, site, "detailTag", MAX_TAGS, 300),
        author: text(&root, site, "detailAuthor", 100),
        related,
    })
}
