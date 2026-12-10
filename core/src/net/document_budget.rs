//! Keep stalled system DNS calls out of document execution slots after timeout.
//! Their own slots remain occupied until getaddrinfo actually returns.
//!
//! ureq 3.x replaces the 2.x `resolver(&str)` closure and `TlsConnector` with a
//! `Resolver` trait and a `Connector` chain. This module keeps the same safety
//! semantics on top of the new API:
//!   * every resolved address must be a public IP (DNS-rebinding defense),
//!   * DNS work is capped by a slot pool and a deadline,
//!   * direct-vs-relay fallback only fires for an unambiguous, pre-TLS TCP
//!     refusal on a single resolved address.
use super::{public_resolver, relay_resolver};
use crate::{CoreError, Result};
use std::{
    fmt, io,
    net::{IpAddr, SocketAddr},
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc, Arc,
    },
    time::{Duration, Instant},
};

use http::uri::Authority;
use http::Uri;
use ureq::config::Config;
use ureq::tls::{TlsConfig, TlsProvider};
use ureq::unversioned::resolver::{DefaultResolver, ResolvedSocketAddrs, Resolver};
use ureq::unversioned::transport::{
    ConnectionDetails, Connector, NextTimeout, RustlsConnector, TcpConnector, Transport,
};
use ureq::{Error, Timeout};

pub(super) const TOTAL: Duration = Duration::from_secs(20);
const CONNECT: Duration = Duration::from_secs(10);
// Allow request setup to reach ureq's resolver without spending the entire
// route window. A longer scheduling delay fails closed before DNS or TCP.
const CONNECT_START_ALLOWANCE: Duration = Duration::from_millis(20);
const DNS_SLOTS: usize = 4;
static ACTIVE: AtomicUsize = AtomicUsize::new(0);

struct Slot(&'static AtomicUsize);
impl Drop for Slot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::Release);
    }
}

fn timeout() -> io::Error {
    io::Error::new(io::ErrorKind::TimedOut, "document deadline expired")
}

/// An address list resolved to private, loopback, link-local, CGNAT or other
/// reserved space. This is reported as a distinct, host-free diagnostic so a
/// rebinding answer is never silently treated as an ordinary DNS failure.
#[derive(Debug)]
pub(super) struct NonPublicResolution;

impl fmt::Display for NonPublicResolution {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "resolved address is not public")
    }
}
impl std::error::Error for NonPublicResolution {}

fn lookup<T: Send + 'static>(
    active: &'static AtomicUsize,
    limit: usize,
    until: Instant,
    job: impl FnOnce() -> io::Result<T> + Send + 'static,
) -> io::Result<T> {
    if Instant::now() >= until {
        return Err(timeout());
    }
    active
        .try_update(Ordering::AcqRel, Ordering::Acquire, |n| {
            (n < limit).then_some(n + 1)
        })
        .map_err(|_| {
            io::Error::new(io::ErrorKind::WouldBlock, "document DNS capacity exhausted")
        })?;
    let slot = Slot(active);
    let (tx, rx) = mpsc::sync_channel(1);
    std::thread::Builder::new()
        .name("document-dns".into())
        .spawn(move || {
            if Instant::now() < until {
                let result = job();
                // The lookup is finished. Release its capacity before waking
                // the caller, which may immediately start another lookup.
                drop(slot);
                let _ = tx.send(result);
            }
        })?;
    rx.recv_timeout(until.saturating_duration_since(Instant::now()))
        .map_err(|_| timeout())?
}

/// Turn a `NextTimeout` into an absolute deadline for the DNS slot pool.
/// `NotHappening` means no per-phase resolve budget is configured, so the
/// route-level budget (`TOTAL`) is the fallback ceiling.
fn resolver_deadline(timeout: NextTimeout) -> Instant {
    match timeout.after {
        ureq::unversioned::transport::time::Duration::Exact(d) => Instant::now() + d,
        ureq::unversioned::transport::time::Duration::NotHappening => Instant::now() + TOTAL,
    }
}

fn loopback_literal(scheme: &http::uri::Scheme, authority: &Authority) -> Option<SocketAddr> {
    let host = authority
        .host()
        .trim_start_matches('[')
        .trim_end_matches(']');
    let ip: IpAddr = host.parse().ok()?;
    if !ip.is_loopback() {
        return None;
    }
    // Use the scheme's default port when the URI omits one. Assuming 443 for
    // an `http://127.0.0.1` relay connected to port 443 instead of 80, which
    // silently broke plaintext local relays with no explicit port.
    let port = authority.port_u16().or_else(|| match scheme.as_str() {
        "http" => Some(80),
        "https" => Some(443),
        _ => None,
    })?;
    Some(SocketAddr::new(ip, port))
}

