//! Bounded JSON Pointer extraction for declarative site sources.
//! It interprets data only; all requests and media authorization stay in net.

use crate::error::{CoreError, Result};
use crate::model::{
    Card, Detail, Episode, HomeContent, HomeGroups, SiteSpec, Source, MAX_EPISODE_ROWS,
};
use crate::sanitize::clean_text;
use serde_json::Value;
use std::borrow::Cow;
use std::collections::{BTreeMap, HashSet};

const MAX_CARDS: usize = 500;
const MAX_SOURCES: usize = 32;
const MAX_TAGS: usize = 12;
const MAX_HOME_CATEGORIES: usize = 64;
const MAX_HOME_ANNOUNCEMENTS: usize = 16;

// Cap allocations before materializing an untrusted Value. For valid JSON,
// every child beyond the first in a collection contributes a comma, and
// every nonempty collection contributes an opener. Object keys cost a colon.
// The JSON parser remains the sole authority for syntax and escape validity.
const MAX_STRUCTURE: usize = 100_000;
const MAX_DEPTH: usize = 96;

pub(crate) fn bounded_document(raw: &str) -> Result<Value> {
    let exceeded = || CoreError::Parse("JSON work limit exceeded".into());
    if raw.len() as u64 > crate::net::DOCUMENT_READ_CAP {
        return Err(exceeded());
    }
    let (mut quoted, mut escaped) = (false, false);
    let (mut depth, mut work) = (0usize, 0usize);
    for b in raw.bytes() {
        if quoted {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                quoted = false;
            }
        } else {
            match b {
                b'"' => quoted = true,
                b'[' | b'{' => {
                    depth += 1;
                    work += 1;
                    if depth > MAX_DEPTH {
                        return Err(exceeded());
                    }
                }
                b']' | b'}' => depth = depth.saturating_sub(1),
                b',' | b':' => work += 1,
                _ => {}
            }
            if work > MAX_STRUCTURE {
                return Err(exceeded());
            }
        }
    }
    Ok(serde_json::from_str(raw)?)
}

// A missing object property permits the next alias. A present null, non-object
// parent or invalid array path is a shape error and must not select another field.
fn display_path<'a>(mut node: &'a Value, path: &str) -> Result<Option<&'a Value>> {
    for token in path.split('/').skip(1) {
        let key = token.replace("~1", "/").replace("~0", "~");
        node = match node {
            Value::Object(map) => match map.get(&key) {
                Some(child) => child,
                None => return Ok(None),
            },
            Value::Array(_) => node
                .pointer(&format!("/{token}"))
                .ok_or_else(|| CoreError::Parse("invalid display field path".into()))?,
            _ => return Err(CoreError::Parse("invalid display field parent".into())),
        };
    }
    Ok(Some(node))
}

fn selected<'a>(root: &'a Value, site: &SiteSpec, key: &str, limit: usize) -> Vec<&'a Value> {
    let Some(rule) = site.selectors.get(key) else {
        return Vec::new();
    };
    if rule.extract != "text" {
        return Vec::new();
    }
    let value = if let Some(paths) = site.field_aliases.get(key) {
        std::iter::once(&rule.selector)
            .chain(paths)
            .find_map(|path| display_path(root, path).transpose())
            .and_then(Result::ok)
    } else {
        root.pointer(&rule.selector)
    };
    let Some(value) = value else {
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
    Ok(listing_cards(&bounded_document(raw)?, site))
}

