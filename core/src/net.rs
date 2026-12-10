//! Allowlisted HTTP client. Every call receives the exact set of hosts the
//! caller has authorized after plugin confirmation. Redirects are disabled so
//! an upstream cannot bounce the client to an unapproved origin. No cookies,
//! no credential store, no environment proxy: the path is explicit and auditable.

use crate::error::{CoreError, Result};
use crate::sanitize::{allowlisted_host, is_ip_literal};
use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, ToSocketAddrs};
use std::sync::OnceLock;
mod document_budget;
use document_budget::{tls_config, Budget, DirectConnect, PublicResolver};

pub(crate) const DOCUMENT_READ_CAP: u64 = 8 * 1024 * 1024;

const AGENT: &str = "SecureAndroidClient";

/// Maximum accepted payload per request; a single lookahead byte detects overflow.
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

fn agent() -> &'static ureq::Agent {
    // One connection pool per process. Rebuilding the Agent for every request
    // discarded keep-alive connections and forced a fresh TLS handshake per
    // chunk/image; a shared Agent reuses sockets across all allowlisted calls.
    // The resolver pins every connection to a public IP validated at resolve
    // time, so a rebinding DNS answer cannot redirect it to internal services.
    static AGENT: OnceLock<ureq::Agent> = OnceLock::new();
    AGENT.get_or_init(|| {
        use ureq::unversioned::transport::{Connector, RustlsConnector, TcpConnector};
        let connector = ().chain(TcpConnector::default()).chain(RustlsConnector::default());
        let config = ureq::Agent::config_builder()
            .proxy(None)
            .https_only(true)
            // Never follow a redirect: the target host was not in the allowlist
            // check performed by assert_allowed().
            .max_redirects(0)
            .tls_config(tls_config())
            .timeout_connect(Some(std::time::Duration::from_secs(10)))
            // recv_body is a total body budget (not per read), so a chunked
            // peer cannot stall forever. Do not add a short `timeout_global`
            // here: this shared agent also streams large media downloads that
            // legitimately exceed any fixed whole-exchange cap.
            .timeout_recv_body(Some(std::time::Duration::from_secs(20)))
            .build();
        ureq::Agent::with_parts(config, connector, PublicResolver)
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

/// Fetch an allowlisted document through a user-controlled relay. The relay is
/// a transport only: the caller validates the target against the allowlist
/// separately, so routing through a relay never widens what can be reached.
fn fetch_relay_text(
    budget: Budget,
    relay_url: &str,
    https_only: bool,
    check: &mut impl FnMut() -> Result<()>,
) -> Result<String> {
    let request = budget
        .agent(true, https_only, None)?
        .get(relay_url)
        .header("User-Agent", AGENT)
        .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
        .header("Accept-Encoding", "gzip");
    send_document(request, budget, None, check).map_err(DocumentFailure::into_core)
}

// ureq error Display includes the full URL and sometimes server-supplied text.
// Keep the public message bounded and free of hostnames, URLs, and server text.
fn safe_get_error(operation: &'static str, error: ureq::Error) -> CoreError {
    let reason = match &error {
        ureq::Error::StatusCode(code) => format!("HTTP {code}"),
        _ => format!("transport:{}", transport_diagnostic(&error)),
    };
    CoreError::Network(format!("{operation} GET failed: {reason}"))
}

/// Classify a transport error into a bounded, host-free diagnostic tag.
/// Read-only: no URL, server text, or filesystem path is ever included.
fn transport_diagnostic(error: &ureq::Error) -> &'static str {
    match error {
        ureq::Error::Io(e) => match e.kind() {
            // A local DNS-slot exhaustion surfaces as WouldBlock with the
            // original io error preserved. Classify it before the generic
            // arms so diagnostics can distinguish local capacity from an
            // ordinary lookup failure. Routing is unaffected.
            std::io::ErrorKind::WouldBlock => "dns-capacity",
            std::io::ErrorKind::TimedOut => "io-timeout",
            std::io::ErrorKind::ConnectionRefused => "connection-refused",
            std::io::ErrorKind::NetworkUnreachable => "network-unreachable",
            std::io::ErrorKind::HostUnreachable => "host-unreachable",
            _ => "io",
        },
        ureq::Error::HostNotFound => "dns",
        ureq::Error::RequireHttpsOnly(_) => "https-only",
        ureq::Error::Timeout(ureq::Timeout::Connect) => "connect-timeout",
        ureq::Error::Timeout(_) => "io-timeout",
        ureq::Error::TooManyRedirects => "too-many-redirects",
        ureq::Error::BadUri(_) => "invalid-url",
        ureq::Error::StatusCode(_) => "http-status",
        ureq::Error::ConnectionFailed => "connect-failed",
        ureq::Error::Tls(_) => "tls",
        _ => "transport",
    }
}

/// Bounded phase tag for a direct connect diagnostic. Exposes only boolean
/// phase state, never addresses or hostnames.
fn direct_phase_diagnostic(phase: &DirectConnect) -> String {
    format!(
        "single-address={} tls-entered={}",
        phase.single_address(),
        phase.tls_entered()
    )
}

enum DocumentFailure {
    ConnectUnavailable(CoreError),
    Terminal(CoreError),
}

impl From<CoreError> for DocumentFailure {
    fn from(error: CoreError) -> Self {
        Self::Terminal(error)
    }
}

impl DocumentFailure {
    fn into_core(self) -> CoreError {
        match self {
            Self::ConnectUnavailable(error) | Self::Terminal(error) => error,
        }
    }
}

fn send_document(
    request: ureq::RequestBuilder<ureq::typestate::WithoutBody>,
    budget: Budget,
    connect_phase: Option<&DirectConnect>,
    check: &mut impl FnMut() -> Result<()>,
) -> std::result::Result<String, DocumentFailure> {
    check()?;
    let _ = budget.remaining()?;
    let response = request.call();
    check()?;
    let response = response.map_err(|error| {
        // Read-only diagnostic point: emit a bounded, host-free error tag so a
        // failed direct request can be classified without changing routing.
        let tag = match &error {
            ureq::Error::StatusCode(code) => format!("http-status={code}"),
            _ => format!("transport:{}", transport_diagnostic(&error)),
        };
        let phase = connect_phase
            .map(direct_phase_diagnostic)
            .unwrap_or_else(|| "route=non-direct".to_owned());
        // Diagnostics are best-effort: a closed/failed stderr must not panic
        // before the fallback decision below is evaluated.
        let _ = writeln!(std::io::stderr(), "[document-diagnostic] {tag} {phase}");
        let can_fallback = connect_phase.is_some_and(|phase| phase.can_fallback(&error));
        let safe = match error {
            ureq::Error::StatusCode(status) => CoreError::HttpStatus(status),
            _ => safe_get_error("document", error),
        };
        if can_fallback {
            DocumentFailure::ConnectUnavailable(safe)
        } else {
            DocumentFailure::Terminal(safe)
        }
    })?;
    if response.status() != 200 {
        return Err(CoreError::HttpStatus(response.status().as_u16()).into());
    }
    read_document_response(response, DOCUMENT_READ_CAP, check).map_err(Into::into)
}

/// Fetch an allowlisted document using the configured connection mode:
///   direct - only the direct allowlisted https path
///   relay  - only the user-controlled relay
///   auto   - direct first, relay only for an eligible TCP connect failure
/// The target host allowlist is enforced in every mode before any transport is
/// chosen. An unrecognized mode defaults to the auditable direct path.
pub fn fetch_text_mode(url: &str, allowed: &[String], mode: &str, relay: &str) -> Result<String> {
    fetch_text_mode_with_policy(
        url,
        allowed,
        mode,
        relay,
        crate::bridge::BridgePolicy::HTTPS_ONLY,
    )
}

/// Explicit-policy entry for crate-external Rust callers. Mirrors the JNI
/// `https_only: bool` switch: the default is HTTPS-only, while `false` opts
/// in to a loopback-only cleartext relay. Non-loopback HTTP remains rejected
/// by `build_relay_url_with_policy`, so this never widens the target allowlist.
pub fn fetch_text_mode_with_policy(
    url: &str,
    allowed: &[String],
    mode: &str,
    relay: &str,
    policy: impl Into<crate::bridge::BridgePolicy>,
) -> Result<String> {
    let policy = policy.into();
    fetch_authorized_text(url, allowed, mode, relay, policy.https_only, || Ok(()))
}

pub(crate) fn fetch_authorized_text(
    url: &str,
    allowed: &[String],
    mode: &str,
    relay: &str,
    https_only: bool,
    check: impl FnMut() -> Result<()>,
) -> Result<String> {
    fetch_document_receipt(url, allowed, mode, relay, https_only, check).map(|r| r.body)
}

#[derive(serde::Serialize, Debug)]
pub(crate) struct DocumentReceipt {
    pub body: String,
    pub route: &'static str,
}

pub(crate) fn fetch_document_receipt(
    url: &str,
    allowed: &[String],
    mode: &str,
    relay: &str,
    https_only: bool,
    check: impl FnMut() -> Result<()>,
) -> Result<DocumentReceipt> {
    fetch_document_receipt_with_budget(
        url,
        allowed,
        mode,
        relay,
        https_only,
        document_budget::TOTAL,
        check,
    )
}

pub(crate) fn fetch_document_receipt_with_budget(
    url: &str,
    allowed: &[String],
    mode: &str,
    relay: &str,
    https_only: bool,
    remaining: std::time::Duration,
    mut check: impl FnMut() -> Result<()>,
) -> Result<DocumentReceipt> {
    let budget = Budget::new(remaining);
    let mut checked = || {
        check()?;
        budget.remaining().map(|_| ())
    };
    let result = route_document(
        url,
        allowed,
        mode,
        (relay, https_only),
        &mut checked,
        |check| fetch_direct_text(budget, url, allowed, check),
        |relay_url, check| fetch_relay_text(budget, relay_url, https_only, check),
    )?;
    checked()?;
    Ok(result)
}

fn route_document<C: FnMut() -> Result<()>>(
    url: &str,
    allowed: &[String],
    mode: &str,
    (relay, https_only): (&str, bool),
    mut check: C,
    direct: impl FnOnce(&mut C) -> std::result::Result<String, DocumentFailure>,
    through_relay: impl FnOnce(&str, &mut C) -> Result<String>,
) -> Result<DocumentReceipt> {
    assert_allowed(url, allowed)?;
    if mode == "auto" && !relay.trim().is_empty() {
        match direct(&mut check) {
            Err(DocumentFailure::Terminal(error)) => return Err(error),
            Err(DocumentFailure::ConnectUnavailable(_)) => {}
            Ok(body) => {
                return Ok(DocumentReceipt {
                    body,
                    route: "direct",
                })
            }
        }
    } else if mode != "relay" {
        return direct(&mut check)
            .map(|body| DocumentReceipt {
                body,
                route: "direct",
            })
            .map_err(DocumentFailure::into_core);
    }
    if relay.trim().is_empty() {
        return Err(CoreError::CapabilityDenied(
            "relay mode needs a relay url".into(),
        ));
    }
    check()?;
    let relay_url = crate::bridge::build_relay_url_with_policy(relay, url, https_only)?;
    through_relay(&relay_url, &mut check).map(|body| DocumentReceipt {
        body,
        route: "relay",
    })
}

/// Fetch an allowlisted https document. The body is capped at 8 MiB so a
/// hostile origin cannot exhaust app memory through an oversized response.
pub fn fetch_text(url: &str, allowed: &[String]) -> Result<String> {
    fetch_text_mode(url, allowed, "direct", "")
}

fn fetch_direct_text(
    budget: Budget,
    url: &str,
    allowed: &[String],
    check: &mut impl FnMut() -> Result<()>,
) -> std::result::Result<String, DocumentFailure> {
    let _host = assert_allowed(url, allowed)?;
    let connect_phase = std::sync::Arc::new(DirectConnect::default());
    let request = budget
        .agent(false, true, Some(connect_phase.clone()))?
        .get(url)
        .header("User-Agent", AGENT)
        .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
        .header("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.6")
        .header("Accept-Encoding", "gzip")
        .header("Sec-Fetch-Dest", "document")
        .header("Sec-Fetch-Mode", "navigate")
        .header("Sec-Fetch-Site", "none");
    send_document(request, budget, Some(&connect_phase), check)
}

// The transport keeps Content-Encoding visible for media validation.
// Documents/images opt in to gzip after receiving the headers.
fn header<'a>(response: &'a http::Response<ureq::Body>, name: &str) -> Option<&'a str> {
    response.headers().get(name).and_then(|v| v.to_str().ok())
}

