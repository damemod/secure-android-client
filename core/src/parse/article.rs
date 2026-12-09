//! Bounded projection from an article detail document to typed plain text.
use super::{parse_html, ScanBudget};
use crate::error::{CoreError, Result};
use crate::sanitize::{clean_text, clean_text_chars};
use scraper::{ElementRef, Html};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::cell::Cell;

pub const DRAFT_BYTES: usize = 4096;
pub const DOCUMENT_BYTES: usize = 512 * 1024;
const WORK: usize = 512 * 1024;
const BLOCKS: usize = 128;
const BLOCK_CHARS: usize = 1800;
// The text cleaner appends a separator and following character together.
const SCAN_BLOCK_CHARS: usize = BLOCK_CHARS + 2;
const TOTAL_CHARS: usize = 32_000;

#[cfg_attr(feature = "authoring-schema", derive(schemars::JsonSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "format", rename_all = "snake_case", deny_unknown_fields)]
pub enum ArticleRecipe {
    ArticleHtml1 {
        #[cfg_attr(
            feature = "authoring-schema",
            schemars(regex(pattern = "^[A-Za-z0-9_-]{1,64}$"))
        )]
        body_id: String,
    },
    ArticleJson1 {
        #[cfg_attr(feature = "authoring-schema", schemars(length(max = 160)))]
        blocks: String,
    },
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum BlockKind {
    Heading,
    Paragraph,
    Quote,
    ListItem,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct ArticleBlock {
    pub kind: BlockKind,
    pub text: String,
}

#[derive(Debug, Serialize, PartialEq, Eq)]
pub struct Article {
    pub blocks: Vec<ArticleBlock>,
}

fn rejected() -> CoreError {
    CoreError::Parse("invalid or oversized article body".into())
}

pub fn project(recipe: &ArticleRecipe, raw: &str) -> Result<Article> {
    guard_size(raw)?;
    let blocks = match recipe {
        ArticleRecipe::ArticleHtml1 { body_id } => html_blocks(body_id, &parse_html(raw)?)?,
        ArticleRecipe::ArticleJson1 { blocks } => {
            json_blocks(blocks, &crate::json_parse::bounded_document(raw)?)?
        }
    };
    Ok(Article { blocks })
}

pub(crate) fn guard_size(raw: &str) -> Result<()> {
    if raw.len() > DOCUMENT_BYTES {
        Err(rejected())
    } else {
        Ok(())
    }
}

pub(crate) fn validate_body_id(body_id: &str) -> Result<()> {
    if !(1..=64).contains(&body_id.len())
        || !body_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        return Err(rejected());
    }
    Ok(())
}

fn nonempty(out: Vec<ArticleBlock>) -> Result<Vec<ArticleBlock>> {
    if out.is_empty() {
        Err(rejected())
    } else {
        Ok(out)
    }
}

fn kind(tag: &str) -> Option<BlockKind> {
    Some(match tag {
        "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => BlockKind::Heading,
        "p" => BlockKind::Paragraph,
        "blockquote" => BlockKind::Quote,
        "li" => BlockKind::ListItem,
        _ => return None,
    })
}

fn hidden(element: ElementRef<'_>) -> bool {
    let e = element.value();
    matches!(
        e.name(),
        "script" | "style" | "template" | "noscript" | "iframe" | "svg" | "button" | "form"
    ) || e.attr("hidden").is_some()
        || e.attr("aria-hidden") == Some("true")
}

