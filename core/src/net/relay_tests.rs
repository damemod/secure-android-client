//! Local socket matrix for the production document router. A fixture resolver
//! and CA are installed only on the test Agent, never the production Agent.
use super::*;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use std::time::Duration;

#[cfg(unix)]
use super::document_budget::{map_resolution_error, ring_crypto_provider};
#[cfg(unix)]
use ureq::config::Config;
#[cfg(unix)]
use ureq::tls::{RootCerts, TlsConfig, TlsProvider};
#[cfg(unix)]
use ureq::unversioned::resolver::{DefaultResolver, ResolvedSocketAddrs, Resolver};
#[cfg(unix)]
use ureq::unversioned::transport::NextTimeout;

const TARGET: &str = "https://origin.invalid/doc?term=safe";
#[cfg(unix)]
const HTTPS: &str = "https://relay.invalid/fetch";
#[cfg(unix)]
const EXTERNAL_HTTP: &str = "http://relay.invalid/fetch";

fn read_request(mut stream: impl Read) {
    // Best-effort drain of the request head. A peer can close or time out
    // mid-line (especially on Windows, where read timeouts surface as
    // WouldBlock); that is a fixture detail, never the behaviour under test.
    for line in BufReader::new(&mut stream).lines() {
        match line {
            Ok(line) if line.is_empty() => break,
            Ok(_) => {}
            Err(_) => break,
        }
    }
}

fn respond(mut stream: impl Read + Write, body: &[u8], status: &str) {
    read_request(&mut stream);
    write!(
        stream,
        "HTTP/1.1 {status}\r\nConnection: close\r\nContent-Length: {}\r\n\r\n",
        body.len()
    )
    .unwrap();
    stream.write_all(body).unwrap();
    stream.flush().unwrap();
}

struct Locals {
    address: SocketAddr,
    done: Arc<AtomicBool>,
    thread: std::thread::JoinHandle<usize>,
}

impl Locals {
    fn start(handler: impl Fn(TcpStream) + Send + 'static) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        listener.set_nonblocking(true).unwrap();
        let done = Arc::new(AtomicBool::new(false));
        let shutdown = Arc::clone(&done);
        let thread = std::thread::spawn(move || {
            let mut count = 0;
            loop {
                match listener.accept() {
                    Ok((stream, _)) => {
                        count += 1;
                        stream
                            .set_read_timeout(Some(Duration::from_secs(3)))
                            .unwrap();
                        handler(stream);
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        if shutdown.load(Ordering::Acquire) {
                            return count;
                        }
                        std::thread::sleep(Duration::from_millis(1));
                    }
                    Err(e) => panic!("{e}"),
                }
            }
        });
        Self {
            address,
            done,
            thread,
        }
    }

    fn stop(self) -> usize {
        self.done.store(true, Ordering::Release);
        self.thread.join().unwrap()
    }
}

#[cfg(unix)]
fn tls() -> (Arc<rustls::ServerConfig>, TlsConfig) {
    use rustls::{
        pki_types::{CertificateDer, PrivatePkcs8KeyDer},
        ServerConfig,
    };
    // Test certificates generated from ephemeral keys by the local harness.
    let fixture = std::env::var_os("SECURE_CORE_RELAY_TLS_FIXTURE").unwrap();
    let dir = std::path::Path::new(&fixture);
    let cert = CertificateDer::from(std::fs::read(dir.join("relay.der")).unwrap());
    let key = PrivatePkcs8KeyDer::from(std::fs::read(dir.join("relay-key.der")).unwrap());
    let ca = CertificateDer::from(std::fs::read(dir.join("ca.der")).unwrap());
    let server = ServerConfig::builder()
        .with_no_client_auth()
        .with_single_cert(vec![cert], key.into())
        .unwrap();
    // ureq 3.x takes a `TlsConfig` instead of a ready-made `ClientConfig`.
    // Trust only the fixture CA so the matrix never reaches the public web.
    let ca_cert = ureq::tls::Certificate::from_der(ca.as_ref()).to_owned();
    let client = tls_config_with_roots(Arc::new(vec![ca_cert]));
    (Arc::new(server), client)
}