fn single(addr: SocketAddr) -> ResolvedSocketAddrs {
    let mut addrs = ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)));
    addrs.push(addr);
    addrs
}

pub(super) fn map_resolution_error(error: io::Error) -> Error {
    match error.kind() {
        // A saturated local DNS slot pool is a capacity signal, distinct from
        // an ordinary lookup failure.
        io::ErrorKind::WouldBlock => Error::Io(error),
        io::ErrorKind::PermissionDenied => Error::Other(Box::new(NonPublicResolution)),
        io::ErrorKind::TimedOut => Error::Timeout(Timeout::Resolve),
        _ => Error::Io(error),
    }
}

/// Production resolver for the shared media/image Agent. It pins every
/// connection to a public IP validated at resolve time, exactly like the
/// document resolver, but without relay or direct-connect phase tracking.
#[derive(Debug, Default)]
pub(super) struct PublicResolver;

impl Resolver for PublicResolver {
    fn resolve(
        &self,
        uri: &Uri,
        _config: &Config,
        timeout: NextTimeout,
    ) -> std::result::Result<ResolvedSocketAddrs, Error> {
        let scheme = uri.scheme().ok_or(Error::HostNotFound)?;
        let authority = uri.authority().ok_or(Error::HostNotFound)?;
        let host_port =
            DefaultResolver::host_and_port(scheme, authority).ok_or(Error::HostNotFound)?;
        let until = resolver_deadline(timeout);
        let addrs = lookup(&ACTIVE, DNS_SLOTS, until, move || {
            public_resolver(&host_port)
        })
        .map_err(map_resolution_error)?;
        let mut out = ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)));
        for addr in addrs {
            if out.len() >= 16 {
                break;
            }
            out.push(addr);
        }
        if out.is_empty() {
            return Err(Error::HostNotFound);
        }
        Ok(out)
    }

    fn empty(&self) -> ResolvedSocketAddrs {
        ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)))
    }
}

/// Resolve a document target to public addresses only, capped by the DNS slot
/// pool and the resolve-phase deadline. A relay target that is a literal
/// loopback address bypasses DNS entirely (an app-owned local service).
#[derive(Debug)]
pub(super) struct DocumentResolver {
    relay: bool,
    phase: Option<Arc<DirectConnect>>,
}

impl DocumentResolver {
    pub(super) fn new(relay: bool, phase: Option<Arc<DirectConnect>>) -> Self {
        Self { relay, phase }
    }
}

impl DocumentResolver {
    /// Core resolution logic with an injectable slot counter. Production goes
    /// through the trait impl with the real `ACTIVE` pool; tests inject a
    /// saturated counter to prove fail-closed behaviour without real lookups.
    fn resolve_with(
        &self,
        active: &'static AtomicUsize,
        uri: &Uri,
        timeout: NextTimeout,
    ) -> std::result::Result<ResolvedSocketAddrs, Error> {
        let scheme = uri.scheme().ok_or(Error::HostNotFound)?;
        let authority = uri.authority().ok_or(Error::HostNotFound)?;

        if self.relay {
            if let Some(addr) = loopback_literal(scheme, authority) {
                return Ok(single(addr));
            }
        }

        let host_port =
            DefaultResolver::host_and_port(scheme, authority).ok_or(Error::HostNotFound)?;
        let until = resolver_deadline(timeout);
        let relay = self.relay;
        let addrs = lookup(active, DNS_SLOTS, until, move || {
            if relay {
                relay_resolver(&host_port)
            } else {
                public_resolver(&host_port)
            }
        })
        .map_err(map_resolution_error)?;

        let mut out = ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)));
        for addr in addrs {
            if out.len() >= 16 {
                break;
            }
            out.push(addr);
        }
        if out.is_empty() {
            return Err(Error::HostNotFound);
        }
        if let Some(phase) = &self.phase {
            phase.resolved(&out);
        }
        Ok(out)
    }
}

impl Resolver for DocumentResolver {
    fn resolve(
        &self,
        uri: &Uri,
        _config: &Config,
        timeout: NextTimeout,
    ) -> std::result::Result<ResolvedSocketAddrs, Error> {
        self.resolve_with(&ACTIVE, uri, timeout)
    }

