use quick_xml::{
    events::{BytesStart, Event},
    name::ResolveResult,
    NsReader,
};
use std::collections::BTreeSet;
use url::Url;

const ATOM: &str = "http://www.w3.org/2005/Atom";
const MAX_INPUT: usize = 256 * 1024;
const MAX_DEPTH: usize = 16;
const MAX_ROWS: usize = 96;
const MAX_FIELD: usize = 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FeedError {
    Shape,
    RestrictedXml,
    Limit,
    Identity,
}
type Result<T> = std::result::Result<T, FeedError>;

/// Explicit source policy. Raw feed links are never returned to a caller.
struct PathPolicy<'a> {
    pub host: &'a str,
    pub prefix: &'a str,
}

#[derive(Debug, PartialEq, Eq)]
struct Card {
    pub id: String,
    pub title: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Node {
    Rss,
    Channel,
    Atom,
    RssItem,
    AtomItem,
    Title,
    LinkText,
    Other,
}

#[derive(Default)]
struct Candidate {
    title: Option<String>,
    link: Option<String>,
}

fn node(parent: Option<Node>, atom: bool, name: &str) -> Node {
    match (parent, atom, name) {
        (None, false, "rss") => Node::Rss,
        (None, true, "feed") => Node::Atom,
        (Some(Node::Rss), false, "channel") => Node::Channel,
        (Some(Node::Channel), false, "item") => Node::RssItem,
        (Some(Node::Atom), true, "entry") => Node::AtomItem,
        (Some(Node::RssItem), false, "title") | (Some(Node::AtomItem), true, "title") => {
            Node::Title
        }
        (Some(Node::RssItem), false, "link") => Node::LinkText,
        _ => Node::Other,
    }
}

fn attributes(tag: &BytesStart<'_>) -> Result<Vec<(String, String)>> {
    let mut output = Vec::new();
    for attr in tag.attributes() {
        // Keep duplicate detection enabled and limit work per element.
        if output.len() == 24 {
            return Err(FeedError::Limit);
        }
        let attr = attr.map_err(|_| FeedError::Shape)?;
        if attr.value.len() > MAX_FIELD {
            return Err(FeedError::Limit);
        }
        let value = attr
            .normalized_value(quick_xml::XmlVersion::Explicit1_0)
            .map_err(|_| FeedError::RestrictedXml)?;
        output.push((attr.key.as_ref().to_owned(), value.into_owned()));
    }
    Ok(output)
}

fn set(slot: &mut Option<String>, value: String) -> Result<()> {
    if slot.replace(value).is_some() {
        return Err(FeedError::Shape);
    }
    Ok(())
}

fn push_text(text: &mut String, value: &str) -> Result<()> {
    if text.len() + value.len() > MAX_FIELD {
        return Err(FeedError::Limit);
    }
    text.push_str(value);
    Ok(())
}

fn bind_id(policy: &PathPolicy<'_>, link: &str) -> Result<String> {
    let url = Url::parse(link.trim()).map_err(|_| FeedError::Identity)?;
    if url.scheme() != "https"
        || url.host_str() != Some(policy.host)
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port().is_some()
    {
        return Err(FeedError::Identity);
    }
    let id = url
        .path()
        .strip_prefix(policy.prefix)
        .ok_or(FeedError::Identity)?;
    if !(1..=128).contains(&id.len())
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        return Err(FeedError::Identity);
    }
    Ok(id.to_owned())
}

