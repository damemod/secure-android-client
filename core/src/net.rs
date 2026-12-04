//! Allowlisted HTTP client. Every call receives the exact set of hosts the
//! caller has authorized after plugin confirmation. Redirects are disabled so
//! an upstream cannot bounce the client to an unapproved origin. No cookies,
//! no credential store, no environment proxy: the path is explicit and auditable.

use crate::error::{CoreError, Result};
use crate::sanitize::{allowlisted_host, is_ip_literal};
use std::error::Error;
use std::io::{self, Read};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, ToSocketAddrs};
use std::sync::OnceLock;
use std::time::Duration;

const DOCUMENT_READ_CAP: u64 = 8 * 1024 * 1024;
const STANDARD_REQUEST_TIMEOUT: Duration = Duration::from_secs(20);
const MEDIA_RANGE_TIMEOUT: Duration = Duration::from_secs(60);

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
            let [a, b, c, _] = v.octets();
            !(v.is_private()
                || v.is_loopback()
                || v.is_link_local()
                || a == 0
                || a >= 224
                || (a == 100 && (64..=127).contains(&b))
                || matches!(
                    (a, b, c),
                    (192, 0, 0 | 2) | (192, 88, 99) | (198, 51, 100) | (203, 0, 113)
                )
                || (a == 198 && (18..=19).contains(&b)))
        }
        IpAddr::V6(v) => {
            let octets = v.octets();
            let segments = v.segments();
            // Keep IPv4-mapped sockets and the well-known public NAT64 prefix
            // usable only when the embedded IPv4 destination is also public.
            if let Some(mapped) = v.to_ipv4_mapped() {
                return is_public_ip(IpAddr::V4(mapped));
            }
            if segments[..6] == [0x64, 0xff9b, 0, 0, 0, 0] {
                return is_public_ip(IpAddr::V4(Ipv4Addr::new(
                    octets[12], octets[13], octets[14], octets[15],
                )));
            }
            // Accept global unicast; exclude protocol assignments, transition
            // ranges, and documentation networks within that space.
            segments[0] & 0xe000 == 0x2000
                && !(segments[0] == 0x2001 && segments[1] < 0x0200)
                && segments[..2] != [0x2001, 0x0db8]
                && segments[0] != 0x2002
                && !(segments[0] == 0x3fff && segments[1] < 0x1000)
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

fn transport_builder(timeout: Duration) -> ureq::AgentBuilder {
    ureq::AgentBuilder::new()
        .try_proxy_from_env(false)
        .timeout_connect(Duration::from_secs(10))
        // A read timeout alone resets during each read. Use a request deadline
        // so the response headers and body share the same time budget.
        .timeout(timeout)
        .redirects(0)
}

fn agent() -> &'static ureq::Agent {
    // One connection pool per process. Rebuilding the Agent for every request
    // discarded keep-alive connections and forced a fresh TLS handshake per
    // chunk/image; a shared Agent reuses sockets across all allowlisted calls.
    // The resolver pins every connection to a public IP validated at resolve
    // time, so a rebinding DNS answer cannot redirect it to internal services.
    static AGENT: OnceLock<ureq::Agent> = OnceLock::new();
    AGENT.get_or_init(|| {
        transport_builder(STANDARD_REQUEST_TIMEOUT)
            .https_only(true)
            .resolver(public_resolver)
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
        transport_builder(STANDARD_REQUEST_TIMEOUT)
            .resolver(relay_resolver)
            .build()
    })
}

fn io_failure_reason(error: &io::Error) -> Option<&'static str> {
    match error.kind() {
        io::ErrorKind::HostUnreachable | io::ErrorKind::NetworkUnreachable => {
            Some("No route to host")
        }
        io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock => Some("timed out"),
        io::ErrorKind::ConnectionRefused
        | io::ErrorKind::ConnectionReset
        | io::ErrorKind::ConnectionAborted
        | io::ErrorKind::NotConnected => Some("connection failed"),
        _ => None,
    }
}

fn transport_failure_reason(kind: ureq::ErrorKind, source: Option<&io::Error>) -> &'static str {
    source.and_then(io_failure_reason).unwrap_or(match kind {
        ureq::ErrorKind::Dns => "DNS resolution failed",
        ureq::ErrorKind::ConnectionFailed => "connection failed",
        ureq::ErrorKind::Io => "I/O error",
        _ => "transport error",
    })
}

