//! Allowlisted HTTP client. Every call receives the exact set of hosts the
//! caller has authorized after plugin confirmation. Redirects are disabled so
//! an upstream cannot bounce the client to an unapproved origin. No cookies,
//! no credential store, no environment proxy: the path is explicit and auditable.

use crate::error::{CoreError, Result};
use crate::sanitize::{allowlisted_host, is_ip_literal};
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, ToSocketAddrs};
use std::sync::OnceLock;

const AGENT: &str = concat!(
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 ",
    "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
);

/// Maximum bytes read from one range response. Exposed so callers can detect
/// a clipped response and refuse to persist a truncated file.
pub const RANGE_READ_CAP: u64 = 16 * 1024 * 1024;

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

/// Reject any resolved address outside the public Internet. A confirmed host
/// must never connect to loopback, private, link-local, CGNAT or reserved
/// ranges, even if its DNS answer changes between validation and connect.
fn is_public_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v) => {
            let o = v.octets();
            !(v.is_private()
                || v.is_loopback()
                || v.is_link_local()
                || v.is_unspecified()
                || v.is_multicast()
                || o[0] == 0
                || o[0] >= 224 // multicast + reserved
                || (o[0] == 100 && (64..=127).contains(&o[1]))) // CGNAT 100.64/10
        }
        IpAddr::V6(v) => {
            let o = v.octets();
            // IPv4-mapped (::ffff:a.b.c.d) and legacy IPv4-compatible
            // (::a.b.c.d) forms both embed a v4 address; neither may slip
            // past the v4 policy (e.g. ::7f00:1 is loopback).
            if o[..10].iter().all(|b| *b == 0) && o[10] == 0xff && o[11] == 0xff {
                return is_public_ip(IpAddr::V4(Ipv4Addr::new(o[12], o[13], o[14], o[15])));
            }
            if o[..12].iter().all(|b| *b == 0) && o[12..16].iter().any(|b| *b != 0) {
                return is_public_ip(IpAddr::V4(Ipv4Addr::new(o[12], o[13], o[14], o[15])));
            }
            !(v.is_loopback()
                || v.is_unspecified()
                || v.is_unicast_link_local()
                || v.is_multicast()
                || (o[0] & 0xfe) == 0xfc) // unique local fc00::/7
        }
    }
}

/// Resolve a netloc to public addresses only, and return that exact set to
/// ureq so it connects to the pinned IPs rather than resolving a second time.
/// This closes the DNS-rebinding gap between string validation and connect.
fn public_resolver(netloc: &str) -> std::io::Result<Vec<SocketAddr>> {
    let (host, port) = match netloc.rsplit_once(':') {
        Some((h, p)) if p.bytes().all(|b| b.is_ascii_digit()) => {
            (h, p.parse::<u16>().unwrap_or(443))
        }
        _ => (netloc, 443),
    };
    let resolved: Vec<SocketAddr> = (host, port)
        .to_socket_addrs()?
        .filter(|a| is_public_ip(a.ip()))
        .collect();
    if resolved.is_empty() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            "resolved address is not public",
        ));
    }
    Ok(resolved)
}

fn agent() -> &'static ureq::Agent {
    // One connection pool per process. Rebuilding the Agent for every request
    // discarded keep-alive connections and forced a fresh TLS handshake per
    // chunk/image; a shared Agent reuses sockets across all allowlisted calls.
    // The resolver pins every connection to a public IP validated at resolve
    // time, so a rebinding DNS answer cannot redirect it to internal services.
    static AGENT: OnceLock<ureq::Agent> = OnceLock::new();
    AGENT.get_or_init(|| {
        ureq::AgentBuilder::new()
            .timeout_connect(std::time::Duration::from_secs(10))
            .timeout_read(std::time::Duration::from_secs(20))
            .resolver(public_resolver)
            // Never follow a redirect: the target host was not in the allowlist
            // check performed by assert_allowed().
            .redirects(0)
            .build()
    })
}

/// Resolve a relay address. A loopback relay is an app-owned local service and
/// is resolved as-is; a remote relay must still pin to a public address so a
/// rebinding answer cannot redirect it somewhere unapproved.
fn relay_resolver(netloc: &str) -> std::io::Result<Vec<SocketAddr>> {
    let host_part = netloc.rsplit_once(':').map(|(h, _)| h).unwrap_or(netloc);
    let bare = host_part.trim_start_matches('[').trim_end_matches(']');
    if bare.parse::<IpAddr>().is_ok_and(|ip| ip.is_loopback()) {
        return Ok(netloc.to_socket_addrs()?.collect());
    }
    public_resolver(netloc)
}

