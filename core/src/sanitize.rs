//! Zero-injection text handling. Untrusted bytes from a remote host are reduced
//! to plain text before they cross into the UI layer. No HTML is ever emitted,
//! and no string here is interpreted as code, markup, or a URL to navigate to.

use crate::error::{CoreError, Result};
use regex::Regex;
use std::sync::OnceLock;

/// Characters that can break layout or spoof text when rendered. Kept as a
/// char-level predicate so clean_text can strip them in a single pass without
/// running a regex per character (the UI renders RTL, so bidi controls are
/// treated as dangerous alongside zero-width joiners and C0 controls).
fn is_unsafe_char(ch: char) -> bool {
    let c = ch as u32;
    c <= 0x08
        || c == 0x0b
        || c == 0x0c
        || (0x0e..=0x1f).contains(&c)
        || c == 0x7f
        || c == 0x061c
        || c == 0x200e
        || c == 0x200f
        || (0x202a..=0x202e).contains(&c)
        || (0x2066..=0x2069).contains(&c)
        || (0x200b..=0x200d).contains(&c)
        || c == 0xfeff
}

/// Whether cleaning a value can produce any visible text without allocation.
pub(crate) fn has_visible_text(input: &str) -> bool {
    input
        .chars()
        .any(|ch| !is_unsafe_char(ch) && !ch.is_whitespace())
}

/// Collapse untrusted input to a single line of plain text. HTML entities are
/// treated as literal characters: the caller passes already-decoded text, so a
/// `<script>` tag becomes inert text, never markup. Control characters that
/// could break log lines or UI layout are removed.
///
/// Single pass: strip unsafe controls, collapse whitespace runs and bound the
/// length in one allocation. The previous two replace_all calls each allocated
/// a full intermediate String, which added up across every parsed card.
pub fn clean_text(input: &str, max_chars: usize) -> String {
    clean_text_chars(
        input.chars(),
        max_chars,
        input.len().min(max_chars.saturating_mul(2)),
    )
}

/// Clean DOM text without concatenating the complete node before truncation.
#[cfg(test)]
pub(crate) fn clean_text_fragments<'a>(
    fragments: impl Iterator<Item = &'a str>,
    max_chars: usize,
) -> String {
    clean_text_chars(fragments.flat_map(str::chars), max_chars, max_chars.min(64))
}

pub(crate) fn clean_text_chars(
    mut chars: impl Iterator<Item = char>,
    max_chars: usize,
    capacity: usize,
) -> String {
    let mut out = String::with_capacity(capacity);
    let mut pending_space = false;
    let mut written = 0usize;
    while written < max_chars {
        let Some(ch) = chars.next() else { break };
        if is_unsafe_char(ch) {
            continue;
        }
        if ch.is_whitespace() {
            if !out.is_empty() {
                pending_space = true;
            }
            continue;
        }
        if pending_space {
            // Do not emit a trailing separator or exceed the limit when the
            // next visible character needs both a space and its own slot.
            if max_chars - written < 2 {
                break;
            }
            out.push(' ');
            pending_space = false;
            written += 1;
        }
        out.push(ch);
        written += 1;
    }
    out
}

/// Detect every inet_aton-style numeric address form. Rust's IpAddr parser
/// only accepts canonical dotted decimal and IPv6, but Android's getaddrinfo
/// also resolves decimal, octal and hexadecimal forms, so a name such as
/// `2130706433` would otherwise slip past the IP-literal rejection and reach
/// a private service.
fn looks_like_ip_literal(host: &str) -> bool {
    if host.parse::<std::net::IpAddr>().is_ok() {
        return true;
    }
    let labels: Vec<&str> = host.split('.').collect();
    if labels.is_empty() || labels.len() > 4 {
        return false;
    }
    labels.iter().all(|label| {
        !label.is_empty()
            && (label.bytes().all(|b| b.is_ascii_digit())
                || (label.len() > 2
                    && label.starts_with("0x")
                    && label[2..].bytes().all(|b| b.is_ascii_hexdigit())))
    })
}

/// Validate that a string is a bare lowercase hostname: no scheme, path, port,
/// userinfo, wildcard, or whitespace. Matching is exact, never suffix-based,
/// so `evil.example.invalid` cannot masquerade as `example.invalid`.
pub fn is_ip_literal(host: &str) -> bool {
    looks_like_ip_literal(host)
}

pub fn valid_host(host: &str) -> bool {
    if host.is_empty() || host.len() > 253 {
        return false;
    }
    // IP literals are never valid hostnames here: accepting one would let a
    // confirmed plugin domain turn into a private-network SSRF target.
    if looks_like_ip_literal(host) {
        return false;
    }
    // The `regex` crate has no lookaround, so the length cap is enforced by
    // the explicit check above rather than a `(?=...)` assertion.
    host_re().is_match(host)
}

