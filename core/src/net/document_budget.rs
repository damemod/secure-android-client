//! Keep stalled system DNS calls out of document execution slots after timeout.
//! Their own slots remain occupied until getaddrinfo actually returns.
use super::{public_resolver, relay_resolver};
use crate::{CoreError, Result};
use std::{
    io,
    net::SocketAddr,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc, Arc,
    },
    time::{Duration, Instant},
};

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

fn resolve(
    active: &'static AtomicUsize,
    limit: usize,
    until: Instant,
    relay: bool,
    netloc: &str,
) -> io::Result<Vec<SocketAddr>> {
    if Instant::now() >= until {
        return Err(timeout());
    }
    if relay {
        if let Ok(addr) = netloc.parse::<SocketAddr>() {
            if addr.ip().is_loopback() {
                return Ok(vec![addr]);
            }
        }
    }
    let netloc = netloc.to_owned();
    lookup(active, limit, until, move || {
        if relay {
            relay_resolver(&netloc)
        } else {
            public_resolver(&netloc)
        }
    })
}

// A fresh document Agent makes one HTTPS request. ureq 2.12.1 wraps both
// TCP connect and TLS handshake failures as ConnectionFailed, so record
// whether the TLS connector was entered before deciding how to route.
#[derive(Default)]
pub(super) struct DirectConnect {
    single_address: AtomicBool,
    tls_entered: AtomicBool,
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

    pub(super) fn can_fallback(&self, error: &ureq::Error) -> bool {
        use std::error::Error as _;
        // ureq reports only the last failure for a list of addresses. With
        // multiple addresses we cannot exclude an earlier ambiguous failure.
        let ureq::Error::Transport(transport) = error else {
            return false;
        };
        self.single_address.load(Ordering::Relaxed)
            && !self.tls_entered.load(Ordering::Relaxed)
            && transport.kind() == ureq::ErrorKind::ConnectionFailed
            && transport
                .source()
                .and_then(|e| e.downcast_ref::<io::Error>())
                .is_some_and(|e| {
                    matches!(
                        e.kind(),
                        io::ErrorKind::ConnectionRefused
                            | io::ErrorKind::NetworkUnreachable
                            | io::ErrorKind::HostUnreachable
                    )
                })
    }
}

#[derive(Copy, Clone)]
pub(super) struct Budget(Instant);
impl Budget {
    pub(super) fn new(budget: Duration) -> Self {
        Self(Instant::now() + budget.min(TOTAL))
    }
    pub(super) fn remaining(self) -> Result<Duration> {
        let until = self.0;
        #[cfg(test)]
        let until = match (
            super::FIRST_DOCUMENT_BYTE.get(),
            super::RESPONSE_WINDOW.get(),
        ) {
            (Some(start), Some(duration)) => until.min(start + duration),
            _ => until,
        };
        let remaining = until.saturating_duration_since(Instant::now());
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
        let tls = tls_roots().clone();
        let window = ConnectWindow::new(Instant::now(), self.0)?;
        Ok(self.agent_in_window(
            window,
            https_only,
            connect_phase,
            tls,
            move |until, netloc| resolve(&ACTIVE, DNS_SLOTS, until, relay, netloc),
        ))
    }

    #[cfg(test)]
    pub(super) fn agent_with(
        self,
        https_only: bool,
        connect_phase: Option<Arc<DirectConnect>>,
        tls: Arc<ureq::rustls::ClientConfig>,
        resolver: impl Fn(&str) -> io::Result<Vec<SocketAddr>> + Send + Sync + 'static,
    ) -> Result<ureq::Agent> {
        Ok(self.agent_in_window(
            ConnectWindow::new(Instant::now(), self.0)?,
            https_only,
            connect_phase,
            tls,
            move |_, netloc| resolver(netloc),
        ))
    }

    fn agent_in_window(
        self,
        window: ConnectWindow,
        https_only: bool,
        connect_phase: Option<Arc<DirectConnect>>,
        tls: Arc<ureq::rustls::ClientConfig>,
        resolver: impl Fn(Instant, &str) -> io::Result<Vec<SocketAddr>> + Send + Sync + 'static,
    ) -> ureq::Agent {
        ureq::AgentBuilder::new()
            .try_proxy_from_env(false)
            .redirects(0)
            .https_only(https_only)
            .max_idle_connections(0)
            .tls_connector(Arc::new(DocumentTls(self, tls, connect_phase.clone())))
            .timeout_connect(window.timeout)
            .timeout_read(TOTAL)
            .resolver(move |netloc: &str| -> io::Result<Vec<SocketAddr>> {
                let until = window.resolver_deadline(Instant::now())?;
                let addresses = resolver(until, netloc)?;
                if Instant::now() >= until {
                    return Err(timeout());
                }
                if let Some(phase) = &connect_phase {
                    phase.resolved(&addresses);
                }
                Ok(addresses)
            })
            .build()
    }
}

