//! Issue #829: certificate issuance must survive the `/register` client
//! going away.
//!
//! axum drops the handler future when the client closes the request. Before
//! #829 issuance ran inline in that future, so a client that gave up during
//! the DNS-propagation wait silently cancelled issuance and left the
//! `_acme-challenge` TXT record behind. These tests drive
//! [`DetachedAcmeClient`] (issuance in a relay-owned task, one per
//! subdomain, results held for retries) over a real [`RealAcmeClient`] and
//! the stateful mock ACME server from #842, with a DNS stub whose
//! propagation wait is held open until the test releases it.

mod mock_acme;

use async_trait::async_trait;
use mock_acme::{client, spawn, Authz, Mock};
use rouse_relay::acme::{AcmeClient, DetachedAcmeClient};
use rouse_relay::dns_challenge::{DnsChallengeProvider, DnsError, TxtHandle};
use std::io::Write;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::sync::{Notify, Semaphore};

/// DNS stub whose propagation wait blocks until [`GatedDns::release`].
struct GatedDns {
    calls: Mutex<Vec<String>>,
    entered: Notify,
    gate: Semaphore,
    /// How long `delete_txt` takes before it records the delete.
    delete_delay: Mutex<Duration>,
    /// `delete_txt` never returns (a Cloudflare API call that hangs).
    delete_hangs: AtomicBool,
}

impl GatedDns {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            calls: Mutex::new(Vec::new()),
            entered: Notify::new(),
            gate: Semaphore::new(0),
            delete_delay: Mutex::new(Duration::ZERO),
            delete_hangs: AtomicBool::new(false),
        })
    }
    fn release(&self) {
        // Plenty of permits: every waiter, present and future, gets through.
        self.gate.add_permits(1000);
    }
    fn count(&self, call: &str) -> usize {
        self.calls
            .lock()
            .unwrap()
            .iter()
            .filter(|c| *c == call)
            .count()
    }
    async fn wait_entered(&self) {
        tokio::time::timeout(Duration::from_secs(10), self.entered.notified())
            .await
            .expect("issuance never reached the propagation wait");
    }
}

#[async_trait]
impl DnsChallengeProvider for GatedDns {
    async fn publish_txt(&self, _name: &str, _value: &str) -> Result<TxtHandle, DnsError> {
        self.calls.lock().unwrap().push("publish".to_string());
        Ok(TxtHandle("gated".to_string()))
    }
    async fn wait_for_propagation(&self, _name: &str, _value: &str) -> Result<(), DnsError> {
        self.entered.notify_one();
        let _permit = self.gate.acquire().await.expect("gate open");
        Ok(())
    }
    async fn delete_txt(&self, _handle: &TxtHandle) {
        if self.delete_hangs.load(Ordering::SeqCst) {
            std::future::pending::<()>().await;
        }
        let delay = *self.delete_delay.lock().unwrap();
        tokio::time::sleep(delay).await;
        self.calls.lock().unwrap().push("delete".to_string());
    }
    async fn cleanup_stale(&self, _name: &str) -> Result<(), DnsError> {
        Ok(())
    }
}

fn device_csr(key: &rcgen::KeyPair) -> Vec<u8> {
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    params.serialize_request(key).unwrap().der().to_vec()
}

/// The leaf cert's SubjectPublicKeyInfo equals the key's.
fn cert_has_key(cert_pem: &str, key: &rcgen::KeyPair) -> bool {
    let leaf = pem::parse(cert_pem).unwrap();
    let (_, cert) = x509_parser::parse_x509_certificate(leaf.contents()).unwrap();
    cert.tbs_certificate.subject_pki.raw == key.public_key_der()
}

async fn pending_mock() -> Mock {
    spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await
}

fn detached(mock: &Mock, dns: Arc<GatedDns>) -> Arc<DetachedAcmeClient> {
    Arc::new(DetachedAcmeClient::new(Arc::new(client(mock, dns))))
}

/// Start `/register`-style issuance in a task the test can drop, as axum
/// drops the handler future when the client disconnects.
fn start(
    tracked: &Arc<DetachedAcmeClient>,
    csr: Vec<u8>,
) -> tokio::task::JoinHandle<Result<rouse_relay::acme::CertificateBundle, String>> {
    let tracked = tracked.clone();
    tokio::spawn(async move {
        tracked
            .issue_certificate("sub", Some(&csr))
            .await
            .map_err(|e| e.to_string())
    })
}