fn listing_cards(root: &Value, site: &SiteSpec) -> Vec<Card> {
    let mut cards = Vec::new();
    let mut seen = HashSet::new();
    for node in selected(root, site, "card", MAX_CARDS) {
        let id = card_id(node, site);
        let title = text(node, site, "cardTitle", 300);
        if id.is_empty() || title.is_empty() || !seen.insert(id.clone()) {
            continue;
        }
        let category_ids = site.categories.as_ref().map(|recipe| {
            let known = |v: &Value| {
                v.as_str()
                    .filter(|id| id.len() <= 64 && recipe.labels.contains_key(*id))
                    .map(str::to_owned)
            };
            match node.pointer(&recipe.field) {
                Some(Value::Array(ids)) => ids.iter().take(4).filter_map(known).collect(),
                Some(value) => known(value).into_iter().collect(),
                None => Vec::new(),
            }
        });
        cards.push(Card {
            category_ids,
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
    cards
}

fn group_rows<'a>(root: &'a Value, pointer: &str, max: usize) -> Option<&'a [Value]> {
    let rows = root.pointer(pointer)?.as_array()?;
    (rows.len() <= max).then_some(rows.as_slice())
}

pub(crate) fn home(raw: &str, site: &SiteSpec, groups: &HomeGroups) -> Result<HomeContent> {
    let root = bounded_document(raw)?;
    if !site
        .selectors
        .get("card")
        .and_then(|rule| root.pointer(&rule.selector))
        .is_some_and(Value::is_array)
    {
        return Err(CoreError::Parse("invalid Home cards".into()));
    }
    let mut category_labels = BTreeMap::new();
    let mut announcements = Vec::new();

    if let Some(pointer) = groups.categories.as_deref() {
        let invalid = || CoreError::Parse("invalid Home category labels".into());
        let recipe = site.categories.as_ref().ok_or_else(invalid)?;
        let rows = group_rows(&root, pointer, MAX_HOME_CATEGORIES).ok_or_else(invalid)?;
        for row in rows {
            let row = row
                .as_object()
                .filter(|row| row.len() == 2)
                .ok_or_else(invalid)?;
            let id = row
                .get("id")
                .and_then(Value::as_str)
                .filter(|id| id.len() <= 64 && recipe.labels.contains_key(*id))
                .ok_or_else(invalid)?;
            let label = row
                .get("label")
                .and_then(Value::as_str)
                .filter(|label| {
                    !label.is_empty() && label.len() <= 128 && clean_text(label, 64) == *label
                })
                .ok_or_else(invalid)?;
            if category_labels
                .insert(id.to_owned(), label.to_owned())
                .is_some()
            {
                return Err(invalid());
            }
        }
    }
    if let Some(pointer) = groups.announcements.as_deref() {
        let invalid = || CoreError::Parse("invalid Home announcements".into());
        let rows = group_rows(&root, pointer, MAX_HOME_ANNOUNCEMENTS).ok_or_else(invalid)?;
        for row in rows {
            let raw = row
                .as_str()
                .filter(|raw| raw.len() <= 512 && raw.chars().count() <= 200)
                .ok_or_else(invalid)?;
            let text = clean_text(raw, 200);
            if text.is_empty() {
                return Err(invalid());
            }
            announcements.push(text);
        }
    }
    Ok(HomeContent {
        cards: listing_cards(&root, site),
        category_labels,
        announcements,
    })
}

fn references(
    root: &Value,
    spec: Option<&crate::model::EpisodeSpec>,
    limit: usize,
) -> Vec<Episode> {
    let Some(spec) = spec else {
        return Vec::new();
    };
    let Some(rows) = root.pointer(&spec.items).and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    rows.iter()
        .take(limit)
        .filter_map(|row| {
            let id = match row.pointer(&spec.id)? {
                Value::String(raw) => Cow::Borrowed(raw.as_str()),
                Value::Number(n) if n.is_u64() => Cow::Owned(n.to_string()),
                _ => return None,
            };
            let title = clean_text(row.pointer(&spec.title)?.as_str()?, 120);
            let mut episode = Episode::from_raw_id(&id, title)?;
            if let Some(raw) = spec
                .group
                .as_ref()
                .and_then(|key| row.pointer(key).and_then(Value::as_str))
                .filter(|raw| raw.len() <= 256)
            {
                episode.group = clean_text(raw, 64);
            }
            if let Some(raw) = spec
                .thumb
                .as_ref()
                .and_then(|p| row.pointer(p))
                .and_then(Value::as_str)
                .filter(|s| s.len() <= 1024)
            {
                episode.thumb = raw.to_owned();
            }
            seen.insert(episode.id.clone()).then_some(episode)
        })
        .collect()
}

pub(crate) fn detail(raw: &str, site: &SiteSpec) -> Result<Detail> {
    let root = bounded_document(raw)?;
    let title = text(&root, site, "detailTitle", 300);
    if title.is_empty() {
        return Err(CoreError::Parse("detail has no title".into()));
    }
    if let Some(recipe) = &site.article_body_v1 {
        let crate::parse::article::ArticleRecipe::ArticleJson1 { blocks } = recipe else {
            return Err(CoreError::Parse(
                "article format does not match document".into(),
            ));
        };
        return Ok(Detail {
            title,
            author: text(&root, site, "detailAuthor", 100),
            tags: texts(&root, site, "detailTag", MAX_TAGS, 300),
            article_blocks: Some(crate::parse::article::json_blocks(blocks, &root)?),
            ..Detail::default()
        });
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
        let quality = Source::numeric_quality(&label);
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
        episodes: references(&root, site.episodes.as_ref(), MAX_EPISODE_ROWS),
        recommendations: references(&root, site.recommendations.as_ref(), 32),
        article_blocks: None,
    })
}

#[cfg(test)]
mod budget_tests {
    use super::*;
    #[test]
    fn preflight_counts_structure_and_ignores_escaped_string_data() {
        let payload = r#"a\",:[{}]"#.repeat(MAX_STRUCTURE);
        let raw = serde_json::to_string(&payload).unwrap();
        assert_eq!(
            bounded_document(&raw).unwrap().as_str(),
            Some(payload.as_str())
        );
        assert!(bounded_document(&format!("[{}0]", "0,".repeat(MAX_STRUCTURE))).is_err());
        assert!(bounded_document(&format!(
            "{}0{}",
            "[".repeat(MAX_DEPTH + 1),
            "]".repeat(MAX_DEPTH + 1)
        ))
        .is_err());
        assert!(bounded_document("[1,]").is_err());
    }
}