    fn empty(&self) -> ResolvedSocketAddrs {
        ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)))
    }
}

// A fresh document Agent makes one HTTPS request. ureq 3.x reports a bare TCP
// connect failure as `Error::Io` (unlike 2.x, which wrapped every connect and
// TLS failure as `ConnectionFailed`). Record the resolved-address count and
// whether the TLS connector was entered before deciding how to route.
#[derive(Default)]
pub(super) struct DirectConnect {
    single_address: AtomicBool,
    tls_entered: AtomicBool,
}

impl fmt::Debug for DirectConnect {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("DirectConnect")
            .field("single_address", &self.single_address())
            .field("tls_entered", &self.tls_entered())
            .finish()
    }
}

impl DirectConnect {
    pub(super) fn resolved(&self, addresses: &[SocketAddr]) {
        self.single_address
            .store(addresses.len() == 1, Ordering::Relaxed);
    }

    /// Read-only diagnostic accessors. They never alter routing state.
    pub(super) fn tls_entered(&self) -> bool {
        self.tls_entered.load(Ordering::Relaxed)
    }

    /// Read-only diagnostic accessors. They never alter routing state.
    pub(super) fn single_address(&self) -> bool {
        self.single_address.load(Ordering::Relaxed)
    }

    pub(super) fn can_fallback(&self, error: &Error) -> bool {
        // ureq reports only the last failure for a list of addresses. With
        // multiple addresses we cannot exclude an earlier ambiguous failure.
        self.single_address.load(Ordering::Relaxed)
            && !self.tls_entered.load(Ordering::Relaxed)
            && matches!(
                error,
                Error::Io(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::ConnectionRefused
                            | io::ErrorKind::NetworkUnreachable
                            | io::ErrorKind::HostUnreachable
                    )
            )
    }
}

/// Marks the transition into TLS: once the marker runs, the TCP connection has
/// succeeded and any later failure is not an eligible direct-connect refusal.
#[derive(Debug)]
struct TlsEnteredMarker(Option<Arc<DirectConnect>>);

impl<In: Transport> Connector<In> for TlsEnteredMarker {
    type Out = In;

    fn connect(
        &self,
        details: &ConnectionDetails,
        chained: Option<In>,
    ) -> std::result::Result<Option<Self::Out>, Error> {
        if details.needs_tls() {
            if let Some(phase) = &self.0 {
                phase.tls_entered.store(true, Ordering::Relaxed);
            }
        }
        Ok(chained)
    }
}

#[derive(Copy, Clone)]
pub(super) struct Budget(Instant);
impl Budget {
    pub(super) fn new(budget: Duration) -> Self {
        Self(Instant::now() + budget.min(TOTAL))
    }
    pub(super) fn remaining(self) -> Result<Duration> {
        let remaining = self.0.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            Err(CoreError::Network("document deadline expired".into()))
        } else {
            Ok(remaining)
        }
    }

    pub(super) fn agent(
        self,
        relay: bool,
        https_only: bool,
        connect_phase: Option<Arc<DirectConnect>>,
    ) -> Result<ureq::Agent> {
        let window = ConnectWindow::new(Instant::now(), self.0)?;
        Ok(self.agent_in_window(
            window,
            https_only,
            connect_phase.clone(),
            tls_config(),
            DocumentResolver::new(relay, connect_phase),
        ))
    }

    #[cfg(all(test, unix))]
    pub(super) fn agent_with<R: Resolver>(
        self,
        https_only: bool,
        connect_phase: Option<Arc<DirectConnect>>,
        tls: TlsConfig,
        resolver: R,
    ) -> Result<ureq::Agent> {
        Ok(self.agent_in_window(
            ConnectWindow::new(Instant::now(), self.0)?,
            https_only,
            connect_phase,
            tls,
            resolver,
        ))
    }

    fn agent_in_window<R: Resolver>(
        self,
        window: ConnectWindow,
        https_only: bool,
        connect_phase: Option<Arc<DirectConnect>>,
        tls: TlsConfig,
        resolver: R,
    ) -> ureq::Agent {
        let connector =
            ().chain(TcpConnector::default())
                .chain(TlsEnteredMarker(connect_phase))
                .chain(RustlsConnector::default());
        let config = ureq::Agent::config_builder()
            .proxy(None)
            .https_only(https_only)
            .max_redirects(0)
            .max_idle_connections(0)
            .tls_config(tls)
            // Honor the route's remaining budget instead of the constant
            // TOTAL: a late-started request must not outlive its deadline.
            .timeout_global(Some(
                window
                    .cutoff
                    .saturating_duration_since(Instant::now())
                    .max(Duration::from_millis(1)),
            ))
            .timeout_connect(Some(window.timeout))
            .timeout_resolve(Some(window.timeout))
            .build();
        ureq::Agent::with_parts(config, connector, resolver)
    }
}