fn relay_agent() -> &'static ureq::Agent {
    static RELAY_AGENT: OnceLock<ureq::Agent> = OnceLock::new();
    RELAY_AGENT.get_or_init(|| {
        ureq::AgentBuilder::new()
            .timeout_connect(std::time::Duration::from_secs(10))
            .timeout_read(std::time::Duration::from_secs(20))
            .resolver(relay_resolver)
            .redirects(0)
            .build()
    })
}

/// Fetch an allowlisted document through a user-controlled relay. The relay is
/// a transport only: the caller validates the target against the allowlist
/// separately, so routing through a relay never widens what can be reached.
pub fn fetch_relay_text(relay_base: &str, target: &str) -> Result<String> {
    let relay_url = crate::bridge::build_relay_url(relay_base, target)?;
    let response = relay_agent()
        .get(&relay_url)
        .set("User-Agent", AGENT)
        .set("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
        .call()
        .map_err(|e| CoreError::Network(format!("relay GET failed: {e}")))?;
    let mut body = Vec::new();
    response
        .into_reader()
        .take(8 * 1024 * 1024)
        .read_to_end(&mut body)
        .map_err(|e| CoreError::Network(format!("relay body read failed: {e}")))?;
    String::from_utf8(body).map_err(|e| CoreError::Parse(format!("utf8: {e}")))
}

/// Fetch an allowlisted document using the configured connection mode:
///   direct - only the direct allowlisted https path
///   relay  - only the user-controlled relay
///   auto   - direct first, relay as a fallback
/// The target host allowlist is enforced in every mode before any transport is
/// chosen. An unrecognized mode defaults to the auditable direct path.
pub fn fetch_text_mode(url: &str, allowed: &[String], mode: &str, relay: &str) -> Result<String> {
    assert_allowed(url, allowed)?;
    match mode {
        "relay" => {
            if relay.trim().is_empty() {
                return Err(CoreError::CapabilityDenied(
                    "relay mode needs a relay url".into(),
                ));
            }
            fetch_relay_text(relay, url)
        }
        "auto" => {
            if relay.trim().is_empty() {
                return fetch_text(url, allowed);
            }
            fetch_text(url, allowed).or_else(|_| fetch_relay_text(relay, url))
        }
        _ => fetch_text(url, allowed),
    }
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

/// Public form of the target gate, used by JNI entry points that need to
/// validate a URL against the confirmed allowlist before a media operation.
pub fn assert_allowlisted(url: &str, allowed: &[String]) -> Result<String> {
    assert_allowed(url, allowed)
}

/// Read the total media length without downloading the body. A one-byte Range
/// request is used because some origins reject HEAD; the total comes from
/// Content-Range (`bytes 0-0/TOTAL`) or, failing that, Content-Length.
pub fn media_meta(url: &str, allowed: &[String]) -> Result<(u64, String)> {
    assert_allowed(url, allowed)?;
    let response = agent()
        .get(url)
        .set("User-Agent", AGENT)
        .set(
            "Accept",
            "video/mp4,application/octet-stream;q=0.9,*/*;q=0.8",
        )
        .set("Sec-Fetch-Dest", "video")
        .set("Sec-Fetch-Mode", "no-cors")
        .set("Sec-Fetch-Site", "cross-site")
        .set("Range", "bytes=0-0")
        .call()
        .map_err(|e| CoreError::Network(format!("meta GET failed: {e}")))?;
    let status = response.status();
    let content_type = response
        .header("Content-Type")
        .unwrap_or("video/mp4")
        .split(';')
        .next()
        .unwrap_or("video/mp4")
        .trim()
        .to_ascii_lowercase();
    // Content-Range may end in "/*" (total unknown); treat that as unknown
    // rather than parsing "1" from Content-Length of the 1-byte probe. Any
    // non-2xx response is also unusable for length.
    let from_range = response
        .header("Content-Range")
        .and_then(|cr| cr.rsplit('/').next())
        .and_then(|total| total.parse::<u64>().ok());
    let length = if (200..300).contains(&status) {
        from_range
            .or_else(|| {
                response
                    .header("Content-Length")
                    .and_then(|v| v.parse::<u64>().ok())
            })
            .unwrap_or(0)
    } else {
        0
    };
    // Drain the one-byte body so the socket can be reused by the shared agent.
    let mut sink = Vec::new();
    let _ = response.into_reader().take(2).read_to_end(&mut sink);
    Ok((length, content_type))
}

/// Fetch one byte range of an allowlisted https resource. Returns
/// (http_status, bytes, total). A 200 means the origin ignored the Range
/// header and the caller must restart the file from zero. `total` is the
/// Content-Range total when the origin reports one, otherwise 0 (unknown).
/// Callers must use `total` — not a short body length — to decide completion:
/// a server may legally answer a large requested range with fewer bytes while
/// more data remains.
/// Returns (status, body, Content-Range total, ETag). The ETag lets the
/// downloader detect an origin swapping the resource under an unchanged URL.
pub fn fetch_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end_inclusive: u64,
) -> Result<(u16, Vec<u8>, u64, Option<String>)> {
    assert_allowed(url, allowed)?;
    if end_inclusive < start {
        return Err(CoreError::Network("invalid range".into()));
    }
    let header = format!("bytes={start}-{end_inclusive}");
    // ureq reports >=400 as Err(Status(code, response)). A 416 means the
    // requested range starts at/after EOF and is a normal playback ending, so
    // surface it as a status instead of an error the player treats as fatal.
    let response = match agent()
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
    {
        Ok(r) => r,
        Err(ureq::Error::Status(416, response)) => {
            let total = response
                .header("Content-Range")
                .and_then(|cr| cr.rsplit('/').next())
                .and_then(|t| t.parse::<u64>().ok())
                .unwrap_or(0);
            let etag = response.header("ETag").map(|v| v.to_string());
            return Ok((416, Vec::new(), total, etag));
        }
        Err(e) => return Err(CoreError::Network(format!("range GET failed: {e}"))),
    };
    let status = response.status();
    // Content-Range "bytes start-end/total"; "/*" means unknown. Only a
    // numeric total is trustworthy for a completion decision.
    let total = response
        .header("Content-Range")
        .and_then(|cr| cr.rsplit('/').next())
        .and_then(|t| t.parse::<u64>().ok())
        .unwrap_or(0);
    // ETag identifies the exact remote version. If the origin swaps the
    // resource under the same URL with the same length, a changed ETag invalidates
    // the old checkpoint instead of falsely declaring the file complete.
    let etag = response.header("ETag").map(|v| v.to_string());
    let mut body = Vec::new();
    response
        .into_reader()
        .take(RANGE_READ_CAP)
        .read_to_end(&mut body)
        .map_err(|e| CoreError::Network(format!("range read failed: {e}")))?;
    Ok((status, body, total, etag))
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
        if is_ip_literal(h) {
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
        // Numeric/octal/hex forms resolve to loopback via getaddrinfo.
        assert!(validate_allowlist(&["2130706433".into()]).is_err());
        assert!(validate_allowlist(&["0x7f000001".into()]).is_err());
        assert!(validate_allowlist(&["0177.0.0.1".into()]).is_err());
        assert!(validate_allowlist(&["*.example.invalid".into()]).is_err());
        assert!(validate_allowlist(&["EXAMPLE.INVALID".into()]).is_err());
    }

    #[test]
    fn every_connection_mode_enforces_the_target_allowlist() {
        // The target allowlist is checked before any transport is selected, so
        // a relay can never be used to reach a host the user did not confirm.
        for mode in ["direct", "relay", "auto", "unknown"] {
            assert!(fetch_text_mode(
                "https://evil.invalid/page",
                &allow(),
                mode,
                "https://relay.example.invalid/fetch",
            )
            .is_err());
        }
        // Relay mode without a configured relay fails closed.
        assert!(fetch_text_mode("https://example.invalid/page", &allow(), "relay", "",).is_err());
    }

    #[test]
    fn only_public_addresses_pass_resolver_filter() {
        // The resolver pins connections to these IPs; a private answer must be
        // rejected so a rebinding DNS name cannot reach internal services.
        assert!(is_public_ip("93.184.216.34".parse().unwrap()));
        assert!(!is_public_ip("127.0.0.1".parse().unwrap()));
        assert!(!is_public_ip("10.0.0.1".parse().unwrap()));
        assert!(!is_public_ip("172.16.0.1".parse().unwrap()));
        assert!(!is_public_ip("192.168.1.1".parse().unwrap()));
        assert!(!is_public_ip("169.254.169.254".parse().unwrap())); // cloud metadata
        assert!(!is_public_ip("100.64.0.1".parse().unwrap())); // CGNAT
        assert!(!is_public_ip("::1".parse().unwrap()));
        assert!(!is_public_ip("fd00::1".parse().unwrap()));
        // IPv4-mapped IPv6 loopback must inherit the v4 rejection.
        assert!(!is_public_ip("::ffff:127.0.0.1".parse().unwrap()));
        // IPv4-compatible IPv6 loopback (::7f00:1) embeds 127.0.0.1 too.
        assert!(!is_public_ip("::7f00:1".parse().unwrap()));
        // ::10.0.0.1 in IPv4-compatible form must be rejected too.
        assert!(!is_public_ip("::a00:1".parse().unwrap()));

        // A genuinely public IPv6 address stays allowed.
        assert!(is_public_ip("2606:4700:4700::1111".parse().unwrap()));
    }
}