fn gzip_encoded(response: &http::Response<ureq::Body>) -> bool {
    header(response, "Content-Encoding").is_some_and(|coding| {
        coding.eq_ignore_ascii_case("gzip") || coding.eq_ignore_ascii_case("x-gzip")
    })
}

// The wire representation may have modest compression framing overhead. Bound
// it independently, including cases with many members and little decoded output.
fn gzip_input_cap(decoded_cap: u64) -> u64 {
    decoded_cap.saturating_add((decoded_cap / 64).max(64 * 1024))
}

struct AuthorizedRawReader<R, F> {
    reader: R,
    check: F,
    remaining: u64,
}

impl<R: Read, F: FnMut() -> Result<()>> Read for AuthorizedRawReader<R, F> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        (self.check)().map_err(std::io::Error::other)?;
        let width = self.remaining.max(1).min(out.len() as u64) as usize;
        let read = self.reader.read(&mut out[..width]);
        (self.check)().map_err(std::io::Error::other)?;
        let count = read? as u64;
        if count > self.remaining {
            return Err(std::io::Error::other(CoreError::GzipInputTooLarge));
        }
        self.remaining -= count;
        Ok(count as usize)
    }
}

fn read_encoded_body(
    reader: impl Read,
    gzip: bool,
    cap: u64,
    check: impl FnMut() -> Result<()>,
    label: &str,
    too_large: impl FnOnce() -> CoreError,
) -> Result<Vec<u8>> {
    if !gzip {
        return read_checked(reader, cap, check, label, too_large);
    }
    use std::cell::RefCell;
    let gate = RefCell::new(check);
    let verify = || (gate.borrow_mut())();
    // A decoded read can consume many compressed members without returning
    // bytes. Apply the permit to every underlying transport read as well.
    let raw = AuthorizedRawReader {
        reader,
        check: verify,
        remaining: gzip_input_cap(cap),
    };
    read_checked(
        flate2::read::MultiGzDecoder::new(raw),
        cap,
        verify,
        label,
        too_large,
    )
}