#[derive(Copy, Clone)]
struct ConnectWindow {
    // Kept as the window's explicit absolute bound and asserted in tests.
    // ureq 3 enforces the timeout itself, so production code does not read it.
    #[allow(dead_code)]
    cutoff: Instant,
    timeout: Duration,
}

impl ConnectWindow {
    fn new(now: Instant, document_deadline: Instant) -> Result<Self> {
        let remaining = document_deadline.saturating_duration_since(now);
        if remaining.is_zero() {
            return Err(CoreError::Network("document deadline expired".into()));
        }
        let allowance = CONNECT_START_ALLOWANCE.min(remaining / 4);
        Ok(Self {
            cutoff: document_deadline,
            timeout: CONNECT.min(remaining - allowance),
        })
    }
}

/// A rustls client config pinned to the ring crypto provider and Mozilla root
/// certificates. The ring provider is pure Rust and avoids the aws-lc-rs native
/// build toolchain on Android, while still validating against webpki roots.
/// Ring is kept deliberately: it is a pure-Rust provider, so Android builds do
/// not need the aws-lc-rs native toolchain. rustls 0.23.48 marks it deprecated
/// only because it lacks post-quantum key exchange; that is an accepted tradeoff
/// here (no PQ requirement, and changing provider would break cross-compilation).
pub(super) fn ring_crypto_provider() -> Arc<rustls::crypto::CryptoProvider> {
    #[allow(deprecated)]
    Arc::new(rustls::crypto::ring::default_provider())
}

