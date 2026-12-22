//! [`DetachedAcmeClient`]: certificate issuance owned by the relay, not by
//! the request that asked for it (#829).
//!
//! axum drops a handler's future when the client closes the request. When
//! `/register` ran issuance inline, a client that gave up during the DNS
//! propagation wait cancelled issuance silently at an `.await`. This wrapper
//! runs each issuance in a spawned task and lets callers wait on its result:
//!
//! - A caller that goes away no longer cancels issuance; it completes in the
//!   background.
//! - At most one issuance per subdomain is in flight. A caller for the same
//!   subdomain and the same key (the CSR's public key, so a re-signed CSR
//!   from a retry matches) joins it. A caller with a different key waits for
//!   it to finish, then starts its own.
//! - A successful result is held for a retention window, so a retry after
//!   the client dropped gets the cert instead of a new order. Failures are
//!   not held: the next attempt starts afresh.
//! - Issuance is bounded by a timeout; on timeout it is abandoned with a
//!   WARN naming the subdomain. The inner client's TXT guard removes the
//!   challenge record when its future is dropped.
//! - Issuance tasks are tracked. [`AcmeClient::shutdown`] cancels them and
//!   waits, bounded, for them and for the inner client's TXT cleanup, so a
//!   relay shutdown does not leave a challenge record behind (#885).

use super::{AcmeClient, AcmeError, CertificateBundle};
use async_trait::async_trait;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;
use tracing::{info, warn};

/// Upper bound on one issuance. Generous against the DNS propagation wait
/// (60 s by default), authz polling and up to four orders (#842).
pub const DEFAULT_ISSUANCE_TIMEOUT: Duration = Duration::from_secs(10 * 60);

/// How long a successful result is held for a retry to collect.
pub const DEFAULT_RESULT_RETENTION: Duration = Duration::from_secs(15 * 60);

type Outcome = Result<CertificateBundle, AcmeError>;
type Entries = Arc<Mutex<HashMap<String, Entry>>>;

struct Entry {
    id: u64,
    key: Vec<u8>,
    rx: watch::Receiver<Option<Outcome>>,
}

/// [`AcmeClient`] wrapper that runs issuance in relay-owned tasks. See the
/// module docs.
pub struct DetachedAcmeClient {
    inner: Arc<dyn AcmeClient>,
    entries: Entries,
    next_id: AtomicU64,
    timeout: Duration,
    retention: Duration,
    tasks: TaskTracker,
    cancel: CancellationToken,
}

enum Action {
    Join(watch::Receiver<Option<Outcome>>),
    WaitThenRetry(watch::Receiver<Option<Outcome>>),
}

impl DetachedAcmeClient {
    pub fn new(inner: Arc<dyn AcmeClient>) -> Self {
        Self {
            inner,
            entries: Arc::new(Mutex::new(HashMap::new())),
            next_id: AtomicU64::new(1),
            timeout: DEFAULT_ISSUANCE_TIMEOUT,
            retention: DEFAULT_RESULT_RETENTION,
            tasks: TaskTracker::new(),
            cancel: CancellationToken::new(),
        }
    }

    /// Abandon an issuance that has not finished after `timeout`.
    pub fn with_timeout(mut self, timeout: Duration) -> Self {
        self.timeout = timeout;
        self
    }

    /// Hold a successful result for `retention` after it completes.
    pub fn with_retention(mut self, retention: Duration) -> Self {
        self.retention = retention;
        self
    }

    /// Number of subdomains with an in-flight or held issuance.
    pub fn tracked_count(&self) -> usize {
        self.entries.lock().unwrap().len()
    }

    /// Join, wait on, or start the issuance for `subdomain`. Runs under the
    /// map lock, so the check and the insert are atomic.
    fn next_action(&self, subdomain: &str, key: &[u8], csr_der: Option<&[u8]>) -> Action {
        let mut entries = self.entries.lock().unwrap();
        if let Some(entry) = entries.get(subdomain) {
            if entry.key == key {
                return Action::Join(entry.rx.clone());
            }
            if entry.rx.borrow().is_none() {
                return Action::WaitThenRetry(entry.rx.clone());
            }
            // A finished result for another key: superseded.
        }
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = watch::channel(None);
        entries.insert(
            subdomain.to_string(),
            Entry {
                id,
                key: key.to_vec(),
                rx: rx.clone(),
            },
        );
        drop(entries);
        self.spawn_issuance(id, subdomain.to_string(), csr_der.map(<[u8]>::to_vec), tx);
        Action::Join(rx)
    }