fn read_document_response(
    response: http::Response<ureq::Body>,
    cap: u64,
    check: impl FnMut() -> Result<()>,
) -> Result<String> {
    // ureq 3's dechunker is strict, but only for a single final `chunked`
    // coding. Reject ambiguous framing (TE + CL) and non-chunked codings before
    // streaming the body.
    validate_framing(&response)?;
    let gzip = gzip_encoded(&response);
    read_document(response.into_body().into_reader(), gzip, cap, check)
}

fn read_document(
    reader: impl Read,
    gzip: bool,
    cap: u64,
    check: impl FnMut() -> Result<()>,
) -> Result<String> {
    let body = read_encoded_body(reader, gzip, cap, check, "document", || {
        CoreError::Network("document exceeds size limit".into())
    })?;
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
    authorized_media_meta(url, allowed, || Ok(()))
}

pub(crate) fn authorized_media_meta(
    url: &str,
    allowed: &[String],
    mut check: impl FnMut() -> Result<()>,
) -> Result<(u64, String)> {
    assert_allowed(url, allowed)?;
    let request = agent()
        .get(url)
        .header("User-Agent", AGENT)
        .header(
            "Accept",
            "video/mp4,application/octet-stream;q=0.9,*/*;q=0.8",
        )
        .header("Sec-Fetch-Dest", "video")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "cross-site")
        .header("Range", "bytes=0-0")
        .header("Accept-Encoding", "identity");
    check()?;
    let response = request.call();
    check()?;
    let response = response.map_err(|e| safe_get_error("meta", e))?;
    media_probe_response(response, &mut check)
}

fn media_probe_response(
    response: http::Response<ureq::Body>,
    mut check: impl FnMut() -> Result<()>,
) -> Result<(u64, String)> {
    validate_download_encoding(&response)?;
    let status = response.status();
    let content_type = header(&response, "Content-Type")
        .unwrap_or("video/mp4")
        .split(';')
        .next()
        .unwrap_or("video/mp4")
        .trim()
        .to_ascii_lowercase();
    let length = media_probe_length(
        status.as_u16(),
        header(&response, "Content-Range"),
        header(&response, "Content-Length"),
    );
    // If a length is available, do not wait for a slow response body. A
    // subsequent media read still validates the response and authorization.
    if length == 0 {
        drain_media_probe(response.into_body().into_reader(), &mut check)?;
    } else {
        check()?;
    }
    Ok((length, content_type))
}

fn check_media_response_budget(status: u16, length: u64) -> Result<()> {
    if status == 200 && length > RANGE_READ_CAP {
        return Err(CoreError::FullMediaResponseTooLarge);
    }
    Ok(())
}

fn drain_media_probe(mut reader: impl Read, mut check: impl FnMut() -> Result<()>) -> Result<()> {
    let mut sink = [0; 2];
    let mut read_total = 0;
    while read_total < sink.len() {
        check()?;
        let read = reader.read(&mut sink[read_total..]);
        check()?;
        match read {
            Ok(0) => break,
            Ok(count) => read_total += count,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    check()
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
    authorized_stream_range(url, allowed, start, end, || Ok(()))
}

pub(crate) fn authorized_stream_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end: u64,
    check: impl FnMut() -> Result<()>,
) -> Result<DownloadRange> {
    fetch_media_range(url, allowed, start, end, false, check)
}

pub type DownloadRange = (u16, Vec<u8>, u64, Option<String>);

/// Open exactly one complete response for an unvalidated offline download.
pub(crate) fn open_full_download(
    url: &str,
    allowed: &[String],
    mut check: impl FnMut() -> Result<()>,
) -> Result<http::Response<ureq::Body>> {
    assert_allowed(url, allowed)?;
    let request = agent()
        .get(url)
        .header("User-Agent", AGENT)
        .header(
            "Accept",
            "video/mp4,application/octet-stream;q=0.9,*/*;q=0.8",
        )
        .header("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.6")
        .header("Sec-Fetch-Dest", "video")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "cross-site")
        .header("Accept-Encoding", "identity");
    check()?;
    let response = request.call();
    check()?;
    let response = response.map_err(|_| CoreError::Network("full media GET failed".into()))?;
    validate_full_response(&response)?;
    Ok(response)
}

fn validate_full_response(response: &http::Response<ureq::Body>) -> Result<()> {
    if response.status() != 200
        || response
            .headers()
            .keys()
            .any(|name| name.as_str() == "content-range")
    {
        return Err(CoreError::Network("expected full media response".into()));
    }
    validate_download_encoding(response)?;
    Ok(())
}

fn validate_download_encoding(response: &http::Response<ureq::Body>) -> Result<()> {
    // Count values, not distinct names: http::HeaderMap::keys() yields one
    // entry per distinct name, so duplicate headers would otherwise collapse
    // into one and slip past the ambiguity check.
    let declared = response
        .headers()
        .get_all("content-encoding")
        .iter()
        .count();
    let encodings: Vec<&str> = response
        .headers()
        .get_all("content-encoding")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .collect();
    if declared > 1
        || declared != encodings.len()
        || encodings
            .iter()
            .any(|value| !value.eq_ignore_ascii_case("identity"))
    {
        return Err(CoreError::Network("unexpected media encoding".into()));
    }
    Ok(())
}

