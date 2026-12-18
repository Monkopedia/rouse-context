//! WARN-level logging for rejected device client certificates (#947).
//!
//! The relay terminates TLS on its own API listener (device `/ws`, `/renew`,
//! `/register`, ...) and verifies device client certificates there against
//! the device CA. A client cert that fails verification (unknown CA, expired,
//! bad chain) aborts the handshake. Those failures used to surface only as a
//! debug-level "Connection error", so a regenerated device CA would lock every
//! device out with nothing visible at INFO or above.
//!
//! This module logs those rejections at WARN, rate-limited per peer so a
//! scanner cannot flood the journal. Handshakes with no client cert at all are
//! allowed by the verifier (unauthenticated endpoints) and never reach here.

use lru::LruCache;
use std::io;
use std::net::{IpAddr, Ipv6Addr, SocketAddr};
use std::num::NonZeroUsize;
use std::sync::Mutex;
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio_rustls::server::TlsStream;
use tokio_rustls::TlsAcceptor;
use tracing::warn;

/// At most one WARN per peer per this interval.
pub const REJECT_LOG_INTERVAL: Duration = Duration::from_secs(60);

/// Most peers tracked at once. Beyond this the least recently seen peer is
/// forgotten (and may log again sooner), which keeps memory bounded no matter
/// how many addresses a scanner uses.
pub const REJECT_LOG_CAPACITY: usize = 4096;

struct Entry {
    last_logged: Instant,
    suppressed: u64,
}

/// Per-peer rate limiter for client-cert rejection warnings.
///
/// IPv4 peers are keyed by address; IPv6 peers by their /64, since one host
/// usually owns a whole /64 and could otherwise rotate addresses to get a
/// fresh log line on every attempt.
pub struct ClientCertRejectLog {
    entries: Mutex<LruCache<IpAddr, Entry>>,
    interval: Duration,
}

impl Default for ClientCertRejectLog {
    fn default() -> Self {
        Self::new(
            REJECT_LOG_INTERVAL,
            NonZeroUsize::new(REJECT_LOG_CAPACITY).expect("capacity is non-zero"),
        )
    }
}

impl ClientCertRejectLog {
    pub fn new(interval: Duration, capacity: NonZeroUsize) -> Self {
        Self {
            entries: Mutex::new(LruCache::new(capacity)),
            interval,
        }
    }

    /// Number of peers currently tracked.
    pub fn len(&self) -> usize {
        self.entries.lock().unwrap_or_else(|e| e.into_inner()).len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Record a rejection from `ip` at `now`. Returns `Some(suppressed)` if a
    /// warning should be logged, where `suppressed` is how many rejections from
    /// this peer were not logged since its previous warning. Returns `None` if
    /// this one should be suppressed.
    ///
    /// A peer evicted from the cache loses its suppressed count; that only
    /// happens once more than `capacity` other peers were rejected since.
    pub fn should_log_at(&self, ip: IpAddr, now: Instant) -> Option<u64> {
        let key = bucket(ip);
        let mut entries = self.entries.lock().unwrap_or_else(|e| e.into_inner());
        match entries.get_mut(&key) {
            Some(entry) if now.saturating_duration_since(entry.last_logged) < self.interval => {
                entry.suppressed = entry.suppressed.saturating_add(1);
                None
            }
            Some(entry) => {
                let suppressed = entry.suppressed;
                *entry = Entry {
                    last_logged: now,
                    suppressed: 0,
                };
                Some(suppressed)
            }
            None => {
                entries.put(
                    key,
                    Entry {
                        last_logged: now,
                        suppressed: 0,
                    },
                );
                Some(0)
            }
        }
    }
}

/// Collapse an address to its rate-limit key: IPv4 as is, IPv6 to its /64.
fn bucket(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V4(_) => ip,
        IpAddr::V6(v6) => {
            let s = v6.segments();
            IpAddr::V6(Ipv6Addr::new(s[0], s[1], s[2], s[3], 0, 0, 0, 0))
        }
    }
}