/// Wait until `cond` holds, or fail after 10 s.
async fn eventually(what: &str, mut cond: impl FnMut() -> bool) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    while !cond() {
        assert!(tokio::time::Instant::now() < deadline, "timed out: {what}");
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
}

/// The client drops mid-propagation-wait. Issuance still completes in the
/// background, and a later retry with the same key (a freshly signed CSR)
/// gets that cert without a new order.
#[tokio::test]
async fn client_drop_mid_wait_completes_and_later_retry_gets_cert() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();

    let first = start(&tracked, device_csr(&key));
    dns.wait_entered().await;
    first.abort();
    let _ = first.await;

    dns.release();
    eventually("background issuance downloads the cert", || {
        mock.count("cert/") == 1
    })
    .await;
    eventually("TXT record deleted", || dns.count("delete") == 1).await;

    let bundle = tracked
        .issue_certificate("sub", Some(&device_csr(&key)))
        .await
        .expect("retry gets the background cert");
    assert!(cert_has_key(&bundle.cert_pem, &key));
    assert_eq!(mock.count("newOrder"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("finalize/"), 1, "calls: {:?}", mock.calls());
    assert_eq!(dns.count("publish"), 1);
    assert_eq!(dns.count("delete"), 1);
}

/// The client drops and retries while the first issuance is still waiting:
/// the retry joins it rather than starting a second one.
#[tokio::test]
async fn retry_during_wait_joins_in_flight_issuance() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();

    let first = start(&tracked, device_csr(&key));
    dns.wait_entered().await;
    first.abort();
    let _ = first.await;

    let retry = start(&tracked, device_csr(&key));
    tokio::time::sleep(Duration::from_millis(50)).await;
    dns.release();
    let bundle = retry.await.unwrap().expect("retry joins and gets the cert");
    assert!(cert_has_key(&bundle.cert_pem, &key));
    assert_eq!(mock.count("newOrder"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("chall/"), 1, "calls: {:?}", mock.calls());
    assert_eq!(dns.count("publish"), 1);
    assert_eq!(dns.count("delete"), 1);
}

/// Concurrent retries for the same subdomain and key share one issuance.
#[tokio::test]
async fn concurrent_retries_share_single_issuance() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();

    let handles: Vec<_> = (0..4).map(|_| start(&tracked, device_csr(&key))).collect();
    dns.wait_entered().await;
    tokio::time::sleep(Duration::from_millis(50)).await;
    dns.release();
    for h in handles {
        let bundle = h.await.unwrap().expect("every caller gets the cert");
        assert!(cert_has_key(&bundle.cert_pem, &key));
    }
    assert_eq!(mock.count("newOrder"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("finalize/"), 1, "calls: {:?}", mock.calls());
    assert_eq!(dns.count("publish"), 1);
    assert_eq!(dns.count("delete"), 1);
}

/// A different key for the same subdomain does not run alongside the
/// in-flight issuance: it waits, then issues its own cert.
#[tokio::test]
async fn other_key_waits_for_in_flight_issuance() {
    init_logs();
    let mock = spawn(
        vec![1, 2],
        vec![
            (1, Authz::new("pending", "pending")),
            (2, Authz::new("pending", "pending")),
        ],
    )
    .await;
    let dns = GatedDns::new();
    let tracked = detached(&mock, dns.clone());
    let key_a = rcgen::KeyPair::generate().unwrap();
    let key_b = rcgen::KeyPair::generate().unwrap();

    let a = start(&tracked, device_csr(&key_a));
    dns.wait_entered().await;
    let b = start(&tracked, device_csr(&key_b));
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert_eq!(
        mock.count("newOrder"),
        1,
        "second issuance started while the first was in flight: {:?}",
        mock.calls()
    );

    dns.release();
    let a = a.await.unwrap().expect("first key's cert");
    let b = b.await.unwrap().expect("second key's cert");
    assert!(cert_has_key(&a.cert_pem, &key_a));
    assert!(cert_has_key(&b.cert_pem, &key_b));
    assert_eq!(mock.count("newOrder"), 2, "calls: {:?}", mock.calls());
}