fn host_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$")
            .unwrap()
    })
}

/// Extract and validate the host of an https URL. Only `https` is accepted;
/// credentials, non-default ports, and IP literals are rejected. This is the
/// gate every outbound request and every media load passes through.
pub fn allowlisted_host(url: &str, allowed: &[String]) -> Result<String> {
    let parsed = url::Url::parse(url).map_err(|e| CoreError::Parse(e.to_string()))?;
    if parsed.scheme() != "https" {
        return Err(CoreError::CapabilityDenied("only https is allowed".into()));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(CoreError::CapabilityDenied("credentials in url".into()));
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| CoreError::Parse("missing host".into()))?
        .to_ascii_lowercase();
    if !valid_host(&host) {
        return Err(CoreError::CapabilityDenied(format!("invalid host: {host}")));
    }
    if !allowed.iter().any(|h| h == &host) {
        return Err(CoreError::HostNotAllowed(host));
    }
    Ok(host)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_is_inert() {
        let raw = "  <script>alert('x')</script>\n\u{0000}hello&nbsp;world  ";
        let out = clean_text(raw, 200);
        assert_eq!(out, "<script>alert('x')</script> hello&nbsp;world");
        assert!(!out.contains('\n'));
        assert!(!out.contains('\u{0000}'));
    }

    #[test]
    fn bidi_and_zero_width_characters_are_removed() {
        // A right-to-left override could render "evil.txt" as a trusted-looking
        // string; zero-width joiners can hide characters. Both must be stripped.
        let raw = "safe\u{202E}txt.evil\u{202C} a\u{200B}b\u{200D}c\u{FEFF}d\u{2066}x";
        let out = clean_text(raw, 200);
        assert!(!out.contains('\u{202E}'));
        assert!(!out.contains('\u{202C}'));
        assert!(!out.contains('\u{200B}'));
        assert!(!out.contains('\u{200D}'));
        assert!(!out.contains('\u{FEFF}'));
        assert!(!out.contains('\u{2066}'));
        assert_eq!(out, "safetxt.evil abcdx");
    }

    #[test]
    fn text_is_bounded() {
        let out = clean_text(&"x".repeat(1000), 64);
        assert_eq!(out.chars().count(), 64);
    }

    #[test]
    fn whitespace_at_limit_does_not_overrun_or_leave_trailing_space() {
        assert_eq!(clean_text("a b", 2), "a");
        assert_eq!(clean_text("a b", 3), "a b");
        assert_eq!(clean_text("界 \u{202e}字", 2), "界");
    }

    #[test]
    fn fragment_cleaning_keeps_text_rules_across_node_boundaries() {
        let parts = ["  Hello\u{202e}", " \n", "世界\u{200b}!  "];
        assert_eq!(clean_text_fragments(parts.into_iter(), 300), "Hello 世界!");
        assert_eq!(clean_text_fragments(parts.into_iter(), 6), "Hello");
        assert_eq!(clean_text_fragments(parts.into_iter(), 7), "Hello 世");
    }

    #[test]
    fn fragment_cleaning_stops_before_reading_the_unused_tail() {
        let fragments = std::iter::once("abc").chain(std::iter::once_with(|| {
            panic!("unneeded text must not be read")
        }));
        assert_eq!(clean_text_fragments(fragments, 3), "abc");
    }

    #[test]
    fn host_validation_is_exact() {
        assert!(valid_host("example.invalid"));
        assert!(!valid_host("https://example.invalid"));
        assert!(!valid_host("example.invalid/path"));
        assert!(!valid_host("*.example.invalid"));
        assert!(!valid_host("EXAMPLE.INVALID"));
        assert!(!valid_host("127.0.0.1"));
    }

    #[test]
    fn numeric_ip_forms_are_rejected() {
        // getaddrinfo on Android resolves these to loopback/private addresses.
        assert!(!valid_host("2130706433"));
        assert!(!valid_host("0177.0.0.1"));
        assert!(!valid_host("0x7f000001"));
        assert!(!valid_host("3232235777"));
        // An all-numeric label inside a real multi-label name stays valid.
        assert!(valid_host("cdn123.example.invalid"));
    }

    #[test]
    fn allowlist_rejects_suffix_confusion() {
        let allowed = vec!["example.invalid".to_string()];
        assert!(allowlisted_host("https://example.invalid/x", &allowed).is_ok());
        assert!(allowlisted_host("https://evil-example.invalid/x", &allowed).is_err());
        assert!(allowlisted_host("https://sub.example.invalid/x", &allowed).is_err());
        assert!(allowlisted_host("http://example.invalid/x", &allowed).is_err());
        assert!(allowlisted_host("https://user@example.invalid/x", &allowed).is_err());
    }
}