fn download_partial_range(response: &http::Response<ureq::Body>) -> Result<&str> {
    // Count every value, not just distinct names: `HeaderMap::keys()` collapses
    // duplicate headers into one entry, which would hide an ambiguous range.
    let count = response.headers().get_all("content-range").iter().count();
    if count != 1 {
        return Err(CoreError::Network("ambiguous content range".into()));
    }
    header(response, "Content-Range")
        .ok_or_else(|| CoreError::Network("invalid partial Content-Range".into()))
}

fn download_unsatisfied_total(response: &http::Response<ureq::Body>, start: u64) -> Result<u64> {
    let count = response.headers().get_all("content-range").iter().count();
    if count > 1 {
        return Err(CoreError::Network(
            "ambiguous unsatisfied Content-Range".into(),
        ));
    }
    match (count, header(response, "Content-Range")) {
        (0, _) | (1, Some("bytes */*")) => Ok(0),
        (1, Some(value)) => value
            .strip_prefix("bytes */")
            .and_then(|v| v.parse::<u64>().ok())
            .filter(|&total| total <= start && (total > 0 || start == 0))
            .ok_or_else(|| CoreError::Network("invalid unsatisfied Content-Range".into())),
        _ => Err(CoreError::Network(
            "invalid unsatisfied Content-Range".into(),
        )),
    }
}

fn download_etag(response: &http::Response<ureq::Body>) -> Option<String> {
    let count = response.headers().get_all("etag").iter().count();
    let values: Vec<&str> = response
        .headers()
        .get_all("etag")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .collect();
    if count != 1 || values.len() != 1 || !strong_etag(values[0]) {
        return None;
    }
    Some(values[0].to_owned())
}

// Transfer-Encoding and Content-Length must never both be present: that is
// ambiguous framing (RFC 9112 §6.3). Every response entry point (document,
// full media and 206 range) calls this before reading a body.
//
// Only a single `chunked` coding is accepted:
//  * a truncated chunk is surfaced by ureq 3's strict dechunker as a read
//    error, so the body cannot be silently cut short;
//  * a non-chunked coding (e.g. `identity`) is close-delimited, where a
//    truncated body is indistinguishable from a clean EOF;
//  * a coding stack (e.g. `gzip, chunked`) ends in chunked, which ureq
//    de-chunks, but ureq does not decode the earlier codings, so the bytes we
//    would hand to the caller are still encoded and cannot be validated
//    against Content-Length. Refuse the whole stack instead.
fn validate_framing(response: &http::Response<ureq::Body>) -> Result<()> {
    let headers = response.headers();
    let declared_count = headers.get_all("content-length").iter().count();
    let codings: Vec<&str> = headers
        .get_all("transfer-encoding")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|v| v.split(','))
        .map(str::trim)
        .filter(|coding| !coding.is_empty())
        .collect();
    if !codings.is_empty() {
        if declared_count != 0 {
            return Err(CoreError::Network("ambiguous framing".into()));
        }
        if codings.len() != 1 || !codings[0].eq_ignore_ascii_case("chunked") {
            return Err(CoreError::Network("unsupported transfer coding".into()));
        }
    }
    Ok(())
}

// A chunked body has no declared byte length; ureq 3's strict dechunker
// rejects a truncated stream instead of reporting a clean EOF. Only a single
// unambiguous Content-Length is used as a fixed-length cross-check.
pub(crate) fn full_response_length(response: &http::Response<ureq::Body>) -> Result<Option<u64>> {
    validate_download_encoding(response)?;
    validate_framing(response)?;
    let headers = response.headers();
    let chunked = headers.get_all("transfer-encoding").iter().any(|v| {
        v.to_str().is_ok_and(|s| {
            s.split(',')
                .any(|c| c.trim().eq_ignore_ascii_case("chunked"))
        })
    });
    if chunked {
        return Ok(None);
    }
    let declared_count = headers.get_all("content-length").iter().count();
    let lengths: Vec<&str> = headers
        .get_all("content-length")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .collect();
    if declared_count != 1 || lengths.len() != 1 {
        return Err(CoreError::Network("ambiguous full media length".into()));
    }
    lengths[0]
        .parse::<u64>()
        .map(Some)
        .map_err(|_| CoreError::Network("full media length unavailable".into()))
}

pub(crate) fn fetch_download_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end: u64,
    check: impl FnMut() -> Result<()>,
) -> Result<DownloadRange> {
    fetch_media_range(url, allowed, start, end, true, check)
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

fn range_width(start: u64, end: u64) -> Result<u64> {
    end.checked_sub(start)
        .filter(|&difference| difference < RANGE_READ_CAP)
        .map(|difference| difference + 1)
        .ok_or_else(|| CoreError::Network("invalid or oversized range".into()))
}

fn fetch_media_range(
    url: &str,
    allowed: &[String],
    start: u64,
    end_inclusive: u64,
    download: bool,
    mut check: impl FnMut() -> Result<()>,
) -> Result<DownloadRange> {
    assert_allowed(url, allowed)?;
    range_width(start, end_inclusive)?;
    let range_header = format!("bytes={start}-{end_inclusive}");
    // A 416 means the requested range starts at/after EOF and is a normal
    // playback ending. Disable the status-as-error default so the response
    // (and its Content-Range / ETag headers) stays available for inspection.
    let request = agent()
        .get(url)
        .header("User-Agent", AGENT)
        .header(
            "Accept",
            "video/mp4,application/octet-stream;q=0.9,*/*;q=0.8",
        )
        .header("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.6")
        .header("Sec-Fetch-Dest", "video")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "cross-site")
        .header("Range", range_header.as_str())
        .header("Accept-Encoding", "identity")
        .config()
        .http_status_as_error(false)
        .build();
    check()?;
    let response = request.call();
    check()?;
    let response = response.map_err(|e| safe_get_error("range", e))?;
    if response.status() == 416 {
        let total = if download {
            download_unsatisfied_total(&response, start)?
        } else {
            reported_total(header(&response, "Content-Range"))
        };
        let etag = if download {
            download_etag(&response)
        } else {
            header(&response, "ETag").map(str::to_owned)
        };
        return Ok((416, Vec::new(), total, etag));
    }
    media_range_response(response, start, end_inclusive, download, check)
}