/// Raw `RealAcmeClient`: dropping the issuance future after the TXT record
/// is published still deletes it.
#[tokio::test]
async fn cancelled_issuance_deletes_txt_record() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    let acme = Arc::new(client(&mock, dns.clone()));

    let task = {
        let acme = acme.clone();
        tokio::spawn(async move { acme.issue_certificate("sub", None).await.is_ok() })
    };
    dns.wait_entered().await;
    task.abort();
    let _ = task.await;

    eventually("TXT record deleted after cancellation", || {
        dns.count("delete") == 1
    })
    .await;
    assert_eq!(dns.count("publish"), 1);
}

/// A failed validation deletes the TXT record and is not cached: the next
/// attempt starts a fresh issuance.
#[tokio::test]
async fn failed_issuance_deletes_txt_record_and_is_not_cached() {
    init_logs();
    let mock = pending_mock().await;
    mock.inner.lock().unwrap().chall_fails = true;
    let dns = GatedDns::new();
    dns.release();
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();

    tracked
        .issue_certificate("sub", Some(&device_csr(&key)))
        .await
        .expect_err("validation failure fails issuance");
    assert_eq!(dns.count("publish"), 1);
    assert_eq!(dns.count("delete"), 1);

    mock.inner.lock().unwrap().chall_fails = false;
    let bundle = tracked
        .issue_certificate("sub", Some(&device_csr(&key)))
        .await
        .expect("a retry after a failure issues afresh");
    assert!(cert_has_key(&bundle.cert_pem, &key));
    assert_eq!(mock.count("newOrder"), 2, "calls: {:?}", mock.calls());
    assert_eq!(dns.count("delete"), 2);
}

/// Issuance that never finishes is abandoned at the timeout: the caller
/// gets an error, the TXT record is deleted and the entry is dropped.
#[tokio::test]
async fn timed_out_issuance_is_abandoned_and_cleans_up() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    let tracked = Arc::new(
        DetachedAcmeClient::new(Arc::new(client(&mock, dns.clone())))
            .with_timeout(Duration::from_millis(300)),
    );
    let key = rcgen::KeyPair::generate().unwrap();

    let result = tracked
        .issue_certificate("timeout-sub", Some(&device_csr(&key)))
        .await;
    assert!(result.is_err(), "timed-out issuance must fail");
    eventually("TXT record deleted after timeout", || {
        dns.count("delete") == 1
    })
    .await;
    assert_eq!(tracked.tracked_count(), 0);
    wait_for_warn("timeout-sub", "timed out").await;
}

/// Finished entries are dropped once the retention window passes.
#[tokio::test]
async fn finished_entries_are_cleaned_up() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    dns.release();
    let tracked = Arc::new(
        DetachedAcmeClient::new(Arc::new(client(&mock, dns.clone())))
            .with_retention(Duration::from_millis(200)),
    );
    let key = rcgen::KeyPair::generate().unwrap();
    tracked
        .issue_certificate("sub", Some(&device_csr(&key)))
        .await
        .expect("cert");
    assert_eq!(tracked.tracked_count(), 1, "result held for retries");
    eventually("finished entry dropped", || tracked.tracked_count() == 0).await;
}

/// Dropping the raw issuance future logs a WARN naming the subdomain.
#[tokio::test]
async fn cancelled_issuance_logs_warn_with_subdomain() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    let acme = Arc::new(client(&mock, dns.clone()));

    let task = {
        let acme = acme.clone();
        tokio::spawn(async move { acme.issue_certificate("cancel-sub", None).await.is_ok() })
    };
    // Cancel only once issuance is parked in the propagation wait.
    dns.wait_entered().await;
    task.abort();
    assert!(task.await.unwrap_err().is_cancelled());
    wait_for_warn("cancel-sub", "cancelled").await;
    eventually("TXT record deleted", || dns.count("delete") == 1).await;
}

