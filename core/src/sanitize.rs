//! Zero-injection text handling. Untrusted bytes from a remote host are reduced
//! to plain text before they cross into the UI layer. No HTML is ever emitted,
//! and no string here is interpreted as code, markup, or a URL to navigate to.

use crate::error::{CoreError, Result};
use regex::Regex;
use std::sync::OnceLock;

fn control_char_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]").unwrap())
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

/// Validate that a string is a bare lowercase hostname: no scheme, path, port,
/// userinfo, wildcard, or whitespace. Matching is exact, never suffix-based,
/// so `evil.example.invalid` cannot masquerade as `example.invalid`.
pub fn valid_host(host: &str) -> bool {
    if host.is_empty() || host.len() > 253 {
        return false;
    }
    // IP literals are never valid hostnames here: accepting one would let a
    // confirmed plugin domain turn into a private-network SSRF target.
    if host.parse::<std::net::IpAddr>().is_ok() {
        return false;
    }
    // The `regex` crate has no lookaround, so the length cap is enforced by
    // the explicit check above rather than a `(?=...)` assertion.
    let host_re = Regex::new(
        r"^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$",
    )
    .unwrap();
    host_re.is_match(host)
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
    fn allowlist_rejects_suffix_confusion() {
        let allowed = vec!["example.invalid".to_string()];
        assert!(allowlisted_host("https://example.invalid/x", &allowed).is_ok());
        assert!(allowlisted_host("https://evil-example.invalid/x", &allowed).is_err());
        assert!(allowlisted_host("https://sub.example.invalid/x", &allowed).is_err());
        assert!(allowlisted_host("http://example.invalid/x", &allowed).is_err());
        assert!(allowlisted_host("https://user@example.invalid/x", &allowed).is_err());
    }
}