/// If `err` is a TLS handshake failure caused by the server rejecting the
/// peer's client certificate, return the reason rustls gave.
///
/// tokio-rustls surfaces rustls errors as `io::Error`s wrapping the
/// `rustls::Error`. On the server side, `InvalidCertificate` can only come
/// from verifying the client's certificate. A peer that rejects *our*
/// certificate shows up as `AlertReceived` instead and is not matched.
pub fn client_cert_rejection(err: &io::Error) -> Option<&rustls::CertificateError> {
    match err.get_ref()?.downcast_ref::<rustls::Error>()? {
        rustls::Error::InvalidCertificate(reason) => Some(reason),
        _ => None,
    }
}

/// Log `err` at WARN if it is a client-cert rejection and the peer is not
/// rate-limited. Returns whether a warning was emitted. Other handshake
/// failures are left to the caller's existing debug logging.
pub fn log_handshake_failure(
    log: &ClientCertRejectLog,
    err: &io::Error,
    peer: SocketAddr,
    sni: Option<&str>,
) -> bool {
    log_handshake_failure_at(log, err, peer, sni, Instant::now())
}

fn log_handshake_failure_at(
    log: &ClientCertRejectLog,
    err: &io::Error,
    peer: SocketAddr,
    sni: Option<&str>,
    now: Instant,
) -> bool {
    let Some(reason) = client_cert_rejection(err) else {
        return false;
    };
    let Some(suppressed) = log.should_log_at(peer.ip(), now) else {
        return false;
    };
    // SNI is client-supplied: Debug-format it so control characters are
    // escaped. On this listener it is the relay hostname, never a
    // passthrough SNI carrying an integration secret.
    warn!(
        peer = %peer.ip(),
        sni = ?sni,
        error = ?reason,
        suppressed,
        "Rejected client certificate"
    );
    true
}