fn media_range_response(
    response: http::Response<ureq::Body>,
    start: u64,
    end_inclusive: u64,
    download: bool,
    check: impl FnMut() -> Result<()>,
) -> Result<DownloadRange> {
    let status = response.status();
    let expected_length = if status == 200 {
        // A full response cannot carry partial-range metadata. Use the same
        // validation as the full download path before deriving any length.
        validate_full_response(&response)?;
        // A chunked response has no declared byte length: ureq 3's strict
        // dechunker rejects a truncated stream and read_checked bounds the
        // decoded bytes. A declared length is still cross-checked below.
        let length = full_response_length(&response)?;
        if let Some(length) = length {
            check_media_response_budget(status.as_u16(), length)?;
        }
        length
    } else {
        validate_download_encoding(&response)?;
        validate_framing(&response)?;
        None
    };
    let range = if download && status == 206 {
        Some(download_partial_range(&response)?.to_owned())
    } else {
        header(&response, "Content-Range").map(str::to_owned)
    };
    let etag = if download {
        download_etag(&response)
    } else {
        header(&response, "ETag").map(str::to_owned)
    };
    let (total, body) = read_media_body(
        status.as_u16(),
        range.as_deref(),
        start,
        end_inclusive,
        response.into_body().into_reader(),
        check,
    )?;
    if expected_length.is_some_and(|length| length != body.len() as u64) {
        return Err(CoreError::Network("incomplete full media response".into()));
    }
    Ok((status.as_u16(), body, total, etag))
}

fn read_checked(
    mut reader: impl Read,
    cap: u64,
    mut check: impl FnMut() -> Result<()>,
    label: &str,
    too_large: impl FnOnce() -> CoreError,
) -> Result<Vec<u8>> {
    let mut body = Vec::new();
    let mut chunk = [0; 8192];
    loop {
        check()?;
        let remaining = cap - body.len() as u64;
        // At the boundary, probe one byte in scratch space without growing
        // the accumulated response. Accept a full buffer only at EOF.
        let width = remaining.max(1).min(chunk.len() as u64) as usize;
        let read = reader.read(&mut chunk[..width]);
        check()?;
        match read {
            Ok(0) => break,
            Ok(_) if remaining == 0 => return Err(too_large()),
            Ok(count) => body.extend_from_slice(&chunk[..count]),
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => {
                let message = format!("{label} read failed: {e}");
                if let Some(error) = e.into_inner().and_then(|e| e.downcast::<CoreError>().ok()) {
                    // Preserve authorization failures even through the decoder:
                    // auto mode must not retry them through the relay.
                    return Err(*error);
                }
                return Err(CoreError::Network(message));
            }
        }
    }
    Ok(body)
}

