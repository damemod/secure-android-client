//! Allowlisted HTTP client. Every call receives the exact set of hosts the
//! caller has authorized after plugin confirmation. Redirects are disabled so
//! an upstream cannot bounce the client to an unapproved origin. No cookies,
//! no credential store, no environment proxy: the path is explicit and auditable.

use crate::error::{CoreError, Result};
use crate::sanitize::allowlisted_host;
use std::io::Read;
use std::net::IpAddr;

const AGENT: &str = concat!(
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 ",
    "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
);

fn assert_allowed(url: &str, allowed: &[String]) -> Result<String> {
    let parsed =
        url::Url::parse(url).map_err(|e| CoreError::Network(format!("invalid url: {e}")))?;
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(CoreError::CapabilityDenied("credentials in url".into()));
    }
    let host = allowlisted_host(url, allowed)?;
    // Reject ports that could reach a different service on an allowed host.
    if parsed.port().is_some() {
        return Err(CoreError::HostNotAllowed("explicit port".into()));
    }
    if parsed.fragment().is_some() {
        return Err(CoreError::Network("fragment in fetch url".into()));
    }
    Ok(host)
}

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(std::time::Duration::from_secs(10))
        .timeout_read(std::time::Duration::from_secs(20))
        // Never follow a redirect: the target host was not in the allowlist
        // check performed by assert_allowed().
        .redirects(0)
        .build()
}

/// Fetch an allowlisted https document. The body is capped at 8 MiB so a
/// hostile origin cannot exhaust app memory through an oversized response.
pub fn fetch_text(url: &str, allowed: &[String]) -> Result<String> {
    let _host = assert_allowed(url, allowed)?;
    let response = agent()
        .get(url)
        .set("User-Agent", AGENT)
        .set("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.6")
        .set("Sec-Fetch-Dest", "document")
        .set("Sec-Fetch-Mode", "navigate")
        .set("Sec-Fetch-Site", "none")
        .call()
        .map_err(|e| CoreError::Network(format!("GET failed: {e}")))?;
    let mut body = Vec::new();
    response
        .into_reader()
        .take(8 * 1024 * 1024)
        .read_to_end(&mut body)
        .map_err(|e| CoreError::Network(format!("body read failed: {e}")))?;
    String::from_utf8(body).map_err(|e| CoreError::Parse(format!("utf8: {e}")))
}

/// Fetch one byte range of an allowlisted https resource. Returns
/// (http_status, bytes); a 200 means the origin ignored the Range header and
/// the caller must restart the file from zero.
pub fn fetch_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end_inclusive: u64,
) -> Result<(u16, Vec<u8>)> {
    assert_allowed(url, allowed)?;
    if end_inclusive < start {
        return Err(CoreError::Network("invalid range".into()));
    }
    let header = format!("bytes={start}-{end_inclusive}");
    let response = agent()
        .get(url)
        .set("User-Agent", AGENT)
        .set(
            "Accept",
            "video/mp4,application/octet-stream;q=0.9,*/*;q=0.8",
        )
        .set("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.6")
        .set("Sec-Fetch-Dest", "video")
        .set("Sec-Fetch-Mode", "no-cors")
        .set("Sec-Fetch-Site", "cross-site")
        .set("Range", header.as_str())
        .call()
        .map_err(|e| CoreError::Network(format!("range GET failed: {e}")))?;
    let status = response.status();
    let mut body = Vec::new();
    response
        .into_reader()
        .take(16 * 1024 * 1024)
        .read_to_end(&mut body)
        .map_err(|e| CoreError::Network(format!("range read failed: {e}")))?;
    Ok((status, body))
}

/// Fetch one allowlisted image with strict size and content-type handling.
/// Returns (Content-Type, bytes). Redirects are disabled by the shared agent.
pub fn fetch_image(url: &str, allowed: &[String], max_bytes: u64) -> Result<(String, Vec<u8>)> {
    let _host = assert_allowed(url, allowed)?;
    let response = agent()
        .get(url)
        .set("User-Agent", AGENT)
        .set("Accept", "image/png,image/jpeg,image/webp,image/gif")
        .set("Sec-Fetch-Dest", "image")
        .set("Sec-Fetch-Mode", "no-cors")
        .set("Sec-Fetch-Site", "cross-site")
        .call()
        .map_err(|e| CoreError::Network(format!("image GET failed: {e}")))?;
    let content_type = response
        .header("Content-Type")
        .unwrap_or("")
        .to_ascii_lowercase();
    let mut body = Vec::new();
    response
        .into_reader()
        .take(max_bytes + 1)
        .read_to_end(&mut body)
        .map_err(|e| CoreError::Network(format!("image read failed: {e}")))?;
    if body.len() as u64 > max_bytes {
        return Err(CoreError::Network("image too large".into()));
    }
    Ok((content_type, body))
}

pub fn is_allowed_url(url: &str, allowed: &[String]) -> bool {
    assert_allowed(url, allowed).is_ok()
}

/// Host list sanity check used when a plugin is confirmed by the user.
pub fn validate_allowlist(hosts: &[String]) -> Result<()> {
    for h in hosts {
        if h.parse::<IpAddr>().is_ok() {
            return Err(CoreError::HostNotAllowed(h.clone()));
        }
        crate::sanitize::valid_host(h)
            .then_some(())
            .ok_or_else(|| CoreError::HostNotAllowed(h.clone()))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn allow() -> Vec<String> {
        vec!["example.invalid".to_string()]
    }

    #[test]
    fn allowlist_blocks_before_any_network_call() {
        let a = allow();
        assert!(is_allowed_url("https://example.invalid/page", &a));
        assert!(!is_allowed_url("http://example.invalid/page", &a));
        assert!(!is_allowed_url("https://sub.example.invalid/page", &a));
        assert!(!is_allowed_url("https://evil-example.invalid/page", &a));
        assert!(!is_allowed_url("https://other.invalid/page", &a));
        assert!(!is_allowed_url("https://example.invalid:8443/page", &a));
        assert!(!is_allowed_url("https://user@example.invalid/page", &a));
        assert!(!is_allowed_url("https://example.invalid/page", &[]));
    }

    #[test]
    fn allowlist_rejects_ip_and_malformed_hosts() {
        assert!(validate_allowlist(&["example.invalid".into()]).is_ok());
        assert!(validate_allowlist(&["127.0.0.1".into()]).is_err());
        assert!(validate_allowlist(&["*.example.invalid".into()]).is_err());
        assert!(validate_allowlist(&["EXAMPLE.INVALID".into()]).is_err());
    }
}