/// Accept a TLS connection on the relay API listener, logging a rejected
/// client certificate via [`log_handshake_failure`]. The error is returned
/// unchanged either way.
pub async fn accept_relay_tls<IO>(
    acceptor: &TlsAcceptor,
    stream: IO,
    peer: SocketAddr,
    sni: Option<&str>,
    log: &ClientCertRejectLog,
) -> io::Result<TlsStream<IO>>
where
    IO: AsyncRead + AsyncWrite + Unpin,
{
    let result = acceptor.accept(stream).await;
    if let Err(e) = &result {
        log_handshake_failure(log, e, peer, sni);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::CertificateError;
    use tracing_test::traced_test;

    fn ip(s: &str) -> IpAddr {
        s.parse().unwrap()
    }

    fn limiter(capacity: usize) -> ClientCertRejectLog {
        ClientCertRejectLog::new(REJECT_LOG_INTERVAL, NonZeroUsize::new(capacity).unwrap())
    }

    fn cert_err(e: CertificateError) -> io::Error {
        io::Error::new(
            io::ErrorKind::InvalidData,
            rustls::Error::InvalidCertificate(e),
        )
    }

    // --- rate limiter -------------------------------------------------

    #[test]
    fn first_rejection_from_a_peer_is_logged() {
        let log = limiter(16);
        assert_eq!(
            log.should_log_at(ip("203.0.113.5"), Instant::now()),
            Some(0)
        );
    }

    #[test]
    fn repeat_within_interval_is_suppressed_then_counted() {
        let log = limiter(16);
        let peer = ip("203.0.113.5");
        let t0 = Instant::now();
        assert_eq!(log.should_log_at(peer, t0), Some(0));
        assert_eq!(log.should_log_at(peer, t0 + Duration::from_secs(1)), None);
        assert_eq!(log.should_log_at(peer, t0 + Duration::from_secs(30)), None);
        assert_eq!(log.should_log_at(peer, t0 + Duration::from_secs(59)), None);
        // Window over: log again, reporting the three suppressed.
        assert_eq!(log.should_log_at(peer, t0 + REJECT_LOG_INTERVAL), Some(3));
        // Counter resets with the new window.
        assert_eq!(
            log.should_log_at(peer, t0 + REJECT_LOG_INTERVAL + Duration::from_secs(1)),
            None
        );
        assert_eq!(
            log.should_log_at(peer, t0 + 2 * REJECT_LOG_INTERVAL),
            Some(1)
        );
    }

    #[test]
    fn peers_are_limited_independently() {
        let log = limiter(16);
        let t0 = Instant::now();
        assert_eq!(log.should_log_at(ip("203.0.113.5"), t0), Some(0));
        assert_eq!(log.should_log_at(ip("203.0.113.6"), t0), Some(0));
        assert_eq!(log.should_log_at(ip("203.0.113.5"), t0), None);
    }

    #[test]
    fn ipv6_peers_share_a_slash_64() {
        let log = limiter(16);
        let t0 = Instant::now();
        assert_eq!(log.should_log_at(ip("2001:db8:1:2::1"), t0), Some(0));
        assert_eq!(log.should_log_at(ip("2001:db8:1:2:ffff::9"), t0), None);
        assert_eq!(log.should_log_at(ip("2001:db8:1:3::1"), t0), Some(0));
    }

    #[test]
    fn memory_is_bounded_by_capacity() {
        let log = limiter(8);
        let t0 = Instant::now();
        for i in 0..1000u32 {
            let peer = IpAddr::V4(std::net::Ipv4Addr::from(0x0a00_0000 + i));
            assert_eq!(log.should_log_at(peer, t0), Some(0));
        }
        assert_eq!(log.len(), 8);
    }

    // --- classification -----------------------------------------------

    #[test]
    fn classifies_certificate_errors_as_rejections() {
        let err = cert_err(CertificateError::UnknownIssuer);
        assert_eq!(
            client_cert_rejection(&err),
            Some(&CertificateError::UnknownIssuer)
        );
        let err = cert_err(CertificateError::Expired);
        assert_eq!(
            client_cert_rejection(&err),
            Some(&CertificateError::Expired)
        );
    }

    #[test]
    fn other_handshake_errors_are_not_rejections() {
        let alert = io::Error::new(
            io::ErrorKind::InvalidData,
            rustls::Error::AlertReceived(rustls::AlertDescription::BadCertificate),
        );
        assert!(client_cert_rejection(&alert).is_none());
        let plain = io::Error::new(io::ErrorKind::ConnectionReset, "reset");
        assert!(client_cert_rejection(&plain).is_none());
        let eof = io::Error::from(io::ErrorKind::UnexpectedEof);
        assert!(client_cert_rejection(&eof).is_none());
    }

    // --- logging ------------------------------------------------------

    #[test]
    #[traced_test]
    fn rejection_logs_warn_with_peer_sni_and_kind() {
        let log = limiter(16);
        let peer: SocketAddr = "198.51.100.7:44321".parse().unwrap();
        let err = cert_err(CertificateError::UnknownIssuer);

        assert!(log_handshake_failure(
            &log,
            &err,
            peer,
            Some("relay.rousecontext.com")
        ));
        assert!(logs_contain("WARN"));
        assert!(logs_contain("Rejected client certificate"));
        assert!(logs_contain("198.51.100.7"));
        assert!(logs_contain("relay.rousecontext.com"));
        assert!(logs_contain("UnknownIssuer"));
    }

    #[test]
    #[traced_test]
    fn repeated_rejections_log_once_then_report_suppressed() {
        let log = limiter(16);
        let peer: SocketAddr = "198.51.100.7:1".parse().unwrap();
        let err = cert_err(CertificateError::Expired);
        let t0 = Instant::now();

        assert!(log_handshake_failure_at(&log, &err, peer, None, t0));
        for s in 1..=4 {
            assert!(!log_handshake_failure_at(
                &log,
                &err,
                peer,
                None,
                t0 + Duration::from_secs(s)
            ));
        }
        assert!(log_handshake_failure_at(
            &log,
            &err,
            peer,
            None,
            t0 + REJECT_LOG_INTERVAL
        ));
        logs_assert(|lines: &[&str]| {
            let warns: Vec<_> = lines.iter().filter(|l| l.contains("WARN")).collect();
            if warns.len() != 2 {
                return Err(format!("expected 2 WARN lines, got {warns:?}"));
            }
            if !warns[1].contains("suppressed=4") {
                return Err(format!("second WARN lacks suppressed=4: {}", warns[1]));
            }
            Ok(())
        });
    }

    #[test]
    #[traced_test]
    fn non_cert_failure_does_not_warn() {
        let log = limiter(16);
        let peer: SocketAddr = "198.51.100.7:1".parse().unwrap();
        let err = io::Error::from(io::ErrorKind::UnexpectedEof);

        assert!(!log_handshake_failure(&log, &err, peer, None));
        assert!(!logs_contain("WARN"));
        assert!(
            log.is_empty(),
            "non-cert failures must not use limiter slots"
        );
    }
}