#[derive(Copy, Clone)]
struct ConnectWindow {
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

    fn resolver_deadline(self, entry: Instant) -> io::Result<Instant> {
        // ureq 2.12.1 computes Instant::now() + timeout_connect immediately
        // before invoking the resolver. This later snapshot bounds that
        // internal deadline even if request setup was descheduled.
        match entry.checked_add(self.timeout) {
            Some(latest_connect_deadline) if latest_connect_deadline <= self.cutoff => {
                Ok(latest_connect_deadline)
            }
            _ => Err(timeout()),
        }
    }
}

// ureq installs a socket timeout before rustls::complete_io, which can perform
// many reads before the HTTP response deadline starts. Apply the remaining
// time to each underlying operation, including the handshake itself.
#[derive(Debug)]
struct DeadlineSocket {
    io: Box<dyn ureq::ReadWrite>,
    until: Instant,
}
impl DeadlineSocket {
    fn remaining(&self) -> io::Result<Duration> {
        let d = self.until.saturating_duration_since(Instant::now());
        if d.is_zero() {
            Err(timeout())
        } else {
            Ok(d)
        }
    }
    fn tcp(&self) -> io::Result<&std::net::TcpStream> {
        self.io
            .socket()
            .ok_or_else(|| io::Error::other("document transport requires a socket"))
    }
}
impl io::Read for DeadlineSocket {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.tcp()?.set_read_timeout(Some(self.remaining()?))?;
        self.io.read(buf)
    }
}
impl io::Write for DeadlineSocket {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.tcp()?.set_write_timeout(Some(self.remaining()?))?;
        self.io.write(buf)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.tcp()?.set_write_timeout(Some(self.remaining()?))?;
        self.io.flush()
    }
}
impl ureq::ReadWrite for DeadlineSocket {
    fn socket(&self) -> Option<&std::net::TcpStream> {
        self.io.socket()
    }
}
pub(super) struct DocumentTls(
    pub Budget,
    pub Arc<ureq::rustls::ClientConfig>,
    pub Option<Arc<DirectConnect>>,
);
impl ureq::TlsConnector for DocumentTls {
    fn connect(
        &self,
        dns_name: &str,
        io: Box<dyn ureq::ReadWrite>,
    ) -> std::result::Result<Box<dyn ureq::ReadWrite>, ureq::Error> {
        if let Some(phase) = &self.2 {
            phase.tls_entered.store(true, Ordering::Relaxed);
        }
        self.1.connect(
            dns_name,
            Box::new(DeadlineSocket {
                io,
                until: self.0 .0,
            }),
        )
    }
}
fn tls_roots() -> &'static std::sync::Arc<ureq::rustls::ClientConfig> {
    use ureq::rustls::{crypto::ring, ClientConfig, RootCertStore};
    static CONFIG: std::sync::OnceLock<std::sync::Arc<ClientConfig>> = std::sync::OnceLock::new();
    CONFIG.get_or_init(|| {
        std::sync::Arc::new(
            ClientConfig::builder_with_provider(ring::default_provider().into())
                .with_safe_default_protocol_versions()
                .expect("ring supports default TLS versions")
                .with_root_certificates(RootCertStore {
                    roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
                })
                .with_no_client_auth(),
        )
    })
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
        let latest_entry = long.cutoff - long.timeout;
        assert_eq!(long.resolver_deadline(latest_entry).unwrap(), long.cutoff);
        assert_eq!(
            long.resolver_deadline(latest_entry + Duration::from_nanos(1))
                .unwrap_err()
                .kind(),
            io::ErrorKind::TimedOut,
        );
        let short = ConnectWindow::new(start, start + Duration::from_millis(40)).unwrap();
        assert_eq!(short.cutoff, start + Duration::from_millis(40));
        assert_eq!(short.timeout, Duration::from_millis(30));
        assert_eq!(
            short.resolver_deadline(start).unwrap(),
            start + short.timeout
        );
        assert!(ConnectWindow::new(start, start).is_err());
    }

    #[test]
    fn late_tcp_setup_rejects_before_dns_or_loopback_connect() {
        use std::error::Error as _;
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let endpoint = listener.local_addr().unwrap();
        let now = Instant::now();
        let window =
            ConnectWindow::new(now - Duration::from_secs(1), now + Duration::from_secs(1)).unwrap();
        assert!(
            now < window.cutoff,
            "test should model an exhausted start allowance"
        );
        let calls = Arc::new(AtomicUsize::new(0));
        let resolver_calls = Arc::clone(&calls);
        let agent = Budget::new(TOTAL).agent_in_window(
            window,
            false,
            None,
            tls_roots().clone(),
            move |_, _| {
                resolver_calls.fetch_add(1, Ordering::Relaxed);
                Ok(vec![endpoint])
            },
        );
        let error = agent
            .get(&format!("http://{endpoint}/"))
            .call()
            .unwrap_err();
        assert!(matches!(
            &error, ureq::Error::Transport(error) if error.kind() == ureq::ErrorKind::Dns
        ));
        assert_eq!(
            error
                .source()
                .unwrap()
                .downcast_ref::<io::Error>()
                .unwrap()
                .kind(),
            io::ErrorKind::TimedOut,
        );
        assert_eq!(calls.load(Ordering::Relaxed), 0);
        assert_eq!(
            listener.accept().unwrap_err().kind(),
            io::ErrorKind::WouldBlock
        );
    }

    #[test]
    fn saturated_dns_does_not_block_numeric_loopback_relay() {
        static FULL: AtomicUsize = AtomicUsize::new(DNS_SLOTS);
        let until = Instant::now() + TOTAL;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let literal = listener.local_addr().unwrap().to_string();
        let address = resolve(&FULL, DNS_SLOTS, until, true, &literal).unwrap()[0];
        let _client = std::net::TcpStream::connect(address).unwrap();
        let _accepted = listener.accept().unwrap();
        for host in ["127.0.0.1:1300", "[::1]:1300"] {
            assert_eq!(
                resolve(&FULL, DNS_SLOTS, until, true, host).unwrap(),
                vec![host.parse::<SocketAddr>().unwrap()]
            );
            assert_eq!(
                resolve(&FULL, DNS_SLOTS, until, false, host)
                    .unwrap_err()
                    .kind(),
                io::ErrorKind::WouldBlock
            );
        }
        assert_eq!(
            resolve(&FULL, DNS_SLOTS, until, true, "relay.invalid:443")
                .unwrap_err()
                .kind(),
            io::ErrorKind::WouldBlock
        );
    }
    #[test]
    fn typed_refusal_from_tls_is_not_a_tcp_connect_failure() {
        use std::error::Error as _;
        use std::net::{TcpListener, TcpStream};
        use ureq::TlsConnector;

        #[derive(Debug)]
        struct RefusingIo(TcpStream);
        impl io::Read for RefusingIo {
            fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
                Err(io::ErrorKind::ConnectionRefused.into())
            }
        }
        impl io::Write for RefusingIo {
            fn write(&mut self, _: &[u8]) -> io::Result<usize> {
                Err(io::ErrorKind::ConnectionRefused.into())
            }
            fn flush(&mut self) -> io::Result<()> {
                Ok(())
            }
        }
        impl ureq::ReadWrite for RefusingIo {
            fn socket(&self) -> Option<&TcpStream> {
                Some(&self.0)
            }
        }

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let stream = TcpStream::connect(address).unwrap();
        let phase = Arc::new(DirectConnect::default());
        phase.resolved(&[address]);
        let connector = DocumentTls(
            Budget::new(CONNECT),
            tls_roots().clone(),
            Some(phase.clone()),
        );
        let error = connector
            .connect("origin.invalid", Box::new(RefusingIo(stream)))
            .unwrap_err();
        assert!(matches!(
            &error,
            ureq::Error::Transport(transport) if transport.kind() == ureq::ErrorKind::ConnectionFailed
        ));
        assert_eq!(
            error
                .source()
                .unwrap()
                .downcast_ref::<io::Error>()
                .unwrap()
                .kind(),
            io::ErrorKind::ConnectionRefused
        );
        assert!(!phase.can_fallback(&error));
    }

    #[test]
    fn tls_socket_checks_the_same_deadline_on_every_operation() {
        use std::io::{Read, Write};
        use std::net::{TcpListener, TcpStream};
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (mut peer, _) = listener.accept().unwrap();
        let mut io = DeadlineSocket {
            io: Box::new(client),
            until: Instant::now() + CONNECT,
        };
        peer.write_all(b"ab").unwrap();
        io.read_exact(&mut [0; 1]).unwrap();
        let first = io.tcp().unwrap().read_timeout().unwrap().unwrap();
        io.until = Instant::now() + Duration::from_secs(1);
        io.read_exact(&mut [0; 1]).unwrap();
        assert!(io.tcp().unwrap().read_timeout().unwrap().unwrap() < first);
        io.until = Instant::now();
        assert_eq!(io.write(b"x").unwrap_err().kind(), io::ErrorKind::TimedOut);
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
}