/// Issue #885: relay shutdown during an in-flight issuance cancels it and
/// waits for the challenge TXT record to be deleted before returning. The
/// delete is slow, so a delete that is only spawned (not awaited) has not
/// run when `shutdown` returns.
#[tokio::test]
async fn shutdown_during_issuance_awaits_txt_cleanup() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    *dns.delete_delay.lock().unwrap() = Duration::from_millis(300);
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();

    let caller = start(&tracked, device_csr(&key));
    dns.wait_entered().await;

    let started = tokio::time::Instant::now();
    let clean = tracked.shutdown(Duration::from_secs(5)).await;
    assert!(clean, "cleanup finished within the bound");
    assert_eq!(
        dns.count("delete"),
        1,
        "TXT record deleted before shutdown returned"
    );
    assert!(started.elapsed() < Duration::from_secs(5));
    assert_eq!(dns.count("publish"), 1);
    assert_eq!(mock.count("cert/"), 0, "issuance was cancelled");

    let result = caller.await.unwrap();
    assert!(result.is_err(), "waiting caller gets an error: {result:?}");
    assert_eq!(tracked.tracked_count(), 0);
    wait_for_warn("sub", "shutdown").await;
}

/// A finished issuance held for retries does not keep shutdown waiting for
/// the retention window.
#[tokio::test]
async fn shutdown_does_not_wait_out_result_retention() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    dns.release();
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();
    tracked
        .issue_certificate("sub", Some(&device_csr(&key)))
        .await
        .expect("cert");
    assert_eq!(tracked.tracked_count(), 1, "result held for retries");

    let clean = tokio::time::timeout(
        Duration::from_secs(2),
        tracked.shutdown(Duration::from_secs(5)),
    )
    .await
    .expect("shutdown does not wait for the retention window");
    assert!(clean);
    assert_eq!(tracked.tracked_count(), 0, "held result's task ended");
    assert_eq!(dns.count("delete"), 1);
}

/// A TXT delete that never returns does not hold shutdown past its bound,
/// and shutdown reports that cleanup did not finish.
#[tokio::test]
async fn shutdown_cleanup_wait_is_bounded() {
    init_logs();
    let mock = pending_mock().await;
    let dns = GatedDns::new();
    dns.delete_hangs.store(true, Ordering::SeqCst);
    let tracked = detached(&mock, dns.clone());
    let key = rcgen::KeyPair::generate().unwrap();

    let _caller = start(&tracked, device_csr(&key));
    dns.wait_entered().await;

    let clean = tokio::time::timeout(
        Duration::from_secs(3),
        tracked.shutdown(Duration::from_millis(300)),
    )
    .await
    .expect("shutdown returns once its bound passes");
    assert!(!clean, "a hung delete is reported as unfinished cleanup");
}

#[derive(Clone, Default)]
struct Buf(Arc<Mutex<Vec<u8>>>);

impl Write for Buf {
    fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
        self.0.lock().unwrap().extend_from_slice(b);
        Ok(b.len())
    }
    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

/// Log output of the whole test binary.
///
/// One process-wide subscriber, installed before any test logs. A per-test
/// `set_default` subscriber is not reliable here: tracing caches each
/// callsite's interest globally, and a callsite first hit by another test's
/// thread (no subscriber there) can be cached as "never", silently dropping
/// it for the capturing test too. That was the flake in the relay deploy
/// run (#829 follow-up): the captured logs stopped at the one callsite the
/// capturing test happened to register first.
static LOGS: OnceLock<Buf> = OnceLock::new();

fn init_logs() -> &'static Buf {
    LOGS.get_or_init(|| {
        let buf = Buf::default();
        let writer = buf.clone();
        let subscriber = tracing_subscriber::fmt()
            .with_writer(move || writer.clone())
            .with_ansi(false)
            .with_max_level(tracing::Level::DEBUG)
            .finish();
        tracing::subscriber::set_global_default(subscriber).expect("one global subscriber");
        buf
    })
}

/// Wait (bounded) for a WARN line naming `subdomain` and containing
/// `needle`. Tests use distinct subdomains, so lines from concurrently
/// running tests do not match.
async fn wait_for_warn(subdomain: &str, needle: &str) {
    let logs = init_logs();
    let subdomain_field = format!("subdomain={subdomain}");
    let matches = || {
        String::from_utf8_lossy(&logs.0.lock().unwrap())
            .lines()
            .any(|l| l.contains("WARN") && l.contains(needle) && l.contains(&subdomain_field))
    };
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    while !matches() {
        if tokio::time::Instant::now() >= deadline {
            let all = String::from_utf8_lossy(&logs.0.lock().unwrap()).into_owned();
            panic!("no WARN with {needle:?} and {subdomain_field}; logs:\n{all}");
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
}