    fn spawn_issuance(
        &self,
        id: u64,
        subdomain: String,
        csr_der: Option<Vec<u8>>,
        tx: watch::Sender<Option<Outcome>>,
    ) {
        let inner = self.inner.clone();
        let timeout = self.timeout;
        let retention = self.retention;
        let mut guard = EntryGuard {
            entries: self.entries.clone(),
            subdomain,
            id,
            finished: false,
        };
        let cancel = self.cancel.clone();
        self.tasks.spawn(async move {
            let subdomain = guard.subdomain.clone();
            let issuance = tokio::time::timeout(
                timeout,
                inner.issue_certificate(&subdomain, csr_der.as_deref()),
            );
            let outcome = tokio::select! {
                biased;
                _ = cancel.cancelled() => {
                    // Dropping `issuance` here schedules the inner client's
                    // TXT delete, which shutdown then waits on. Dropping `tx`
                    // tells waiters the issuance was abandoned.
                    guard.finish();
                    warn!(
                        subdomain = %subdomain,
                        "Certificate issuance cancelled by relay shutdown"
                    );
                    return;
                }
                result = issuance => match result {
                    Ok(outcome) => outcome,
                    Err(_) => {
                        warn!(
                            subdomain = %subdomain,
                            timeout_secs = timeout.as_secs(),
                            "Certificate issuance timed out; abandoned"
                        );
                        Err(AcmeError::Http(format!(
                            "certificate issuance timed out after {}s",
                            timeout.as_secs()
                        )))
                    }
                },
            };
            guard.finish();
            let ok = outcome.is_ok();
            let _ = tx.send(Some(outcome));
            if ok {
                // Hold the cert for a retry; the guard drops the entry after.
                // Shutdown ends the hold early.
                tokio::select! {
                    _ = tokio::time::sleep(retention) => {}
                    _ = cancel.cancelled() => {}
                }
            }
        });
    }
}

/// Removes the subdomain's entry when the issuance task ends, and logs a
/// WARN if the task was dropped (e.g. relay shutdown) before finishing.
struct EntryGuard {
    entries: Entries,
    subdomain: String,
    id: u64,
    finished: bool,
}

impl EntryGuard {
    fn finish(&mut self) {
        self.finished = true;
    }
}

impl Drop for EntryGuard {
    fn drop(&mut self) {
        if !self.finished {
            warn!(
                subdomain = %self.subdomain,
                "Certificate issuance task dropped before finishing; abandoned"
            );
        }
        if let Ok(mut entries) = self.entries.lock() {
            if entries.get(&self.subdomain).map(|e| e.id) == Some(self.id) {
                entries.remove(&self.subdomain);
            }
        }
    }
}

/// Logs when the waiting caller goes away before the result is ready.
struct WaiterGuard<'a> {
    subdomain: &'a str,
    done: bool,
}

impl Drop for WaiterGuard<'_> {
    fn drop(&mut self) {
        if !self.done {
            info!(
                subdomain = %self.subdomain,
                "Caller went away during certificate issuance; issuance continues in the background"
            );
        }
    }
}

async fn wait(subdomain: &str, mut rx: watch::Receiver<Option<Outcome>>) -> Outcome {
    let mut guard = WaiterGuard {
        subdomain,
        done: false,
    };
    let outcome = match rx.wait_for(Option::is_some).await {
        Ok(v) => v.clone().expect("checked is_some"),
        Err(_) => Err(AcmeError::Http(
            "certificate issuance was abandoned".to_string(),
        )),
    };
    guard.done = true;
    outcome
}

/// What makes two issuance requests the same: the CSR's public key (a
/// retry re-signs the CSR, so its bytes differ), or nothing for a
/// relay-generated key.
fn issuance_key(csr_der: Option<&[u8]>) -> Vec<u8> {
    match csr_der {
        None => Vec::new(),
        Some(csr) => match crate::device_ca::extract_public_key_from_csr_der(csr) {
            Ok(spki) => spki,
            // Unparseable: only an identical CSR matches.
            Err(_) => Sha256::digest(csr).to_vec(),
        },
    }
}

#[async_trait]
impl AcmeClient for DetachedAcmeClient {
    async fn issue_certificate(
        &self,
        subdomain: &str,
        csr_der: Option<&[u8]>,
    ) -> Result<CertificateBundle, AcmeError> {
        let key = issuance_key(csr_der);
        loop {
            match self.next_action(subdomain, &key, csr_der) {
                Action::Join(rx) => return wait(subdomain, rx).await,
                Action::WaitThenRetry(rx) => {
                    info!(
                        subdomain = %subdomain,
                        "Certificate issuance for another key in flight; waiting for it"
                    );
                    let _ = wait(subdomain, rx).await;
                }
            }
        }
    }

    /// Cancels in-flight issuances, ends held results, and waits, at most
    /// `timeout` in total, for the tasks to end and for the inner client's
    /// TXT cleanup.
    async fn shutdown(&self, timeout: Duration) -> bool {
        let deadline = tokio::time::Instant::now() + timeout;
        self.cancel.cancel();
        self.tasks.close();
        let tasks_done = tokio::time::timeout_at(deadline, self.tasks.wait())
            .await
            .is_ok();
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        let inner_done = self.inner.shutdown(remaining).await;
        let clean = tasks_done && inner_done;
        if clean {
            info!("ACME issuance cleanup finished");
        } else {
            warn!(
                timeout_ms = timeout.as_millis() as u64,
                "ACME issuance cleanup did not finish before shutdown; a challenge TXT record may remain until the next issuance's stale cleanup removes it"
            );
        }
        clean
    }
}