fn project(input: &str, policy: &PathPolicy<'_>) -> Result<Vec<Card>> {
    if input.len() > MAX_INPUT {
        return Err(FeedError::Limit);
    }
    if !valid_prefix(policy.prefix) {
        return Err(FeedError::Identity);
    }
    let mut xml = NsReader::from_str(input);
    let config = xml.config_mut();
    config.expand_empty_elements = true;
    config.check_comments = true;
    let mut nodes = Vec::new();
    let mut rows = Vec::new();
    let mut seen = BTreeSet::new();
    let mut root = None;
    let mut channels = 0;
    let mut declared = false;
    let mut entry = Candidate::default();
    let mut text = String::new();
    loop {
        let (ns, event) = xml.read_resolved_event().map_err(|_| FeedError::Shape)?;
        match event {
            Event::Start(tag) => {
                if nodes.len() == MAX_DEPTH {
                    return Err(FeedError::Limit);
                }
                let parent = nodes.last().copied();
                if matches!(parent, Some(Node::Title | Node::LinkText)) {
                    return Err(FeedError::Shape);
                }
                if matches!(ns, ResolveResult::Unknown(_)) {
                    return Err(FeedError::Shape);
                }
                let atom = matches!(ns, ResolveResult::Bound(n) if n.as_ref() == ATOM);
                let unbound = matches!(ns, ResolveResult::Unbound);
                let current = if atom || unbound {
                    node(parent, atom, tag.local_name().as_ref())
                } else {
                    Node::Other
                };
                let attrs = attributes(&tag)?;
                let attr = |key: &str| {
                    attrs
                        .iter()
                        .find(|(k, _)| k == key)
                        .map(|(_, v)| v.as_str())
                };
                if parent.is_none() {
                    if root.is_some() || !matches!(current, Node::Rss | Node::Atom) {
                        return Err(FeedError::Shape);
                    }
                    if current == Node::Rss && attr("version") != Some("2.0") {
                        return Err(FeedError::Shape);
                    }
                    root = Some(current);
                }
                match current {
                    Node::Title => {
                        if atom
                            && parent == Some(Node::AtomItem)
                            && !attr("type").is_none_or(|value| value == "text")
                        {
                            return Err(FeedError::Shape);
                        }
                        text.clear();
                    }
                    Node::LinkText => text.clear(),
                    Node::Channel => {
                        channels += 1;
                        if channels != 1 {
                            return Err(FeedError::Shape);
                        }
                    }
                    Node::RssItem | Node::AtomItem => {
                        if rows.len() == MAX_ROWS {
                            return Err(FeedError::Limit);
                        }
                        entry = Candidate::default();
                    }
                    _ => {}
                }
                if atom
                    && parent == Some(Node::AtomItem)
                    && tag.local_name().as_ref() == "link"
                    && attr("rel").is_none_or(|rel| rel == "alternate")
                {
                    let link = attr("href").ok_or(FeedError::Identity)?;
                    set(&mut entry.link, link.to_owned())?;
                }
                nodes.push(current);
            }
            Event::End(_) => match nodes.pop().ok_or(FeedError::Shape)? {
                Node::Title => set(&mut entry.title, std::mem::take(&mut text))?,
                Node::LinkText => set(&mut entry.link, std::mem::take(&mut text))?,
                Node::RssItem | Node::AtomItem => {
                    let link = entry.link.take().ok_or(FeedError::Identity)?;
                    let id = bind_id(policy, &link)?;
                    let raw = entry.title.take().ok_or(FeedError::Shape)?;
                    let normalized = raw.split_whitespace().collect::<Vec<_>>().join(" ");
                    if normalized.is_empty() || normalized.chars().count() > 200
                        || normalized.chars().any(|ch| ch.is_control() || matches!(ch, '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
                    {
                        return Err(FeedError::Shape);
                    }
                    if !seen.insert(id.clone()) {
                        return Err(FeedError::Identity);
                    }
                    rows.push(Card {
                        id,
                        title: normalized,
                    });
                }
                _ => {}
            },
            Event::Text(value) => {
                if matches!(nodes.last(), Some(Node::Title | Node::LinkText)) {
                    push_text(&mut text, value.as_ref())?;
                } else if nodes.is_empty() && !value.as_ref().trim().is_empty() {
                    return Err(FeedError::Shape);
                }
            }
            Event::CData(value) => {
                if nodes.is_empty() {
                    return Err(FeedError::Shape);
                }
                if matches!(nodes.last(), Some(Node::Title | Node::LinkText)) {
                    push_text(&mut text, value.as_ref())?;
                }
            }
            Event::GeneralRef(reference) => {
                let value = match reference.as_ref() {
                    "amp" => '&',
                    "lt" => '<',
                    "gt" => '>',
                    "quot" => '"',
                    "apos" => '\'',
                    _ => reference
                        .resolve_char_ref()
                        .map_err(|_| FeedError::RestrictedXml)?
                        .ok_or(FeedError::RestrictedXml)?,
                };
                if nodes.is_empty() || value.is_control() && !matches!(value, '\t' | '\n' | '\r') {
                    return Err(FeedError::RestrictedXml);
                }
                if matches!(nodes.last(), Some(Node::Title | Node::LinkText)) {
                    push_text(&mut text, value.encode_utf8(&mut [0; 4]))?;
                }
            }
            Event::Decl(decl) => {
                if declared
                    || root.is_some()
                    || decl.version().ok().as_deref() != Some("1.0")
                    || decl
                        .encoding()
                        .is_some_and(|e| !e.is_ok_and(|e| e.eq_ignore_ascii_case("utf-8")))
                {
                    return Err(FeedError::RestrictedXml);
                }
                declared = true;
            }
            Event::Comment(_) => {}
            Event::DocType(_) | Event::PI(_) => return Err(FeedError::RestrictedXml),
            Event::Empty(_) => return Err(FeedError::Shape),
            Event::Eof => {
                if !nodes.is_empty() || root.is_none() || root == Some(Node::Rss) && channels != 1 {
                    return Err(FeedError::Shape);
                }
                return Ok(rows);
            }
        }
    }
}

pub(crate) fn valid_prefix(prefix: &str) -> bool {
    if prefix == "/" {
        return true;
    }
    if prefix.len() > 128 {
        return false;
    }
    prefix
        .strip_prefix('/')
        .and_then(|rest| rest.strip_suffix('/'))
        .is_some_and(|parts| {
            parts.split('/').all(|part| {
                !part.is_empty()
                    && part
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            })
        })
}

pub(crate) fn home(
    raw: &str,
    domain: &str,
    prefix: &str,
) -> crate::Result<crate::model::HomeContent> {
    let projected = project(
        raw,
        &PathPolicy {
            host: domain,
            prefix,
        },
    )
    .map_err(|_| crate::CoreError::Parse("invalid or oversized source feed".into()))?;
    Ok(crate::model::HomeContent {
        cards: projected
            .into_iter()
            .map(|entry| crate::model::Card {
                id: entry.id,
                title: entry.title,
                ..crate::model::Card::default()
            })
            .collect(),
        ..crate::model::HomeContent::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const POLICY: PathPolicy<'_> = PathPolicy {
        host: "example.invalid",
        prefix: "/story/",
    };

    fn rss(rows: &str) -> String {
        format!("<rss version='2.0'><channel>{rows}</channel></rss>")
    }

    fn row(link: &str) -> String {
        format!("<item><title>Title</title><link>{link}</link></item>")
    }

    #[test]
    fn two_formats_produce_equal_rows_without_exposing_links() {
        let rss = project(
            include_str!("../../../examples/fixtures/article/catalog.rss.xml"),
            &POLICY,
        )
        .unwrap();
        let atom = project(
            include_str!("../../../examples/fixtures/article/catalog.atom.xml"),
            &POLICY,
        )
        .unwrap();
        assert_eq!(rss, atom);
        assert_eq!(
            rss,
            vec![
                Card {
                    id: "entry-1".into(),
                    title: "Field & notes".into()
                },
                Card {
                    id: "entry-2".into(),
                    title: "Field & notes".into()
                },
            ]
        );
    }

    #[test]
    fn empty_catalogs_and_unsupported_root_are_distinct() {
        assert!(project(&rss("<title>Valid empty</title>"), &POLICY)
            .unwrap()
            .is_empty());
        assert!(
            project("<feed xmlns='http://www.w3.org/2005/Atom'/>", &POLICY)
                .unwrap()
                .is_empty()
        );
        assert_eq!(project("<feed/>", &POLICY), Err(FeedError::Shape));
        assert_eq!(
            project("<rss version='1.0'><channel/></rss>", &POLICY),
            Err(FeedError::Shape)
        );
        assert_eq!(
            project("<rss version='2.0'/>", &POLICY),
            Err(FeedError::Shape)
        );
    }

    #[test]
    fn entries_cannot_change_the_host_or_reference_shape() {
        for candidate in [
            "http://example.invalid/story/a",
            "https://unapproved.invalid/story/a",
            "https://example.invalid:8443/story/a",
            "https://example.invalid/archive/a",
            "https://example.invalid/story/a/chapter",
            "https://example.invalid/story/a%20z",
        ] {
            assert_eq!(
                project(&rss(&row(candidate)), &POLICY),
                Err(FeedError::Identity),
                "{candidate}"
            );
        }
    }

    #[test]
    fn duplicate_item_identity_and_multiple_alternate_links_fail() {
        let entry = row("https://example.invalid/story/a");
        assert_eq!(
            project(&rss(&entry.repeat(2)), &POLICY),
            Err(FeedError::Identity)
        );
        let two = "<feed xmlns='http://www.w3.org/2005/Atom'><entry><title>A</title><link href='https://example.invalid/story/a'/><link href='https://example.invalid/story/b'/></entry></feed>";
        assert_eq!(project(two, &POLICY), Err(FeedError::Shape));
    }

    #[test]
    fn atom_titles_accept_only_text_type() {
        let entry = |title: &str| {
            format!(
                "<feed xmlns='http://www.w3.org/2005/Atom'><entry>{title}<link href='https://example.invalid/story/a'/></entry></feed>"
            )
        };
        for title in [
            "<title>A &lt;tag&gt; B</title>",
            "<title type='text'>A &lt;tag&gt; B</title>",
        ] {
            assert_eq!(
                project(&entry(title), &POLICY).unwrap()[0].title,
                "A <tag> B"
            );
        }
        for title in [
            "<title type='html'>A &lt;tag&gt; B</title>",
            "<title type='xhtml'>A &lt;tag&gt; B</title>",
            "<title type='HTML'>A &lt;tag&gt; B</title>",
            "<title type=' text '>A &lt;tag&gt; B</title>",
        ] {
            assert_eq!(project(&entry(title), &POLICY), Err(FeedError::Shape));
        }
    }

    #[test]
    fn nested_markup_and_invalid_document_do_not_yield_partial_results() {
        let entry = row("https://example.invalid/story/a");
        assert_eq!(
            project(
                &rss(&(entry + "<item><title>A<p>B</p></title></item>")),
                &POLICY
            ),
            Err(FeedError::Shape)
        );
        assert_eq!(
            project(&format!("{}{}", rss(""), rss("")), &POLICY),
            Err(FeedError::Shape)
        );
        assert_eq!(
            project(
                "<feed xmlns='http://www.w3.org/2005/Atom'><s:entry/></feed>",
                &POLICY
            ),
            Err(FeedError::Shape)
        );
    }

    #[test]
    fn dtd_processing_instructions_and_unknown_references_are_rejected() {
        for input in [
            format!("<!DOCTYPE rss>{}", rss("")),
            format!("<?local test?>{}", rss("")),
            rss("<item><title>A &amp; B &unknown;</title><link>https://example.invalid/story/a</link></item>"),
        ] {
            assert_eq!(project(&input, &POLICY), Err(FeedError::RestrictedXml));
        }
    }

    #[test]
    fn bounds_input_fields_depth_and_entry_count() {
        assert_eq!(
            project(&" ".repeat(262_145), &POLICY),
            Err(FeedError::Limit)
        );
        assert_eq!(
            project(
                &rss(&format!("<item><title>{}</title></item>", "a".repeat(1025))),
                &POLICY
            ),
            Err(FeedError::Limit)
        );
        assert_eq!(
            project(
                &rss(&format!("{}{}", "<x>".repeat(20), "</x>".repeat(20))),
                &POLICY
            ),
            Err(FeedError::Limit)
        );
        let many = (0..97)
            .map(|i| row(&format!("https://example.invalid/story/{i}")))
            .collect::<String>();
        assert_eq!(project(&rss(&many), &POLICY), Err(FeedError::Limit));
    }
}