pub(crate) fn html_blocks(body_id: &str, html: &Html) -> Result<Vec<ArticleBlock>> {
    validate_body_id(body_id)?;
    let budget = ScanBudget(Cell::new(Some(WORK)));
    let mut roots = html
        .tree
        .nodes()
        .take_while(|_| budget.spend(1))
        .filter_map(ElementRef::wrap)
        .filter(|e| e.value().attr("id") == Some(body_id));
    let body = roots.next().ok_or_else(rejected)?;
    if roots.next().is_some()
        || body.ancestors().filter_map(ElementRef::wrap).any(hidden)
        || hidden(body)
    {
        return Err(rejected());
    }
    budget.check()?;

    let mut out = Vec::new();
    let mut total = 0;
    // A body root that is itself a text block has no qualifying descendant to
    // project. Project the root once, using the same hidden-content filter as
    // descendants; nested blocks stay owned by this outer block.
    let candidates = std::iter::once(body).chain(
        body.descendants()
            .skip(1)
            .take_while(|_| budget.spend(1))
            .filter_map(ElementRef::wrap),
    );
    for candidate in candidates {
        let Some(block_kind) = kind(candidate.value().name()) else {
            continue;
        };
        // The outer block owns its nested text; do not emit nested paragraphs again.
        if hidden(candidate)
            || candidate
                .ancestors()
                .take_while(|a| a.id() != body.id() && budget.spend(1))
                .filter_map(ElementRef::wrap)
                .any(|parent| hidden(parent) || kind(parent.value().name()).is_some())
        {
            continue;
        }
        let mut chars = String::new();
        let mut emitted = false;
        let mut last_nested_block = None;
        for node in candidate
            .descendants()
            .skip(1)
            .take_while(|_| budget.spend(1))
        {
            let Some(text) = node.value().as_text() else {
                continue;
            };
            let ancestors: Vec<_> = node
                .ancestors()
                .take_while(|a| a.id() != candidate.id() && budget.spend(1))
                .filter_map(ElementRef::wrap)
                .collect();
            if ancestors.iter().copied().any(hidden) {
                continue;
            }
            // Nested block boundaries are the only safe place to synthesize a
            // separator. Inline element boundaries must stay as authored:
            // "Intro <a>label</a>." must not become "Intro label .".
            let nested_block = ancestors
                .iter()
                .find(|parent| kind(parent.value().name()).is_some())
                .map(|parent| parent.id());
            if emitted && nested_block != last_nested_block {
                chars.push(' ');
            }
            for ch in text.chars() {
                if !budget.spend(ch.len_utf8()) {
                    break;
                }
                chars.push(ch);
            }
            emitted = !text.is_empty();
            last_nested_block = nested_block;
            budget.check()?;
        }
        let text = clean_text_chars(chars.chars(), SCAN_BLOCK_CHARS, chars.len().min(64));
        budget.check()?;
        push(&mut out, &mut total, block_kind, text)?;
        if candidate.id() == body.id() {
            break;
        }
    }
    budget.check()?;
    nonempty(out)
}

pub(crate) fn json_blocks(pointer: &str, document: &Value) -> Result<Vec<ArticleBlock>> {
    crate::plugin::validate_json_pointer(pointer)?;
    let rows = document
        .pointer(pointer)
        .and_then(serde_json::Value::as_array)
        .filter(|rows| rows.len() <= BLOCKS)
        .ok_or_else(rejected)?;
    let mut out = Vec::new();
    let mut total = 0;
    let mut examined = 0usize;
    for row in rows {
        let serde_json::Value::Object(fields) = row else {
            return Err(rejected());
        };
        if fields.len() != 2 {
            return Err(rejected());
        }
        let kind = fields.get("kind").ok_or_else(rejected)?;
        let kind: BlockKind = serde_json::from_value(kind.clone()).map_err(|_| rejected())?;
        let raw_text = fields
            .get("text")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(rejected)?;
        examined = examined
            .checked_add(raw_text.len())
            .filter(|n| *n <= WORK)
            .ok_or_else(rejected)?;
        push(
            &mut out,
            &mut total,
            kind,
            clean_text(raw_text, SCAN_BLOCK_CHARS),
        )?;
    }
    nonempty(out)
}

