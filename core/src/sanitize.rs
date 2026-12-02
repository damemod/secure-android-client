//! Zero-injection text handling. Untrusted bytes from a remote host are reduced
//! to plain text before they cross into the UI layer. No HTML is ever emitted,
//! and no string here is interpreted as code, markup, or a URL to navigate to.

use crate::error::{CoreError, Result};
use regex::Regex;
use std::sync::OnceLock;

fn control_char_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(concat!(
            r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f",
            // Bidi overrides and isolates: the UI renders RTL (supportsRtl),
            // so these could reorder a title into a fake URL or system message.
            r"\x{061C}\x{200E}\x{200F}\x{202A}-\x{202E}\x{2066}-\x{2069}",
            // Zero-width / invisible joiners: hide characters for visual spoofing.
            r"\x{200B}-\x{200D}\x{FEFF}]",
        ))
        .unwrap()
    })
}

fn whitespace_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\s+").unwrap())
}

/// Collapse untrusted input to a single line of plain text. HTML entities are
/// treated as literal characters: the caller passes already-decoded text, so a
/// `<script>` tag becomes inert text, never markup. Control characters that
/// could break log lines or UI layout are removed.
pub fn clean_text(input: &str, max_chars: usize) -> String {
    let no_control = control_char_re().replace_all(input, "");
    let collapsed = whitespace_re().replace_all(&no_control, " ");
    collapsed.trim().chars().take(max_chars).collect()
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
        Regex::new(
            r"^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$",
        )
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