fn request_error(operation: &str, error: ureq::Error) -> CoreError {
    // ureq's Display output includes the request URL, which for relay
    // requests can expose both relay parameters and the encoded target URL.
    let reason = match error {
        ureq::Error::Status(status, _) => format!("HTTP {status}"),
        ureq::Error::Transport(error) => transport_failure_reason(
            error.kind(),
            error.source().and_then(|e| e.downcast_ref::<io::Error>()),
        )
        .into(),
    };
    CoreError::Network(format!("{operation}: {reason}"))
}

fn read_error(operation: &str, error: io::Error) -> CoreError {
    let reason = io_failure_reason(&error).unwrap_or("I/O error");
    CoreError::Network(format!("{operation}: {reason}"))
}

/// Fetch an allowlisted document through a user-controlled relay. The relay is
/// a transport only: the caller validates the target against the allowlist
/// separately, so routing through a relay never widens what can be reached.
fn fetch_relay_text(relay_base: &str, target: &str) -> Result<String> {
    let relay_url = crate::bridge::build_relay_url(relay_base, target)?;
    let response = relay_agent()
        .get(&relay_url)
        .set("User-Agent", AGENT)
        .set("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
        .call()
        .map_err(|e| request_error("relay GET failed", e))?;
    if response.status() != 200 {
        return Err(CoreError::Network(
            "expected complete document response".into(),
        ));
    }
    read_document(response.into_reader(), DOCUMENT_READ_CAP)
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
        .map_err(|e| request_error("GET failed", e))?;
    if response.status() != 200 {
        return Err(CoreError::Network(
            "expected complete document response".into(),
        ));
    }
    read_document(response.into_reader(), DOCUMENT_READ_CAP)
}

fn read_document(reader: impl Read, cap: u64) -> Result<String> {
    let mut body = Vec::new();
    reader
        .take(cap + 1)
        .read_to_end(&mut body)
        .map_err(|e| read_error("document read failed", e))?;
    if body.len() as u64 > cap {
        return Err(CoreError::Network("document exceeds size limit".into()));
    }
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
        .set("Accept-Encoding", "identity")
        .call()
        .map_err(|e| request_error("meta GET failed", e))?;
    let status = response.status();
    let content_type = response
        .header("Content-Type")
        .unwrap_or("video/mp4")
        .split(';')
        .next()
        .unwrap_or("video/mp4")
        .trim()
        .to_ascii_lowercase();
    let length = media_probe_length(
        status,
        response.header("Content-Range"),
        response.header("Content-Length"),
    );
    // Drain the one-byte body so the socket can be reused by the shared agent.
    let mut sink = Vec::new();
    let _ = response.into_reader().take(2).read_to_end(&mut sink);
    Ok((length, content_type))
}

fn media_probe_length(status: u16, range: Option<&str>, content_length: Option<&str>) -> u64 {
    match status {
        206 => range
            .and_then(|value| partial_total(value, 0, 0, 1))
            .unwrap_or(0),
        200 => content_length
            .and_then(|value| value.parse().ok())
            .unwrap_or(0),
        _ => 0,
    }
}

/// Fetch one byte range of an allowlisted https resource. Returns
/// (http_status, bytes, total). A 200 means the origin ignored the Range
/// header and the caller must restart the file from zero. `total` is the
/// Fetch a playback range. JNI uses status and body; download-specific
/// completeness checks belong to the separate download caller.
pub fn fetch_range(url: &str, allowed: &[String], start: u64, end: u64) -> Result<DownloadRange> {
    fetch_media_range(url, allowed, start, end, false)
}

pub type DownloadRange = (u16, Vec<u8>, u64, Option<String>);

pub(crate) fn fetch_download_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end: u64,
) -> Result<DownloadRange> {
    fetch_media_range(url, allowed, start, end, true)
}

pub(crate) fn strong_etag(value: &str) -> bool {
    value
        .strip_prefix('"')
        .and_then(|v| v.strip_suffix('"'))
        .is_some_and(|v| {
            v.bytes()
                .all(|b| b == 0x21 || (0x23..=0x7e).contains(&b) || b >= 0x80)
        })
}

fn partial_total(value: &str, start: u64, requested_end: u64, len: u64) -> Option<u64> {
    let (interval, total) = value.strip_prefix("bytes ")?.split_once('/')?;
    let (first, last) = interval.split_once('-')?;
    let (first, last) = (first.parse::<u64>().ok()?, last.parse::<u64>().ok()?);
    if first != start || last > requested_end || last.checked_sub(first)?.checked_add(1)? != len {
        return None;
    }
    if total == "*" {
        return Some(0);
    }
    let total = total.parse::<u64>().ok()?;
    (last < total).then_some(total)
}