fn push(
    out: &mut Vec<ArticleBlock>,
    total: &mut usize,
    kind: BlockKind,
    text: String,
) -> Result<()> {
    if text.is_empty() {
        return Ok(());
    }
    let chars = text.chars().count();
    if chars > BLOCK_CHARS || out.len() == BLOCKS || *total + chars > TOTAL_CHARS {
        return Err(rejected());
    }
    *total += chars;
    out.push(ArticleBlock { kind, text });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn html() -> ArticleRecipe {
        ArticleRecipe::ArticleHtml1 {
            body_id: "entry".into(),
        }
    }

    fn json_recipe() -> ArticleRecipe {
        ArticleRecipe::ArticleJson1 {
            blocks: "/data/blocks".into(),
        }
    }

    #[test]
    fn nested_block_text_keeps_word_boundaries_without_splitting_inline_text() {
        let article = project(
            &html(),
            r#"<article id="entry"><blockquote><p>First.</p><p>Second.</p></blockquote><p>Intro <a>label</a>.</p></article>"#,
        )
        .unwrap();
        let blocks: Vec<_> = article
            .blocks
            .iter()
            .map(|b| (b.kind, b.text.as_str()))
            .collect();
        assert_eq!(
            blocks,
            vec![
                (BlockKind::Quote, "First. Second."),
                (BlockKind::Paragraph, "Intro label."),
            ]
        );
    }

    #[test]
    fn visible_text_block_root_is_projected_once_without_duplicate_nested_blocks() {
        let article = project(
            &html(),
            r#"<blockquote id="entry"><p>正<b>文</b>.</p><p>Next.</p></blockquote>"#,
        )
        .unwrap();
        assert_eq!(
            article.blocks,
            vec![ArticleBlock {
                kind: BlockKind::Quote,
                text: "正文. Next.".into(),
            }]
        );
    }

    #[test]
    fn html_projects_visible_text_in_document_order_without_attributes_or_nested_duplicates() {
        let article = project(&html(), r#"
            <p>Outside</p>
            <article id="entry">
              <h1>Title</h1>
              <p>Intro <a href="https://example.invalid/action">label</a><script>ignored</script>.</p>
              <blockquote><p>Quoted</p></blockquote>
              <ul><li>First</li><li>Second</li></ul>
              <div hidden><p>Invisible</p></div>
            </article>"#).unwrap();
        let blocks: Vec<_> = article
            .blocks
            .iter()
            .map(|b| (b.kind, b.text.as_str()))
            .collect();
        assert_eq!(
            blocks,
            vec![
                (BlockKind::Heading, "Title"),
                (BlockKind::Paragraph, "Intro label."),
                (BlockKind::Quote, "Quoted"),
                (BlockKind::ListItem, "First"),
                (BlockKind::ListItem, "Second"),
            ]
        );
    }

    #[test]
    fn ambiguous_missing_and_hidden_article_roots_fail_closed() {
        for raw in [
            r#"<article id="entry"><p>One</p></article><article id="entry"><p>Two</p></article>"#,
            r#"<article id="other"><p>One</p></article>"#,
            r#"<div hidden><article id="entry"><p>One</p></article></div>"#,
            r#"<article id="entry"><p hidden>One</p></article>"#,
        ] {
            assert!(project(&html(), raw).is_err());
        }
        assert!(project(
            &ArticleRecipe::ArticleHtml1 {
                body_id: "a > b".into()
            },
            ""
        )
        .is_err());
    }

    #[test]
    fn json_only_accepts_typed_blocks_without_destinations() {
        let good = json!({"data":{"blocks":[{"kind":"heading","text":" Header "},{"kind":"paragraph","text":"Text <tag>"}]}});
        let parsed = project(&json_recipe(), &good.to_string()).unwrap();
        assert_eq!(parsed.blocks[0].text, "Header");
        assert_eq!(parsed.blocks[1].text, "Text <tag>");
        for bad in [
            json!({"data":{"blocks":[]}}),
            json!({"data":{"blocks":{"kind":"heading","text":"Title"}}}),
            json!({"data":{"blocks":[{"kind":"image","text":"Photo"}]}}),
            json!({"data":{"blocks":[{"kind":"paragraph","text":"Text","url":"https://example.invalid"}]}}),
            json!({"data":{"blocks":[{"kind":"paragraph","text":123}]}}),
        ] {
            assert!(project(&json_recipe(), &bad.to_string()).is_err());
        }
    }

    #[test]
    fn both_formats_reject_over_budget_without_partial_output() {
        let ok = "字".repeat(BLOCK_CHARS);
        let oversize = format!("{ok}字");
        let html_doc = |text: &str| format!(r#"<article id="entry"><p>{text}</p></article>"#);
        let json_doc = |rows: Vec<serde_json::Value>| json!({"data":{"blocks":rows}}).to_string();
        assert!(project(&html(), &html_doc(&ok)).is_ok());
        assert!(project(&html(), &html_doc(&oversize)).is_err());
        let separated = format!("{ok} 字");
        assert!(project(&html(), &html_doc(&separated)).is_err());
        assert!(project(
            &json_recipe(),
            &json_doc(vec![json!({"kind":"paragraph","text":separated})])
        )
        .is_err());
        assert!(project(
            &json_recipe(),
            &json_doc(vec![json!({"kind":"paragraph","text":oversize})])
        )
        .is_err());
        assert!(project(
            &html(),
            &format!(
                r#"<article id="entry">{}</article>"#,
                "<p>x</p>".repeat(BLOCKS + 1)
            )
        )
        .is_err());
        assert!(project(
            &json_recipe(),
            &json_doc(vec![json!({"kind":"paragraph","text":"x"}); BLOCKS + 1])
        )
        .is_err());
        assert!(project(
            &json_recipe(),
            &json_doc(vec![json!({"kind":"paragraph","text":ok}); 18])
        )
        .is_err());
        assert!(project(&html(), &" ".repeat(DOCUMENT_BYTES + 1)).is_err());
    }
}