fn read_media_body(
    status: u16,
    range: Option<&str>,
    start: u64,
    end: u64,
    reader: impl Read,
    check: impl FnMut() -> Result<()>,
) -> Result<(u64, Vec<u8>)> {
    let partial_budget = range_width(start, end)?;
    let cap = match status {
        206 => partial_budget,
        200 => RANGE_READ_CAP,
        _ => return Err(CoreError::Network("unexpected media status".into())),
    };
    let body = read_checked(reader, cap, check, "range", || {
        if status == 200 {
            CoreError::FullMediaResponseTooLarge
        } else {
            CoreError::Network("partial response exceeded requested range".into())
        }
    })?;
    let total = if status == 206 {
        let length = body.len() as u64;
        range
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
    fetch_authorized_image(url, allowed, max_bytes, || Ok(()))
}

pub(crate) fn fetch_authorized_image(
    url: &str,
    allowed: &[String],
    max_bytes: u64,
    mut check: impl FnMut() -> Result<()>,
) -> Result<(String, Vec<u8>)> {
    let _host = assert_allowed(url, allowed)?;
    let request = agent()
        .get(url)
        .header("User-Agent", AGENT)
        .header("Accept", "image/png,image/jpeg,image/webp,image/gif")
        .header("Accept-Encoding", "gzip")
        .header("Sec-Fetch-Dest", "image")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "cross-site");
    check()?;
    let response = request.call();
    check()?;
    let response = response.map_err(|e| safe_get_error("image", e))?;
    let content_type = header(&response, "Content-Type")
        .unwrap_or("")
        .to_ascii_lowercase();
    let gzip = gzip_encoded(&response);
    let body = read_encoded_body(
        response.into_body().into_reader(),
        gzip,
        max_bytes,
        check,
        "image",
        || CoreError::Network("image too large".into()),
    )?;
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
    use std::io::Write;

    // Exercise ureq's real HTTP parser, including header processing, without
    // sending requests to a public host or weakening the production resolver.
    fn local_response(status: &str, headers: &str, body: &[u8]) -> http::Response<ureq::Body> {
        local_response_raw(status, headers.as_bytes(), body)
    }

    fn local_response_raw(status: &str, headers: &[u8], body: &[u8]) -> http::Response<ureq::Body> {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let response = format!("HTTP/1.1 {status}\r\n")
            .into_bytes()
            .into_iter()
            .chain(headers.iter().copied())
            .chain(b"Connection: close\r\n\r\n".iter().copied())
            .chain(body.iter().copied())
            .collect::<Vec<_>>();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = [0; 4096];
            assert!(stream.read(&mut request).unwrap() > 0);
            stream.write_all(&response).unwrap();
        });
        // ureq 3 turns 4xx/5xx into `Error::StatusCode` by default. The test
        // fixtures intentionally serve 206/416/etc., so keep them as Ok responses
        // to exercise the header-parsing code under test (same as production's
        // range request, which disables http_status_as_error).
        let result = ureq::get(&format!("http://{address}/"))
            .config()
            .http_status_as_error(false)
            .build()
            .call()
            .unwrap();
        server.join().unwrap();
        result
    }

    #[test]
    fn chunked_documents_use_strict_framing_without_auto_relay_retry() {
        // A complete chunked body decodes normally.
        let response = local_response(
            "200 OK",
            "Transfer-Encoding: chunked\r\n",
            b"3\r\nabc\r\n0\r\n\r\n",
        );
        let relay_called = std::cell::Cell::new(false);
        let result = route_document(
            "https://example.invalid/doc",
            &["example.invalid".to_owned()],
            "auto",
            ("https://relay.invalid/", true),
            || Ok(()),
            |check| read_document_response(response, DOCUMENT_READ_CAP, check).map_err(Into::into),
            |_, _| {
                relay_called.set(true);
                Ok("unexpected".into())
            },
        );
        assert_eq!(result.unwrap().body, "abc");
        assert!(!relay_called.get());

        // A truncated chunk is rejected by ureq's strict dechunker and never
        // retried through the relay (a framing error is not a TCP refusal).
        let response = local_response("200 OK", "Transfer-Encoding: chunked\r\n", b"8\r\nabc");
        let relay_called = std::cell::Cell::new(false);
        let result = route_document(
            "https://example.invalid/doc",
            &["example.invalid".to_owned()],
            "auto",
            ("https://relay.invalid/", true),
            || Ok(()),
            |check| read_document_response(response, DOCUMENT_READ_CAP, check).map_err(Into::into),
            |_, _| {
                relay_called.set(true);
                Ok("unexpected".into())
            },
        );
        assert!(result.is_err());
        assert!(!relay_called.get());

        let response = local_response("200 OK", "Content-Length: 3\r\n", b"abc");
        assert_eq!(
            read_document_response(response, 3, || Ok(())).unwrap(),
            "abc"
        );

        // Transfer-Encoding plus Content-Length is ambiguous and refused.
        let response = local_response(
            "200 OK",
            "Transfer-Encoding: chunked\r\nContent-Length: 3\r\n",
            b"3\r\nabc\r\n0\r\n\r\n",
        );
        assert!(read_document_response(response, DOCUMENT_READ_CAP, || Ok(())).is_err());

        // A non-chunked coding is close-delimited: a clean EOF cannot prove a
        // complete body, so it is refused.
        let response = local_response("200 OK", "Transfer-Encoding: identity\r\n", b"abc");
        assert!(read_document_response(response, DOCUMENT_READ_CAP, || Ok(())).is_err());
    }

    #[test]
    fn chunked_partial_media_uses_strict_framing_for_playback_and_download() {
        for download in [false, true] {
            // A complete chunked range decodes to the requested bytes.
            let response = local_response(
                "206 Partial Content",
                "Transfer-Encoding: chunked\r\nContent-Range: bytes 0-2/3\r\n",
                b"3\r\nabc\r\n0\r\n\r\n",
            );
            assert_eq!(
                media_range_response(response, 0, 2, download, || Ok(()))
                    .unwrap()
                    .1,
                b"abc"
            );

            // The range bytes are present but the declared chunk is incomplete;
            // ureq's strict dechunker must reject it instead of reporting EOF.
            let response = local_response(
                "206 Partial Content",
                "Transfer-Encoding: chunked\r\nContent-Range: bytes 0-2/3\r\n",
                b"8\r\nabc",
            );
            assert!(media_range_response(response, 0, 2, download, || Ok(())).is_err());

            let response = local_response(
                "206 Partial Content",
                "Content-Length: 3\r\nContent-Range: bytes 0-2/3\r\n",
                b"abc",
            );
            assert_eq!(
                media_range_response(response, 0, 2, download, || Ok(()))
                    .unwrap()
                    .1,
                b"abc"
            );

            // Ambiguous framing is refused even when the range bytes are present.
            let response = local_response(
                "206 Partial Content",
                "Transfer-Encoding: chunked\r\nContent-Length: 3\r\nContent-Range: bytes 0-2/3\r\n",
                b"3\r\nabc\r\n0\r\n\r\n",
            );
            assert!(media_range_response(response, 0, 2, download, || Ok(())).is_err());
        }
    }

    #[test]
    fn download_requires_exactly_one_decodable_partial_range_header() {
        let valid = local_response(
            "206 Partial Content",
            "cOnTeNt-RaNgE: bytes 0-2/3\r\n",
            b"abc",
        );
        assert_eq!(download_partial_range(&valid).unwrap(), "bytes 0-2/3");
        for headers in [
            b"".as_slice(),
            b"Content-Range: \xff\r\n",
            b"Content-Range: bytes 0-2/3\r\ncontent-range: bytes 0-2/3\r\n",
            b"Content-Range: \xff\r\ncontent-range: bytes 0-2/3\r\n",
            b"Content-Range: bytes 0-2/3\r\ncontent-range: \xff\r\n",
        ] {
            let response = local_response_raw("206 Partial Content", headers, b"abc");
            assert!(download_partial_range(&response).is_err());
        }
    }

    #[test]
    fn download_rejects_ambiguous_or_undecodable_416_range_headers() {
        let valid = local_response(
            "416 Range Not Satisfiable",
            "cOnTeNt-RaNgE: bytes */3\r\n",
            b"",
        );
        assert_eq!(download_unsatisfied_total(&valid, 3).unwrap(), 3);
        let absent = local_response("416 Range Not Satisfiable", "", b"");
        assert_eq!(download_unsatisfied_total(&absent, 3).unwrap(), 0);
        let unknown = local_response(
            "416 Range Not Satisfiable",
            "Content-Range: bytes */*\r\n",
            b"",
        );
        assert_eq!(download_unsatisfied_total(&unknown, 3).unwrap(), 0);
        for headers in [
            b"Content-Range: \xff\r\n".as_slice(),
            b"Content-Range: bytes */3\r\ncontent-range: bytes */8\r\n",
            b"Content-Range: \xff\r\ncontent-range: bytes */3\r\n",
            b"Content-Range: bytes */3\r\ncontent-range: \xff\r\n",
            b"Content-Range: bytes */4\r\n",
            b"Content-Range: bytes */0\r\n",
        ] {
            let response = local_response_raw("416 Range Not Satisfiable", headers, b"");
            assert!(download_unsatisfied_total(&response, 3).is_err());
        }
    }

    #[test]
    fn raw_transport_retains_media_encoding_headers() {
        for status in ["200 OK", "206 Partial Content"] {
            let encoded = local_response(
                status,
                "Content-Encoding: gzip\r\nContent-Length: 0\r\n",
                b"",
            );
            assert_eq!(header(&encoded, "Content-Encoding"), Some("gzip"));
            assert!(validate_download_encoding(&encoded).is_err());
        }
        let identity = local_response(
            "206 Partial Content",
            "Content-Range: bytes 0-2/3\r\n",
            b"abc",
        );
        assert!(validate_download_encoding(&identity).is_ok());
        assert!(header(&identity, "Content-Length").is_none());
        let (total, body) = read_media_body(
            identity.status().as_u16(),
            header(&identity, "Content-Range")
                .map(str::to_owned)
                .as_deref(),
            0,
            2,
            identity.into_body().into_reader(),
            || Ok(()),
        )
        .unwrap();
        assert_eq!((total, body.as_slice()), (3, b"abc".as_slice()));
    }

    #[test]
    fn http_status_diagnostic_discards_server_text_and_locations() {
        let err = safe_get_error("document", ureq::Error::StatusCode(403));
        assert!(matches!(err, CoreError::Network(s) if s == "document GET failed: HTTP 403"));
    }

    #[test]
    fn gzip_transport_rechecks_permit_before_decoding_yields_text() {
        use std::cell::Cell;
        use std::io::Write;

        let mut empty = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        empty.write_all(b"").unwrap();
        let mut bytes = empty.finish().unwrap();
        let boundary = bytes.len();
        let mut text = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        text.write_all(b"synthetic").unwrap();
        bytes.extend(text.finish().unwrap());

        let position = Cell::new(0);
        struct Raw<'a> {
            bytes: &'a [u8],
            position: &'a Cell<usize>,
        }
        impl Read for Raw<'_> {
            fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
                if buf.is_empty() || self.position.get() >= self.bytes.len() {
                    return Ok(0);
                }
                buf[0] = self.bytes[self.position.get()];
                self.position.set(self.position.get() + 1);
                Ok(1)
            }
        }
        let denied = Cell::new(false);
        let result = read_document(
            Raw {
                bytes: &bytes,
                position: &position,
            },
            true,
            100,
            || {
                if position.get() == boundary && !denied.replace(true) {
                    Err(CoreError::CapabilityDenied("test revoked".into()))
                } else {
                    Ok(())
                }
            },
        );
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert_eq!(position.get(), boundary);
        assert_eq!(
            read_document(&bytes[..], true, 100, || Ok(())).unwrap(),
            "synthetic"
        );
    }

    #[test]
    fn wire_budget_rejects_many_gzip_members_without_decoded_output() {
        let member = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default())
            .finish()
            .unwrap();
        let cap = 100;
        let members_at_cap = gzip_input_cap(cap) as usize / member.len();
        let below = member.repeat(members_at_cap);
        assert_eq!(read_document(&below[..], true, cap, || Ok(())).unwrap(), "");
        let above = member.repeat(members_at_cap + 1);
        let mut input = std::io::Cursor::new(above);
        let denied = read_document(&mut input, true, cap, || Ok(()));
        assert!(matches!(denied, Err(CoreError::GzipInputTooLarge)));
        assert_eq!(input.position(), gzip_input_cap(cap) + 1);
    }

    #[test]
    fn auto_does_not_retry_after_gzip_wire_budget_is_exhausted() {
        let result = route_document(
            "https://example.invalid/doc",
            &allow(),
            "auto",
            ("https://relay.invalid/fetch", true),
            || Ok(()),
            |_| Err(CoreError::GzipInputTooLarge.into()),
            |_, _| panic!("wire budget exhaustion must not send a second request"),
        );
        assert!(matches!(result, Err(CoreError::GzipInputTooLarge)));
    }

    #[test]
    fn compressed_documents_remain_bounded_after_decoding() {
        let mut encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        encoder.write_all(b"compressed document").unwrap();
        let compressed = encoder.finish().unwrap();
        let headers = format!(
            "Content-Encoding: GZip\r\nContent-Length: {}\r\n",
            compressed.len()
        );
        let response = local_response("200 OK", &headers, &compressed);
        assert_eq!(
            read_document_response(response, 100, || Ok(())).unwrap(),
            "compressed document"
        );
        let response = local_response("200 OK", &headers, &compressed);
        assert!(read_document_response(response, 3, || Ok(())).is_err());
    }

    #[test]
    fn known_length_probe_does_not_wait_for_the_body_and_checks_revocation() {
        use std::sync::mpsc;
        use std::time::Duration;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (release_tx, release_rx) = mpsc::channel();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = [0; 4096];
            assert!(stream.read(&mut request).unwrap() > 0);
            stream
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\n")
                .unwrap();
            let _ = release_rx.recv_timeout(Duration::from_secs(3));
        });
        let response = ureq::get(&format!("http://{address}/")).call().unwrap();
        let (result_tx, result_rx) = mpsc::channel();
        let worker = std::thread::spawn(move || {
            let result = media_probe_response(response, || Ok(()));
            result_tx.send(result).unwrap();
        });
        let received = result_rx.recv_timeout(Duration::from_secs(1));
        let _ = release_tx.send(());
        server.join().unwrap();
        worker.join().unwrap();
        assert_eq!(received.unwrap().unwrap().0, 3);

        let response = local_response("200 OK", "Content-Length: 3\r\n", b"abc");
        assert!(matches!(
            media_probe_response(response, || Err(CoreError::CapabilityDenied(
                "revoked".into()
            ))),
            Err(CoreError::CapabilityDenied(_))
        ));
    }

    fn allow() -> Vec<String> {
        vec!["example.invalid".to_string()]
    }

    #[test]
    fn full_download_checks_response_shape_and_revocation() {
        let valid = local_response("200 OK", "Content-Length: 3\r\n", b"abc");
        let partial = local_response("206 OK", "Content-Length: 3\r\n", b"abc");
        let ranged = local_response("200 OK", "Content-Range: bytes 0-2/3\r\n", b"abc");
        let encoded = local_response("200 OK", "Content-Encoding: custom\r\n", b"abc");
        assert!(validate_full_response(&valid).is_ok());
        assert!(validate_full_response(&partial).is_err());
        assert!(validate_full_response(&ranged).is_err());
        assert!(validate_full_response(&encoded).is_err());
        assert!(matches!(
            open_full_download(
                "https://example.invalid/video",
                &["example.invalid".into()],
                || Err(CoreError::CapabilityDenied("revoked".into()))
            ),
            Err(CoreError::CapabilityDenied(_))
        ));
    }

    #[test]
    fn revoked_document_cannot_use_direct_or_relay_transport() {
        for mode in ["direct", "relay", "auto"] {
            let mut checks = 0;
            let result = fetch_authorized_text(
                "https://example.invalid/doc",
                &["example.invalid".into()],
                mode,
                "https://relay.invalid/fetch",
                true,
                || {
                    checks += 1;
                    Err(CoreError::CapabilityDenied("revoked".into()))
                },
            );
            assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
            assert_eq!(
                checks, 1,
                "revocation must not trigger a fallback in {mode}"
            );
        }
    }

    #[test]
    fn range_read_stops_after_revocation_during_a_read() {
        let reads = std::cell::Cell::new(0);
        let reader = TestReader(&reads);
        let result = read_media_body(200, None, 0, 10, reader, || {
            if reads.get() == 0 {
                Ok(())
            } else {
                Err(CoreError::CapabilityDenied("revoked".into()))
            }
        });
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert_eq!(reads.get(), 1);

        struct TestReader<'a>(&'a std::cell::Cell<usize>);
        impl Read for TestReader<'_> {
            fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
                self.0.set(self.0.get() + 1);
                buf[0] = 1;
                Ok(1)
            }
        }
    }

    #[test]
    fn media_probe_drain_stops_after_revocation_during_a_read() {
        let reads = std::cell::Cell::new(0);
        struct OneByte<'a>(&'a std::cell::Cell<usize>);
        impl Read for OneByte<'_> {
            fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
                self.0.set(self.0.get() + 1);
                buf[0] = 1;
                Ok(1)
            }
        }
        let result = drain_media_probe(OneByte(&reads), || {
            if reads.get() == 0 {
                Ok(())
            } else {
                Err(CoreError::CapabilityDenied("revoked".into()))
            }
        });
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
        assert_eq!(reads.get(), 1);
        reads.set(0);
        drain_media_probe(OneByte(&reads), || Ok(())).unwrap();
        assert_eq!(reads.get(), 2);
    }

    #[test]
    fn playback_and_download_body_validation_enforces_range_budget() {
        let (total, received) =
            read_media_body(206, Some("bytes 10-12/20"), 10, 12, &b"abc"[..], || Ok(())).unwrap();
        assert_eq!(total, 20);
        assert_eq!(received, b"abc");
        assert!(
            read_media_body(206, Some("bytes 11-13/20"), 10, 12, &b"abc"[..], || Ok(())).is_err()
        );
        assert!(
            read_media_body(206, Some("bytes 10-12/20"), 10, 12, &b"abcd"[..], || Ok(())).is_err()
        );
        assert!(read_media_body(206, None, 10, 12, &b"abc"[..], || Ok(())).is_err());
    }

    #[test]
    fn revocation_during_boundary_probe_takes_precedence_over_oversize() {
        use std::cell::Cell;
        let probing = Cell::new(false);
        let mut initial = &b"abc"[..];
        let reader = ReadFn(|buf: &mut [u8]| {
            if initial.is_empty() {
                assert_eq!(buf.len(), 1);
                probing.set(true);
                buf[0] = b'd';
                Ok(1)
            } else {
                initial.read(buf)
            }
        });
        let result = read_document(reader, false, 3, || {
            if probing.get() {
                Err(CoreError::CapabilityDenied("revoked".into()))
            } else {
                Ok(())
            }
        });
        assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));

        struct ReadFn<F>(F);
        impl<F: FnMut(&mut [u8]) -> std::io::Result<usize>> Read for ReadFn<F> {
            fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
                (self.0)(buf)
            }
        }
    }

    #[test]
    fn ranged_full_media_requires_a_complete_fixed_length_response() {
        for download in [false, true] {
            let response = local_response("200 OK", "Content-Length: 3\r\n", b"abc");
            let (status, body, _, _) =
                media_range_response(response, 1, 2, download, || Ok(())).unwrap();
            assert_eq!((status, body.as_slice()), (200, &b"abc"[..]));

            // A complete chunked representation is accepted now that ureq's
            // dechunker rejects a truncated stream instead of reporting EOF.
            let response = local_response(
                "200 OK",
                "Transfer-Encoding: chunked\r\n",
                b"3\r\nabc\r\n0\r\n\r\n",
            );
            let (status, body, _, _) =
                media_range_response(response, 1, 2, download, || Ok(())).unwrap();
            assert_eq!((status, body.as_slice()), (200, &b"abc"[..]));

            for (headers, body) in [
                ("", &b"abc"[..]),
                ("Content-Length: 3\r\nContent-Length: 3\r\n", &b"abc"[..]),
                (
                    "Content-Length: 3\r\nContent-Range: bytes 10-12/100\r\n",
                    &b"abc"[..],
                ),
                ("Content-Length: 4\r\n", &b"abc"[..]),
            ] {
                let response = local_response("200 OK", headers, body);
                assert!(media_range_response(response, 1, 2, download, || Ok(())).is_err());
            }

            let headers = format!("Content-Length: {}\r\n", RANGE_READ_CAP + 1);
            let response = local_response("200 OK", &headers, b"");
            assert!(matches!(
                media_range_response(response, 1, 2, download, || Ok(())),
                Err(CoreError::FullMediaResponseTooLarge)
            ));
        }
    }

    #[test]
    fn full_media_response_requires_eof_even_at_cap() {
        let body = |n| std::io::repeat(1).take(n);
        assert_eq!(
            read_media_body(200, None, 0, 0, body(RANGE_READ_CAP), || Ok(()))
                .unwrap()
                .1
                .len() as u64,
            RANGE_READ_CAP
        );
        assert!(matches!(
            read_media_body(200, None, 0, 0, body(RANGE_READ_CAP + 1), || Ok(())),
            Err(CoreError::FullMediaResponseTooLarge)
        ));
    }

    #[test]
    fn range_budget_bounds_width_not_absolute_file_offset() {
        assert!(range_width(0, u64::MAX).is_err());
        assert!(range_width(7, 6).is_err());
        assert!(range_width(7, 7 + RANGE_READ_CAP).is_err());
        assert_eq!(
            range_width(u64::MAX - RANGE_READ_CAP + 1, u64::MAX).unwrap(),
            RANGE_READ_CAP
        );
    }

    #[test]
    fn actual_media_read_rejects_known_oversized_full_responses_only() {
        assert!(check_media_response_budget(200, RANGE_READ_CAP).is_ok());
        assert!(check_media_response_budget(200, 0).is_ok());
        assert!(check_media_response_budget(206, RANGE_READ_CAP + 1).is_ok());
        assert!(matches!(
            check_media_response_budget(200, RANGE_READ_CAP + 1),
            Err(CoreError::FullMediaResponseTooLarge)
        ));
    }

    #[test]
    fn large_full_probe_can_precede_a_valid_partial_read() {
        let total = RANGE_READ_CAP + 1;
        assert_eq!(
            media_probe_length(200, None, Some(&total.to_string())),
            total
        );
        let mut body = std::io::Cursor::new([0u8; 32]);
        drain_media_probe(&mut body, || Ok(())).unwrap();
        assert_eq!(body.position(), 2);
        assert_eq!(
            read_media_body(
                206,
                Some(&format!("bytes 10-11/{total}")),
                10,
                11,
                &b"ok"[..],
                || Ok(())
            )
            .unwrap(),
            (total, b"ok".to_vec())
        );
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
        assert_eq!(
            read_document(&b"page"[..], false, 4, || Ok(())).unwrap(),
            "page"
        );
        assert!(read_document(&b"pages"[..], false, 4, || Ok(())).is_err());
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

#[cfg(test)]
mod relay_tests;