pub(super) fn tls_config() -> TlsConfig {
    TlsConfig::builder()
        .provider(TlsProvider::Rustls)
        .unversioned_rustls_crypto_provider(ring_crypto_provider())
        .build()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn connect_window_caps_tcp_at_the_document_or_route_deadline() {
        let start = Instant::now();
        let long = ConnectWindow::new(start, start + TOTAL).unwrap();
        assert_eq!(long.timeout, CONNECT);
        assert_eq!(long.cutoff, start + TOTAL);
        let short = ConnectWindow::new(start, start + Duration::from_millis(40)).unwrap();
        assert_eq!(short.cutoff, start + Duration::from_millis(40));
        assert_eq!(short.timeout, Duration::from_millis(30));
        assert!(ConnectWindow::new(start, start).is_err());
    }

    #[test]
    fn saturated_dns_does_not_block_numeric_loopback_relay() {
        static FULL: AtomicUsize = AtomicUsize::new(DNS_SLOTS);
        let until = Instant::now() + TOTAL;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let literal = listener.local_addr().unwrap().to_string();
        let timeout = NextTimeout::default();
        let resolver = DocumentResolver::new(true, None);

        // loopback literal fast path does not touch the saturated slot pool.
        let uri: Uri = format!("http://{literal}/").parse().unwrap();
        let addrs = resolver.resolve_with(&FULL, &uri, timeout).unwrap();
        assert_eq!(addrs.len(), 1);
        assert!(addrs[0].ip().is_loopback());

        // A non-literal relay host consults the pool and fails closed.
        let uri: Uri = "http://relay.invalid:443/".parse().unwrap();
        let err = resolver.resolve_with(&FULL, &uri, timeout).unwrap_err();
        assert!(matches!(err, Error::Io(e) if e.kind() == io::ErrorKind::WouldBlock));

        // A non-relay resolver rejects a loopback literal from the saturated pool.
        let resolver = DocumentResolver::new(false, None);
        let uri: Uri = "http://127.0.0.1:1300/".parse().unwrap();
        let err = resolver.resolve_with(&FULL, &uri, timeout).unwrap_err();
        assert!(matches!(err, Error::Io(e) if e.kind() == io::ErrorKind::WouldBlock));
        FULL.store(0, Ordering::Release);
        let _ = until;
    }

    #[test]
    fn relay_loopback_literal_uses_scheme_default_port() {
        static SLOTS: AtomicUsize = AtomicUsize::new(DNS_SLOTS);
        let resolver = DocumentResolver::new(true, None);
        let timeout = NextTimeout::default();

        // A plaintext local relay with no explicit port must reach port 80,
        // not the HTTPS default that the old hard-coded fallback assumed.
        let uri: Uri = "http://127.0.0.1/".parse().unwrap();
        let addrs = resolver.resolve_with(&SLOTS, &uri, timeout).unwrap();
        assert_eq!(addrs.len(), 1);
        assert_eq!(addrs[0].port(), 80);

        // HTTPS without a port still uses 443.
        let uri: Uri = "https://127.0.0.1/".parse().unwrap();
        let addrs = resolver.resolve_with(&SLOTS, &uri, timeout).unwrap();
        assert_eq!(addrs[0].port(), 443);

        // An explicit port always wins over the scheme default.
        let uri: Uri = "http://127.0.0.1:8080/".parse().unwrap();
        let addrs = resolver.resolve_with(&SLOTS, &uri, timeout).unwrap();
        assert_eq!(addrs[0].port(), 8080);
        SLOTS.store(0, Ordering::Release);
    }

    #[test]
    fn non_public_resolution_is_distinct_from_capacity() {
        // Resolving a name to private space must surface as NonPublicResolution,
        // never as a retryable TCP refusal.
        static EMPTY: AtomicUsize = AtomicUsize::new(0);
        let until = Instant::now() + TOTAL;
        let result = lookup(&EMPTY, DNS_SLOTS, until, || {
            public_resolver("127.0.0.1:443")
        });
        assert!(result.is_err());
        // public_resolver rejects loopback with PermissionDenied; map it.
        let mapped = map_resolution_error(result.unwrap_err());
        assert!(matches!(
            mapped,
            Error::Other(e) if e.downcast_ref::<NonPublicResolution>().is_some()
        ));
    }

    #[test]
    fn timed_out_dns_holds_capacity_until_worker_exits() {
        static TEST_ACTIVE: AtomicUsize = AtomicUsize::new(0);
        let (release, wait) = mpsc::channel();
        let (started, entered) = mpsc::channel();
        let caller = std::thread::spawn(move || {
            lookup(
                &TEST_ACTIVE,
                1,
                Instant::now() + Duration::from_millis(300),
                move || {
                    started.send(()).unwrap();
                    wait.recv().unwrap();
                    Ok(())
                },
            )
        });
        entered.recv_timeout(Duration::from_secs(2)).unwrap();
        assert_eq!(
            caller.join().unwrap().unwrap_err().kind(),
            io::ErrorKind::TimedOut
        );
        assert_eq!(
            lookup(&TEST_ACTIVE, 1, Instant::now() + CONNECT, || Ok(()))
                .unwrap_err()
                .kind(),
            io::ErrorKind::WouldBlock
        );
        release.send(()).unwrap();
        let until = Instant::now() + Duration::from_secs(2);
        while TEST_ACTIVE.load(Ordering::Acquire) != 0 {
            assert!(Instant::now() < until);
            std::thread::yield_now();
        }
        assert!(lookup(&TEST_ACTIVE, 1, until, || Ok(())).is_ok());
    }

    #[test]
    fn only_a_single_pre_tls_tcp_refusal_is_fallible() {
        let phase = DirectConnect::default();
        assert!(!phase.can_fallback(&Error::Io(io::Error::new(
            io::ErrorKind::ConnectionRefused,
            "refused"
        ))));
        phase.resolved(&[SocketAddr::from(([1, 1, 1, 1], 443))]);
        assert!(phase.can_fallback(&Error::Io(io::Error::new(
            io::ErrorKind::ConnectionRefused,
            "refused"
        ))));
        assert!(phase.can_fallback(&Error::Io(io::Error::new(
            io::ErrorKind::NetworkUnreachable,
            "net"
        ))));
        assert!(phase.can_fallback(&Error::Io(io::Error::new(
            io::ErrorKind::HostUnreachable,
            "host"
        ))));
        // A timeout or other I/O error is not an eligible refusal.
        assert!(!phase.can_fallback(&Error::Timeout(Timeout::Connect)));
        assert!(!phase.can_fallback(&Error::Io(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "denied"
        ))));
        // Entering TLS makes any later failure terminal.
        phase.tls_entered.store(true, Ordering::Relaxed);
        assert!(!phase.can_fallback(&Error::Io(io::Error::new(
            io::ErrorKind::ConnectionRefused,
            "refused"
        ))));
    }
}