fn reported_total(value: Option<&str>) -> u64 {
    value
        .and_then(|v| v.rsplit('/').next())
        .and_then(|v| v.parse().ok())
        .unwrap_or(0)
}

fn fetch_media_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end_inclusive: u64,
    download: bool,
) -> Result<DownloadRange> {
    assert_allowed(url, allowed)?;
    if end_inclusive < start {
        return Err(CoreError::Network("invalid range".into()));
    }
    let header = format!("bytes={start}-{end_inclusive}");
    // ureq reports >=400 as Err(Status(code, response)). A 416 means the
    // requested range starts at/after EOF and is a normal playback ending, so
    // surface it as a status instead of an error the player treats as fatal.
    let request = agent()
        .get(url)
        .timeout(MEDIA_RANGE_TIMEOUT)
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
        .set("Accept-Encoding", "identity");
    let response = match request.call() {
        Ok(r) => r,
        Err(ureq::Error::Status(416, response)) => {
            let total = if download {
                match response.header("Content-Range") {
                    None | Some("bytes */*") => 0,
                    Some(value) => value
                        .strip_prefix("bytes */")
                        .and_then(|v| v.parse::<u64>().ok())
                        .filter(|&total| total <= start && (total > 0 || start == 0))
                        .ok_or_else(|| {
                            CoreError::Network("invalid unsatisfied Content-Range".into())
                        })?,
                }
            } else {
                reported_total(response.header("Content-Range"))
            };
            let etag = response
                .header("ETag")
                .filter(|v| !download || strong_etag(v))
                .map(str::to_owned);
            return Ok((416, Vec::new(), total, etag));
        }
        Err(e) => return Err(request_error("range GET failed", e)),
    };
    let status = response.status();
    let range = response.header("Content-Range").map(str::to_owned);
    let etag = response
        .header("ETag")
        .filter(|v| !download || strong_etag(v))
        .map(str::to_owned);
    let (total, body) = read_media_body(
        status,
        range.as_deref(),
        start,
        end_inclusive,
        response.into_reader(),
    )?;
    Ok((status, body, total, etag))
}

fn read_media_body(
    status: u16,
    range: Option<&str>,
    start: u64,
    end: u64,
    reader: impl Read,
) -> Result<(u64, Vec<u8>)> {
    let mut body = Vec::new();
    let partial_budget = end
        .saturating_sub(start)
        .saturating_add(1)
        .min(RANGE_READ_CAP);
    let cap = if status == 206 {
        partial_budget + 1
    } else {
        RANGE_READ_CAP
    };
    reader
        .take(cap)
        .read_to_end(&mut body)
        .map_err(|e| read_error("range read failed", e))?;
    let total = if status == 206 {
        let length = body.len() as u64;
        range
            .filter(|_| length <= partial_budget)
            .and_then(|value| partial_total(value, start, end, length))
            .ok_or_else(|| CoreError::Network("invalid partial Content-Range".into()))?
    } else {
        reported_total(range)
    };
    Ok((total, body))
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
        .map_err(|e| request_error("image GET failed", e))?;
    read_image_response(response, max_bytes)
}