/// Build a test-only `TlsConfig` that trusts exactly the given roots. This
/// replaces the direct `rustls::ClientConfig` injection the 2.x API accepted.
#[cfg(unix)]
fn tls_config_with_roots(roots: Arc<Vec<ureq::tls::Certificate<'static>>>) -> TlsConfig {
    TlsConfig::builder()
        .provider(TlsProvider::Rustls)
        .unversioned_rustls_crypto_provider(ring_crypto_provider())
        .root_certs(RootCerts::Specific(roots))
        .build()
}

/// Adapts the old `Fn(&str) -> io::Result<Vec<SocketAddr>>` resolver into the
/// `Resolver` trait that ureq 3.x requires. The closure receives the same
/// `host:port` string as before; the I/O error is mapped to a host-free tag.
#[cfg(unix)]
struct ClosureResolver<F>(F);

#[cfg(unix)]
impl<F> std::fmt::Debug for ClosureResolver<F> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("ClosureResolver")
    }
}

#[cfg(unix)]
impl<F> Resolver for ClosureResolver<F>
where
    F: Fn(&str) -> std::io::Result<Vec<SocketAddr>> + Send + Sync + 'static,
{
    fn resolve(
        &self,
        uri: &http::Uri,
        _config: &Config,
        _timeout: NextTimeout,
    ) -> std::result::Result<ResolvedSocketAddrs, ureq::Error> {
        let scheme = uri
            .scheme()
            .ok_or_else(|| ureq::Error::BadUri("missing scheme".into()))?;
        let authority = uri
            .authority()
            .ok_or_else(|| ureq::Error::BadUri("missing authority".into()))?;
        let name = DefaultResolver::host_and_port(scheme, authority)
            .ok_or_else(|| ureq::Error::BadUri("missing port".into()))?;
        let addrs = (self.0)(&name).map_err(map_resolution_error)?;
        let mut out = ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)));
        for addr in addrs {
            out.push(addr);
        }
        if out.is_empty() {
            return Err(ureq::Error::HostNotFound);
        }
        Ok(out)
    }

    fn empty(&self) -> ResolvedSocketAddrs {
        ResolvedSocketAddrs::from_fn(|_| SocketAddr::from(([0, 0, 0, 0], 0)))
    }
}

// Keep the port bound, without listening, so the kernel rejects the real
// connection and a parallel test cannot claim the address in the meantime.
#[cfg(unix)]
fn refused_origin() -> (std::os::fd::OwnedFd, SocketAddr) {
    use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
    // SAFETY: each socket syscall receives a live descriptor and a correctly
    // sized IPv4 address. OwnedFd closes the socket even if a check fails.
    unsafe {
        let fd = libc::socket(libc::AF_INET, libc::SOCK_STREAM, 0);
        assert!(fd >= 0, "{}", std::io::Error::last_os_error());
        let guard = OwnedFd::from_raw_fd(fd);
        let mut addr: libc::sockaddr_in = std::mem::zeroed();
        addr.sin_family = libc::AF_INET as _;
        addr.sin_addr.s_addr = u32::from_ne_bytes([127, 0, 0, 1]);
        let mut len = std::mem::size_of_val(&addr) as libc::socklen_t;
        let ptr = std::ptr::addr_of_mut!(addr).cast::<libc::sockaddr>();
        assert_eq!(libc::bind(guard.as_raw_fd(), ptr, len), 0);
        assert_eq!(libc::getsockname(guard.as_raw_fd(), ptr, &mut len), 0);
        (
            guard,
            (Ipv4Addr::LOCALHOST, u16::from_be(addr.sin_port)).into(),
        )
    }
}

#[cfg(unix)]
fn direct_fixture(
    budget: Budget,
    tls: TlsConfig,
    resolver: impl Fn(&str) -> std::io::Result<Vec<SocketAddr>> + Send + Sync + 'static,
    check: &mut impl FnMut() -> Result<()>,
) -> std::result::Result<String, DocumentFailure> {
    let phase = Arc::new(DirectConnect::default());
    let recorded_phase = phase.clone();
    let verify_host = move |name: &str| {
        assert_eq!(name, "origin.invalid:443");
        let addresses = resolver(name)?;
        // Mirror the production DocumentResolver: record the resolved address
        // count so fallback eligibility reflects a single-address refusal.
        recorded_phase.resolved(&addresses);
        Ok(addresses)
    };
    let agent = budget.agent_with(true, Some(phase.clone()), tls, ClosureResolver(verify_host))?;
    send_document(agent.get(TARGET), budget, Some(&phase), check)
}

#[cfg(unix)]
#[test]
#[ignore = "run scripts/check-relay-matrix.sh to generate an ephemeral test CA"]
fn transport_matrix_counts_actual_connections() {
    use rustls::{ServerConnection, StreamOwned};

    let (server, client) = tls();
    for strict in [false, true] {
        for mode in ["direct", "relay", "auto"] {
            for relay_kind in ["loopback_http", "https", "external_http"] {
                let origin_tls = Arc::clone(&server);
                let origin = Locals::start(move |stream| {
                    let conn = ServerConnection::new(Arc::clone(&origin_tls)).unwrap();
                    respond(StreamOwned::new(conn, stream), b"origin", "200 OK");
                });
                let relay_tls = Arc::clone(&server);
                let relay = Locals::start(move |stream| {
                    if relay_kind == "https" {
                        let conn = ServerConnection::new(Arc::clone(&relay_tls)).unwrap();
                        respond(StreamOwned::new(conn, stream), b"relay", "200 OK");
                    } else {
                        respond(stream, b"relay", "200 OK");
                    }
                });
                let local = format!("http://{}/fetch", relay.address);
                let url = match relay_kind {
                    "loopback_http" => local.as_str(),
                    "https" => HTTPS,
                    _ => EXTERNAL_HTTP,
                };
                let (_refusal_guard, refusal_addr) = refused_origin();
                let origin_addr = if mode == "auto" {
                    refusal_addr
                } else {
                    origin.address
                };
                let direct_attempted = Arc::new(AtomicBool::new(false));
                let attempted = direct_attempted.clone();
                let relay_addr = relay.address;
                let budget = Budget::new(Duration::from_secs(3));
                let result = route_document(
                    TARGET,
                    &["origin.invalid".into()],
                    mode,
                    (url, strict),
                    || Ok(()),
                    |check| {
                        direct_fixture(
                            budget,
                            client.clone(),
                            move |_| {
                                assert!(!attempted.swap(true, Ordering::Relaxed));
                                Ok(vec![origin_addr])
                            },
                            check,
                        )
                    },
                    |route, check| {
                        let agent = budget.agent_with(
                            strict,
                            None,
                            client.clone(),
                            ClosureResolver(move |_: &str| Ok(vec![relay_addr])),
                        )?;
                        send_document(agent.get(route), budget, None, check)
                            .map_err(DocumentFailure::into_core)
                    },
                );
                let origin_count = origin.stop();
                let relay_count = relay.stop();
                let allowed_relay =
                    relay_kind == "https" || (relay_kind == "loopback_http" && !strict);
                assert_eq!(direct_attempted.load(Ordering::Relaxed), mode != "relay");
                assert_eq!(origin_count, usize::from(mode == "direct"));
                assert_eq!(relay_count, usize::from(mode != "direct" && allowed_relay));
                if mode == "direct" {
                    let receipt = result.unwrap();
                    assert_eq!((receipt.body.as_str(), receipt.route), ("origin", "direct"));
                } else if allowed_relay {
                    let receipt = result.unwrap();
                    assert_eq!((receipt.body.as_str(), receipt.route), ("relay", "relay"));
                } else if strict && relay_kind == "loopback_http" {
                    assert!(matches!(result, Err(CoreError::RelayHttpsRequired)));
                } else {
                    assert!(matches!(result, Err(CoreError::PluginInvalid(_))));
                }
                println!("{mode},{strict},{relay_kind},{origin_count},{relay_count}");
            }
        }
    }
}