fn read_image_response(response: ureq::Response, max_bytes: u64) -> Result<(String, Vec<u8>)> {
    if response.status() != 200 {
        return Err(CoreError::Network(
            "expected complete image response".into(),
        ));
    }
    let content_type = response
        .header("Content-Type")
        .unwrap_or("")
        .to_ascii_lowercase();
    let mut body = Vec::new();
    response
        .into_reader()
        .take(max_bytes.saturating_add(1))
        .read_to_end(&mut body)
        .map_err(|e| read_error("image read failed", e))?;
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
    fn playback_and_download_body_validation_enforces_range_budget() {
        let (total, received) =
            read_media_body(206, Some("bytes 10-12/20"), 10, 12, &b"abc"[..]).unwrap();
        assert_eq!(total, 20);
        assert_eq!(received, b"abc");
        assert!(read_media_body(206, Some("bytes 11-13/20"), 10, 12, &b"abc"[..]).is_err());
        assert!(read_media_body(206, Some("bytes 10-12/20"), 10, 12, &b"abcd"[..]).is_err());
        assert!(read_media_body(206, None, 10, 12, &b"abc"[..]).is_err());
    }

    #[test]
    fn media_probe_uses_content_length_only_for_a_full_response() {
        assert_eq!(media_probe_length(206, Some("bytes 0-0/*"), Some("1")), 0);
        assert_eq!(media_probe_length(206, None, Some("1")), 0);
        assert_eq!(
            media_probe_length(206, Some("bytes 0-0/400"), Some("1")),
            400
        );
        assert_eq!(media_probe_length(200, None, Some("400")), 400);
    }

    #[test]
    fn oversized_document_is_rejected_instead_of_returning_a_prefix() {
        assert_eq!(read_document(&b"page"[..], 4).unwrap(), "page");
        assert!(read_document(&b"pages"[..], 4).is_err());
    }

    #[test]
    fn response_body_uses_the_request_deadline() {
        use std::io::Write;
        use std::net::TcpListener;
        use std::sync::mpsc;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/document", listener.local_addr().unwrap());
        let (finished, wait_for_client) = mpsc::channel();
        std::thread::scope(|scope| {
            scope.spawn(move || {
                let (mut socket, _) = listener.accept().unwrap();
                socket
                    .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n")
                    .unwrap();
                // The test fixture won't produce the body until the client is
                // done waiting. Cap the server wait so regressions end quickly.
                let _ = wait_for_client.recv_timeout(Duration::from_secs(4));
            });
            let response = transport_builder(Duration::from_millis(750))
                .build()
                .get(&url)
                .call()
                .unwrap();
            let error = read_document(response.into_reader(), DOCUMENT_READ_CAP).unwrap_err();
            finished.send(()).unwrap();
            assert_eq!(
                error.to_string(),
                "network: document read failed: timed out"
            );
        });
    }

    #[test]
    fn network_errors_keep_status_and_category_without_raw_details() {
        let response = ureq::Response::new(503, "private server reason", "private body").unwrap();
        let error = request_error("relay GET failed", response.into());
        assert_eq!(error.to_string(), "network: relay GET failed: HTTP 503");

        let ref_with_query = "https://media.example.invalid/video?private-query";
        let error = request_error(
            "range GET failed",
            io::Error::new(io::ErrorKind::ConnectionReset, ref_with_query).into(),
        );
        assert_eq!(
            error.to_string(),
            "network: range GET failed: connection failed"
        );

        // rustls reports certificate failures as InvalidData; ureq supplies
        // the more specific transport category during the TLS handshake.
        let tls_source = io::Error::new(io::ErrorKind::InvalidData, ref_with_query);
        assert_eq!(
            transport_failure_reason(ureq::ErrorKind::ConnectionFailed, Some(&tls_source)),
            "connection failed"
        );
        let timeout = io::Error::from(io::ErrorKind::TimedOut);
        assert_eq!(
            transport_failure_reason(ureq::ErrorKind::ConnectionFailed, Some(&timeout)),
            "timed out"
        );
    }

    #[test]
    fn thumbnail_requires_a_complete_response_within_its_byte_cap() {
        let response = |status, body| ureq::Response::new(status, "fixture", body).unwrap();
        assert_eq!(
            read_image_response(response(200, "image"), 5).unwrap().1,
            b"image"
        );
        assert!(read_image_response(response(200, "image"), 4).is_err());
        assert!(read_image_response(response(206, "image"), 5).is_err());
        assert!(read_image_response(response(302, "image"), 5).is_err());
    }

    #[test]
    fn special_use_addresses_are_never_direct_destinations() {
        for address in [
            "192.0.2.1",
            "198.18.0.1",
            "203.0.113.1",
            "fec0::1",
            "100::1",
            "2001:db8::1",
            "3fff::1",
            "64:ff9b:1::1",
        ] {
            assert!(!is_public_ip(address.parse().unwrap()), "{address}");
        }
        assert!(is_public_ip("64:ff9b::808:808".parse().unwrap()));
    }

    #[test]
    fn partial_content_must_match_the_requested_bytes() {
        assert_eq!(partial_total("bytes 10-13/20", 10, 19, 4), Some(20));
        assert_eq!(partial_total("bytes 10-13/*", 10, 19, 4), Some(0));
        for (header, length) in [
            ("bytes 9-12/20", 4),
            ("bytes 10-13/20", 3),
            ("bytes 10-20/22", 11),
            ("bytes 10-13/13", 4),
            ("items 10-13/20", 4),
            ("bytes 10-13/invalid", 4),
        ] {
            assert_eq!(partial_total(header, 10, 19, length), None, "{header}");
        }
        assert!(strong_etag(r#""tag""#));
        assert!(!strong_etag(r#"W/"tag""#));
        assert!(!strong_etag("tag"));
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