#[cfg(unix)]
#[test]
#[ignore = "run scripts/check-relay-matrix.sh to generate an ephemeral test CA"]
fn auto_terminal_failures_make_no_relay_connections() {
    use rustls::{ServerConnection, StreamOwned};
    use std::io::{Error, ErrorKind};

    let (tls_server, tls_client) = tls();
    let relay = Locals::start(|stream| respond(stream, b"unexpected relay", "200 OK"));
    let relay_url = format!("http://{}/fetch", relay.address);
    let allowed = ["origin.invalid".into()];
    type TestResolver = Box<dyn Fn(&str) -> std::io::Result<Vec<SocketAddr>> + Send + Sync>;
    let route = |client, resolver: TestResolver| {
        let budget = Budget::new(Duration::from_secs(3));
        route_document(
            TARGET,
            &allowed,
            "auto",
            (&relay_url, false),
            || budget.remaining().map(|_| ()),
            |check| direct_fixture(budget, client, resolver, check),
            |url, check| fetch_relay_text(budget, url, false, check),
        )
    };

    for (label, raw) in [
        ("direct success", "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".to_owned()),
        ("redirect", format!("HTTP/1.1 302 Found\r\nLocation: {relay_url}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")),
        ("403", "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_owned()),
        ("404", "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_owned()),
        ("500", "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_owned()),
        ("429", "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_owned()),
        ("503", "HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_owned()),
        ("malformed HTTP", "invalid HTTP response\r\n".to_owned()),
        ("malformed gzip", "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 3\r\nConnection: close\r\n\r\nbad".to_owned()),
        ("truncated body", "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\na".to_owned()),
    ] {
        let config = tls_server.clone();
        let origin = Locals::start(move |stream| {
            let conn = ServerConnection::new(config.clone()).unwrap();
            let mut tls = StreamOwned::new(conn, stream);
            read_request(&mut tls);
            tls.write_all(raw.as_bytes()).unwrap();
            tls.flush().unwrap();
            tls.conn.send_close_notify();
            let _ = tls.flush();
        });
        let addr = origin.address;
        let result = route(tls_client.clone(), Box::new(move |_| Ok(vec![addr])));
        assert_eq!(origin.stop(), 1, "{label}");
        if label == "direct success" {
            let receipt = result.unwrap();
            assert_eq!((receipt.body.as_str(), receipt.route), ("ok", "direct"));
        } else if let Ok(status) = label.parse::<u16>() {
            assert!(matches!(result, Err(CoreError::HttpStatus(code)) if code == status));
        } else {
            assert!(result.is_err(), "{label}: {result:?}");
        }
    }

    // No trusted roots: TLS verification must fail against the fixture server.
    let untrusted_client = tls_config_with_roots(Arc::new(Vec::new()));
    let origin = Locals::start(move |mut stream| {
        let mut conn = ServerConnection::new(tls_server.clone()).unwrap();
        let _ = conn.complete_io(&mut stream);
    });
    let addr = origin.address;
    assert!(route(untrusted_client, Box::new(move |_| Ok(vec![addr]))).is_err());
    assert_eq!(origin.stop(), 1);

    for kind in [
        ErrorKind::ConnectionRefused,
        ErrorKind::PermissionDenied,
        ErrorKind::TimedOut,
        ErrorKind::WouldBlock,
    ] {
        // DNS failures remain terminal even when their source happens to
        // carry the same I/O kind as an eligible TCP refusal.
        assert!(route(
            tls_client.clone(),
            Box::new(move |_| Err(Error::from(kind)))
        )
        .is_err());
    }
    let (_guard1, addr1) = refused_origin();
    let (_guard2, addr2) = refused_origin();
    assert!(route(tls_client, Box::new(move |_| Ok(vec![addr1, addr2]))).is_err());
    assert_eq!(relay.stop(), 0);
}

#[test]
fn revoked_direct_attempt_never_contacts_relay() {
    let relay = Locals::start(|stream| respond(stream, b"unexpected relay", "200 OK"));
    let revoked = std::cell::Cell::new(false);
    let budget = Budget::new(Duration::from_secs(3));
    let result = route_document(
        TARGET,
        &["origin.invalid".into()],
        "auto",
        (&format!("http://{}/fetch", relay.address), false),
        || {
            if revoked.get() {
                return Err(CoreError::CapabilityDenied("revoked".into()));
            }
            budget.remaining().map(|_| ())
        },
        |_| {
            revoked.set(true);
            Err(DocumentFailure::ConnectUnavailable(CoreError::Network(
                "fixture".into(),
            )))
        },
        |url, check| fetch_relay_text(budget, url, false, check),
    );
    assert!(matches!(result, Err(CoreError::CapabilityDenied(_))));
    assert_eq!(relay.stop(), 0);
}

#[test]
fn in_flight_http_relay_is_revoked_and_strict_retries_make_no_connections() {
    let revoked = Arc::new(AtomicBool::new(false));
    let switch = Arc::clone(&revoked);
    let relay = Locals::start(move |stream| {
        // The request reached the old relay before the policy change. A late
        // response must be discarded, and the new policy must not reconnect.
        switch.store(true, Ordering::Release);
        respond(stream, b"late response", "200 OK");
    });
    let url = format!("http://{}/fetch", relay.address);
    let allowed = ["origin.invalid".into()];
    let stale = fetch_authorized_text(TARGET, &allowed, "relay", &url, false, || {
        if revoked.load(Ordering::Acquire) {
            Err(CoreError::CapabilityDenied("revoked".into()))
        } else {
            Ok(())
        }
    });
    assert!(matches!(stale, Err(CoreError::CapabilityDenied(_))));
    let current = fetch_authorized_text(TARGET, &allowed, "relay", &url, true, || Ok(()));
    assert!(matches!(current, Err(CoreError::RelayHttpsRequired)));
    assert_eq!(relay.stop(), 1);
}

#[test]
fn exhausted_direct_budget_never_contacts_relay() {
    let relay = Locals::start(|_| panic!("expired fallback connected"));
    let budget = Budget::new(Duration::from_millis(30));
    let result = route_document(
        TARGET,
        &["origin.invalid".into()],
        "auto",
        (&format!("http://{}/", relay.address), false),
        || budget.remaining().map(|_| ()),
        |_| {
            std::thread::sleep(Duration::from_millis(40));
            Err(DocumentFailure::ConnectUnavailable(CoreError::Network(
                "fixture".into(),
            )))
        },
        |route, check| fetch_relay_text(budget, route, false, check),
    );
    assert!(matches!(result, Err(CoreError::Network(message)) if message.contains("deadline")));
    assert_eq!(relay.stop(), 0);
}

#[test]
fn trickling_relay_response_expires_with_progress() {
    // The 20ms request-start allowance stays strict in production. This
    // fixture therefore confirms the connection first and only then starts the
    // response trickle, so a descheduled test thread cannot turn a response
    // timeout into a pre-connect timeout that reaches zero handlers.
    let (connected_tx, connected_rx) = std::sync::mpsc::channel();
    let (start_tx, start_rx) = std::sync::mpsc::channel();
    let relay = Locals::start(move |mut stream| {
        for line in BufReader::new(&mut stream).lines() {
            match line {
                Ok(line) if line.is_empty() => break,
                Ok(_) => {}
                Err(_) => break,
            }
        }
        // CONNECT has reached the local server. Hold the response until the
        // fixture has observed the connection.
        let _ = connected_tx.send(());
        if start_rx.recv_timeout(Duration::from_secs(3)).is_err() {
            return;
        }
        // The response headers are only written after the coordinator has
        // started the response-phase clock, so a descheduled test thread
        // cannot consume the header deadline before the response exists.
        write!(
            stream,
            "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 600\r\n\r\n"
        )
        .unwrap();
        for _ in 0..600 {
            if stream.write_all(b"a").is_err() {
                break;
            }
            std::thread::sleep(Duration::from_millis(40));
        }
    });
    let coordinator = std::thread::spawn(move || {
        connected_rx
            .recv_timeout(Duration::from_secs(3))
            .expect("relay fixture must observe the connection");
        // Only now start the 1.2s response window. The 600-byte trickle at
        // 40ms each cannot finish in it, and every earlier scheduling pause
        // stays inside the separate 10s connect allowance.
        start_tx.send(()).unwrap();
    });
    let receipt = fetch_document_receipt_with_budget(
        TARGET,
        &["origin.invalid".into()],
        "relay",
        &format!("http://{}/", relay.address),
        false,
        Duration::from_millis(1200),
        || Ok(()),
    );
    coordinator.join().unwrap();
    assert!(matches!(receipt, Err(CoreError::Network(_))));
    assert_eq!(relay.stop(), 1);
}
