//! Client TCP passthrough to device mux streams.
//!
//! When an MCP client connects to `{subdomain}.rousecontext.com`, the relay:
//! 1. Buffers the TLS ClientHello (already read by the SNI router)
//! 2. Looks up the device's mux connection
//! 3. If offline, sends FCM wake and waits for the device to connect
//! 4. Opens a mux stream (OPEN frame with SNI hostname)
//! 5. Forwards the buffered ClientHello as a DATA frame
//! 6. Splices bidirectional data between the client TCP socket and the mux stream
//! 7. On disconnect from either side, sends CLOSE and tears down
//!
//! The relay NEVER terminates TLS. It forwards opaque ciphertext.

use crate::fcm::{self, FcmClient};
use crate::firestore::FirestoreClient;
use crate::mux::frame::{Frame, FrameType};
use crate::mux::lifecycle::{MuxHandle, StreamHandle, StreamReceiver};
use crate::push;
use crate::rate_limit::{FcmWakeThrottle, WrongSecretThrottle};
use crate::state::RelayState;
use crate::unifiedpush::UnifiedPushClient;
use dashmap::DashMap;
use std::net::IpAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, oneshot, Notify};
use tracing::{debug, info, warn};

/// Errors that can occur during passthrough.
#[derive(Debug)]
pub enum PassthroughError {
    /// Device has no mux connection and FCM wakeup timed out.
    WakeupTimeout,
    /// Device has no mux connection and no FCM token (not registered).
    DeviceNotFound,
    /// Max streams exceeded on the device's mux connection.
    StreamRefused,
    /// Failed to send FCM wake notification.
    FcmFailed(String),
    /// Firestore lookup failed.
    FirestoreFailed(String),
    /// Internal channel error.
    ChannelClosed,
    /// Secret prefix does not match the device record.
    InvalidSecret,
    /// Client IP is blocked on this subdomain after repeated invalid secrets
    /// (#811). Closed exactly like `InvalidSecret`; the secret is not checked.
    SecretThrottled,
    /// Device is offline and its recent wakes all failed, so it is not woken
    /// again until the cooldown ends (#774). Closed at once, no push sent.
    WakeCooldown,
    /// I/O error on the client socket.
    Io(std::io::Error),
}

impl std::fmt::Display for PassthroughError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            PassthroughError::WakeupTimeout => write!(f, "device wakeup timed out"),
            PassthroughError::DeviceNotFound => write!(f, "device not found"),
            PassthroughError::InvalidSecret => write!(f, "invalid secret prefix"),
            PassthroughError::SecretThrottled => {
                write!(f, "client throttled after invalid secrets")
            }
            PassthroughError::StreamRefused => write!(f, "max streams exceeded"),
            PassthroughError::WakeCooldown => write!(f, "device wake cooling down"),
            PassthroughError::FcmFailed(e) => write!(f, "FCM send failed: {e}"),
            PassthroughError::FirestoreFailed(e) => write!(f, "Firestore failed: {e}"),
            PassthroughError::ChannelClosed => write!(f, "mux channel closed"),
            PassthroughError::Io(e) => write!(f, "I/O error: {e}"),
        }
    }
}

/// A request to open a stream on a mux session.
/// The session owner processes these and sends back the result.
pub struct OpenStreamRequest {
    pub reply: oneshot::Sender<Option<(MuxHandle, StreamHandle)>>,
}

/// Why [`SessionRegistry::emit_frame`] could not enqueue a frame on a session
/// that exists.
///
/// This was `Result<bool, ()>`. A unit error says only "something went wrong",
/// which here is actively misleading: `Ok(false)` and `Err` are BOTH "the frame
/// was not sent", and nothing in the type distinguishes the routine case (no
/// device is registered on this subdomain) from the racy one (a session is
/// registered but its writer has already gone away). That is the same confusion
/// `TunnelError` exists to prevent on the device side, and callers act on the
/// difference -- 404 versus 409.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum EmitFrameError {
    /// A session is registered for the subdomain, but its outbound frame
    /// channel is closed -- the session is being torn down concurrently.
    #[error("session outbound channel closed")]
    ChannelClosed,
}

/// Entry in the session registry for a device.
/// Contains a channel sender for requesting stream opens from the session owner.
pub struct SessionEntry {
    /// Identifies this registration, so a session's cleanup removes only its
    /// own entry and not one a reconnect has since put in its place (#809).
    pub session_id: u64,
    pub open_stream_tx: mpsc::Sender<OpenStreamRequest>,
    /// Signals the ws mux task to abort immediately without sending a close
    /// frame. Used by the test-mode admin endpoint `POST /test/kill-ws` to
    /// simulate a relay-side network drop (see issue #249). In production the
    /// sender is never fired; the channel sits idle.
    pub kill_tx: mpsc::Sender<()>,
    /// Clone of the mux session's outbound frame channel. The write loop
    /// forwards each frame to the device's WebSocket. Used by test-mode admin
    /// endpoints (`POST /test/emit-stream-error`, `POST /test/open-stream`) to
    /// inject synthetic frames onto an already-registered session without
    /// going through the passthrough/SNI path. See issue #266 for the batch-C
    /// scenario that forced this hook (Conscrypt's SNI suppression under
    /// Robolectric blocked driving a real AI-client handshake). In production
    /// this sender is used exclusively by the session's own write loop.
    pub frame_tx: mpsc::Sender<Frame>,
}

/// Registry of active mux sessions, keyed by subdomain.
///
/// This is the bridge between the passthrough code (which needs to open streams)
/// and the mux lifecycle code (which owns the sessions). Both sides access it
/// through `Arc<SessionRegistry>`.
///
/// The registry does not own the `MuxSession` directly -- it communicates with
/// the session owner task via channels. This avoids holding mutex guards across
/// await points.
pub struct SessionRegistry {
    sessions: DashMap<String, SessionEntry>,
    /// Per-subdomain notifier fired when `insert` registers a new session.
    /// Enables deterministic "wait for session registered" semantics in
    /// tests without sleeping: `wait_until_registered` grabs (or creates)
    /// the `Notify` for a subdomain and awaits `notified()`. See issue #377
    /// for the flake this replaced (a hardcoded 500ms sleep in the tunnel
    /// integration tests was racing with `insert` under CI load).
    registration_signals: DashMap<String, Arc<Notify>>,
    /// Source of [`SessionEntry::session_id`].
    next_session_id: AtomicU64,
}

impl SessionRegistry {
    pub fn new() -> Self {
        Self {
            sessions: DashMap::new(),
            registration_signals: DashMap::new(),
            next_session_id: AtomicU64::new(0),
        }
    }

    /// Register a mux session for a subdomain, replacing any existing one.
    /// Returns the session id to pass to [`Self::remove`].
    pub fn insert(
        &self,
        subdomain: &str,
        open_stream_tx: mpsc::Sender<OpenStreamRequest>,
        kill_tx: mpsc::Sender<()>,
        frame_tx: mpsc::Sender<Frame>,
    ) -> u64 {
        let session_id = self.next_session_id.fetch_add(1, Ordering::Relaxed);
        self.sessions.insert(
            subdomain.to_string(),
            SessionEntry {
                session_id,
                open_stream_tx,
                kill_tx,
                frame_tx,
            },
        );
        // Wake any `wait_until_registered` awaiters for this subdomain.
        if let Some(notify) = self.registration_signals.get(subdomain) {
            notify.notify_waiters();
        }
        session_id
    }

    /// Return whether a mux session is currently registered for `subdomain`.
    pub fn contains(&self, subdomain: &str) -> bool {
        self.sessions.contains_key(subdomain)
    }

    /// Wait until a mux session is registered for `subdomain`, or `timeout`
    /// elapses. Returns `true` if a session is (or becomes) registered,
    /// `false` on timeout.
    ///
    /// Used by the test-mode admin `/test/wait-session-registered` endpoint to
    /// replace the 500ms sleep that used to guard the relay-side insertion
    /// race in integration tests. The approach mirrors the `CompletableDeferred`
    /// pattern from issue #341: a `Notify` primed once per subdomain lets
    /// `insert` wake awaiters directly instead of forcing them to poll.
    pub async fn wait_until_registered(&self, subdomain: &str, timeout: Duration) -> bool {
        // Grab (or create) the `Notify` for this subdomain BEFORE the fast
        // path check so that a concurrent `insert` racing between our check
        // and the `notified()` subscription is caught by `enable()` below.
        let notify = self
            .registration_signals
            .entry(subdomain.to_string())
            .or_insert_with(|| Arc::new(Notify::new()))
            .clone();
        // Per tokio docs, `notified()` only starts listening when polled.
        // `enable()` arms the future eagerly so any `notify_waiters` that
        // fires after this line will wake it, closing the classic
        // "notify between check and await" gap.
        let notified = notify.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if self.sessions.contains_key(subdomain) {
            return true;
        }
        tokio::time::timeout(timeout, notified).await.is_ok()
    }

    /// Send a frame directly to the device's mux WebSocket. Test-only hook
    /// used by `POST /test/emit-stream-error` and `POST /test/open-stream` to
    /// inject synthetic frames (ERROR for an existing stream, OPEN for a new
    /// one) onto a registered session. Returns `Ok(true)` if the frame was
    /// enqueued, `Ok(false)` if no session is registered for the subdomain,
    /// and [`EmitFrameError::ChannelClosed`] if the session exists but its
    /// outbound channel was already closed (a racing teardown). See issue #266.
    pub async fn emit_frame(&self, subdomain: &str, frame: Frame) -> Result<bool, EmitFrameError> {
        let frame_tx = match self.sessions.get(subdomain) {
            Some(entry) => entry.frame_tx.clone(),
            None => return Ok(false),
        };
        // Drop the DashMap ref before the await to avoid holding it across
        // suspension, matching the pattern in `try_open_stream`.
        frame_tx
            .send(frame)
            .await
            .map(|_| true)
            .map_err(|_| EmitFrameError::ChannelClosed)
    }

    /// Signal the mux session for `subdomain` to abort without sending a close
    /// frame. Returns `true` if a session existed and was signaled. Test-only.
    pub fn kill(&self, subdomain: &str) -> bool {
        match self.sessions.get(subdomain) {
            Some(entry) => {
                // `try_send` is used because `kill_tx` has capacity 1 and the
                // ws task drains it immediately on receipt. If it's already
                // full, the kill is already pending.
                let _ = entry.kill_tx.try_send(());
                true
            }
            None => false,
        }
    }

    /// Remove the mux session registered as `session_id`. A no-op if a newer
    /// session has since replaced it for the same subdomain.
    pub fn remove(&self, subdomain: &str, session_id: u64) {
        self.sessions
            .remove_if(subdomain, |_, entry| entry.session_id == session_id);
    }

    /// Try to open a stream on the device's mux session.
    /// Returns `None` if no session exists or max streams reached.
    pub async fn try_open_stream(&self, subdomain: &str) -> Option<(MuxHandle, StreamHandle)> {
        let entry = self.sessions.get(subdomain)?;
        let (reply_tx, reply_rx) = oneshot::channel();
        let req = OpenStreamRequest { reply: reply_tx };
        entry.open_stream_tx.send(req).await.ok()?;
        // Don't hold the DashMap ref across the await
        drop(entry);
        reply_rx.await.ok()?
    }
}

impl Default for SessionRegistry {
    fn default() -> Self {
        Self::new()
    }
}

/// Context for a passthrough operation, holding all the dependencies.
pub struct PassthroughContext {
    pub relay_state: Arc<RelayState>,
    pub session_registry: Arc<SessionRegistry>,
    pub firestore: Arc<dyn FirestoreClient>,
    pub fcm: Arc<dyn FcmClient>,
    /// UnifiedPush sender for `foss`-flavor devices; the wake is routed to FCM
    /// or UnifiedPush per the device's `push_kind`. See issue #463.
    pub unifiedpush: Arc<dyn UnifiedPushClient>,
    pub relay_hostname: String,
    pub fcm_wakeup_timeout: Duration,
    pub fcm_wake_throttle: Arc<FcmWakeThrottle>,
}

/// Result of resolving a mux handle for a device, potentially after FCM wakeup.
pub struct ResolvedStream {
    pub handle: MuxHandle,
    pub stream_id: u32,
    /// Dropping this frees the stream's slot on the device's session (#795).
    pub stream_rx: StreamReceiver,
}

/// [`resolve_device_stream`] behind the per-(client IP, subdomain)
/// wrong-secret throttle (#811).
///
/// A guess slot is reserved synchronously before the secret lookup and
/// settled right after it, before any stream open or wake, so concurrent
/// connections cannot exceed the budget during a slow lookup and a client
/// with the correct secret does not hold a slot through the wake wait. A
/// refused client gets no secret check, Firestore lookup or wake -- whatever
/// secret it presents -- and is closed the same way as an invalid secret.
///
/// An exact match for one of the device's former secrets (`stale_secrets`,
/// covering disable and re-enable/rotation) is closed like any
/// invalid secret but does not count toward the block, so a stale client
/// config retrying from a shared egress IP cannot lock out the working URL.
/// It still holds a slot while being checked, so it cannot widen a burst.
pub async fn resolve_device_stream_for_client(
    ctx: &PassthroughContext,
    throttle: &WrongSecretThrottle,
    client_ip: IpAddr,
    subdomain: &str,
    sni_hostname: &str,
    integration_secret: &str,
) -> Result<ResolvedStream, PassthroughError> {
    let Some(slot) = throttle.try_admit(client_ip, subdomain, integration_secret) else {
        debug!(
            subdomain,
            "Client throttled after invalid secrets (silent reject)"
        );
        return Err(PassthroughError::SecretThrottled);
    };
    // The slot is reserved above and settled here, before any wake. A lookup
    // error or unknown device drops it unsettled: released, nothing counted.
    let check = check_secret(ctx, subdomain, integration_secret).await?;
    match check {
        SecretCheck::Valid => slot.succeeded(),
        // A stale client retrying a replaced URL must not lock out the
        // working URL from the same IP: release the slot, count nothing.
        SecretCheck::Stale => slot.succeeded(),
        SecretCheck::Invalid => slot.failed(),
    }
    check.into_result()?;
    open_or_wake(ctx, subdomain, sni_hostname).await
}

/// Attempt to get a mux handle for the device, waking it via FCM if needed.
///
/// `integration_secret` is the secret extracted from the SNI hostname (first label).
/// It is validated against the device's `valid_secrets` list,
/// falling back to `secret_prefix` for legacy devices. An empty `valid_secrets`
/// list (with no `secret_prefix`) rejects every label. An empty
/// `integration_secret` skips validation (never produced by SNI routing, which
/// rejects bare subdomains).
///
/// Returns a `MuxHandle` and opens a stream, or an error if the device cannot
/// be reached within the timeout.
pub async fn resolve_device_stream(
    ctx: &PassthroughContext,
    subdomain: &str,
    sni_hostname: &str,
    integration_secret: &str,
) -> Result<ResolvedStream, PassthroughError> {
    check_secret(ctx, subdomain, integration_secret)
        .await?
        .into_result()?;
    open_or_wake(ctx, subdomain, sni_hostname).await
}

/// Outcome of checking an SNI secret label against a device.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SecretCheck {
    Valid,
    /// Not valid. Closed like any invalid secret.
    Invalid,
    /// Not valid, but an exact match for one of the device's former secrets
    /// (`stale_secrets` or `retired_secrets`: a stale client config). Closed exactly like
    /// `Invalid`; the only difference is that the throttle does not count it.
    Stale,
}

impl SecretCheck {
    fn into_result(self) -> Result<(), PassthroughError> {
        match self {
            SecretCheck::Valid => Ok(()),
            SecretCheck::Invalid | SecretCheck::Stale => Err(PassthroughError::InvalidSecret),
        }
    }
}

fn classify(secret: &str, valid: &[String], stale: &[String]) -> SecretCheck {
    if valid.iter().any(|s| s == secret) {
        SecretCheck::Valid
    } else if stale.iter().any(|s| s == secret) {
        SecretCheck::Stale
    } else {
        SecretCheck::Invalid
    }
}

/// Firestore reads [`check_secret`] makes on a cache miss before giving up
/// because writes for the same device keep landing during the read (#818).
const SECRET_LOOKUP_ATTEMPTS: usize = 3;

/// Check `integration_secret` against the device's valid secrets (cache
/// first, then Firestore). See [`resolve_device_stream`] for the rules.
/// `Err` only for lookup failures; a mismatch is `Ok(Invalid | Stale)`.
async fn check_secret(
    ctx: &PassthroughContext,
    subdomain: &str,
    integration_secret: &str,
) -> Result<SecretCheck, PassthroughError> {
    if integration_secret.is_empty() {
        return Ok(SecretCheck::Valid);
    }
    // Check the in-memory cache first. Write endpoints populate this on
    // every /register and /rotate-secret, so freshly-pushed secrets are
    // usable on the next connection without waiting for Firestore
    // eventual consistency to catch up.
    if let Some(cached) = ctx.relay_state.get_secrets_cache(subdomain) {
        let check = classify(integration_secret, &cached.valid, &cached.stale);
        match check {
            SecretCheck::Valid => debug!(subdomain, "Secret matched from cache"),
            SecretCheck::Stale => info!(subdomain, "Former secret vs cache (silent reject)"),
            SecretCheck::Invalid => info!(subdomain, "Secret mismatch vs cache (silent reject)"),
        }
        return Ok(check);
    }

    // Cache miss: fall back to Firestore. Populate the cache from the
    // result so subsequent lookups are fast and survive restarts that
    // lost in-memory state.
    for _ in 0..SECRET_LOOKUP_ATTEMPTS {
        let writes_before_read = ctx.relay_state.secrets_cache_writes();
        let device = ctx
            .firestore
            .get_device(subdomain)
            .await
            .map_err(|e| match e {
                crate::firestore::FirestoreError::NotFound(_) => PassthroughError::DeviceNotFound,
                other => PassthroughError::FirestoreFailed(other.to_string()),
            })?;
        let stale: Vec<String> = device.throttle_exempt_secrets();

        let check = match (&device.secret_prefix, device.valid_secrets.is_empty()) {
            (Some(stored_secret), true) => {
                // Legacy secret_prefix for devices that never had a
                // valid_secrets list. Not cached: the cache only models
                // valid_secrets membership.
                classify(
                    integration_secret,
                    std::slice::from_ref(stored_secret),
                    &stale,
                )
            }
            _ => {
                // valid_secrets is authoritative. An empty list (e.g. after
                // the last integration was disabled, #810) means NOTHING is
                // valid -- never "skip validation". Cache it either way so
                // repeat probes do not hit Firestore. A write that landed
                // during the read wins; if the read may predate a write for
                // this device, read again rather than trust it (#818).
                let Some(cached) = ctx.relay_state.seed_secrets_cache(
                    subdomain,
                    device.valid_secrets,
                    stale,
                    writes_before_read,
                ) else {
                    continue;
                };
                classify(integration_secret, &cached.valid, &cached.stale)
            }
        };
        match check {
            SecretCheck::Valid => {}
            SecretCheck::Stale => info!(subdomain, "Former secret (silent reject)"),
            SecretCheck::Invalid => info!(subdomain, "Secret mismatch (silent reject)"),
        }
        return Ok(check);
    }
    Err(PassthroughError::FirestoreFailed(
        "secret lookup kept racing writes for this device".to_string(),
    ))
}

/// Open a stream on the device's mux connection, waking it first if it is
/// offline. Callers must have validated the secret.
async fn open_or_wake(
    ctx: &PassthroughContext,
    subdomain: &str,
    sni_hostname: &str,
) -> Result<ResolvedStream, PassthroughError> {
    // Try to open a stream on an existing mux connection
    if let Some((handle, stream)) = ctx.session_registry.try_open_stream(subdomain).await {
        send_open_frame(&handle, stream.stream_id, sni_hostname).await?;
        return Ok(ResolvedStream {
            handle,
            stream_id: stream.stream_id,
            stream_rx: stream.rx,
        });
    }

    // Device offline. If its recent wakes all failed, do not wake it again
    // yet: close at once, with no push and no wait (#774). A client retrying
    // into this costs the phone nothing.
    if let Some(remaining) = ctx.fcm_wake_throttle.cooldown_remaining(subdomain) {
        debug!(
            subdomain,
            remaining_secs = remaining.as_secs(),
            "Wake cooling down after failed wakes, refusing"
        );
        return Err(PassthroughError::WakeCooldown);
    }

    // Check FCM wake throttle before sending.
    // If throttled, we still wait for the device (FCM was already sent recently).
    // This lets multiple concurrent clients share a single FCM wake.
    let sent_wake = ctx.fcm_wake_throttle.should_wake(subdomain);
    if sent_wake {
        // Look up FCM token and send wake (may already be cached from above,
        // but re-fetch is fine -- Firestore lookups are fast for in-memory/stub).
        let device = ctx
            .firestore
            .get_device(subdomain)
            .await
            .map_err(|e| match e {
                crate::firestore::FirestoreError::NotFound(_) => PassthroughError::DeviceNotFound,
                other => PassthroughError::FirestoreFailed(other.to_string()),
            })?;

        let payload = fcm::wake_payload();
        // Route the wake by the device's push_kind: FCM (google) or UnifiedPush
        // (foss). Throttle/retry behavior is unchanged — this only swaps the
        // transport behind the existing wake gate.
        push::dispatch_push(
            &device,
            ctx.fcm.as_ref(),
            ctx.unifiedpush.as_ref(),
            &payload,
            true,
        )
        .await
        .map_err(|e| PassthroughError::FcmFailed(e.to_string()))?;
    } else {
        debug!(subdomain, "FCM wake throttled, waiting for existing wake");
    }

    // Wait for device to connect
    ctx.relay_state
        .pending_fcm_wakeups
        .fetch_add(1, Ordering::Relaxed);
    let mut rx = ctx.relay_state.subscribe_connect(subdomain);

    let result = tokio::time::timeout(ctx.fcm_wakeup_timeout, rx.recv()).await;

    ctx.relay_state
        .pending_fcm_wakeups
        .fetch_sub(1, Ordering::Relaxed);

    match result {
        Ok(Ok(())) => {
            // Device connected, try to open stream
            if let Some((handle, stream)) = ctx.session_registry.try_open_stream(subdomain).await {
                send_open_frame(&handle, stream.stream_id, sni_hostname).await?;
                Ok(ResolvedStream {
                    handle,
                    stream_id: stream.stream_id,
                    stream_rx: stream.rx,
                })
            } else {
                Err(PassthroughError::StreamRefused)
            }
        }
        _ => {
            // Only the connection that sent the push counts it: clients that
            // waited on the same push are one failed wake, not several.
            if sent_wake {
                if let Some(cooldown) = ctx.fcm_wake_throttle.record_wake_failed(subdomain) {
                    info!(
                        subdomain,
                        cooldown_secs = cooldown.as_secs(),
                        "Repeated wakes failed to bring the device online; cooling down"
                    );
                }
            }
            Err(PassthroughError::WakeupTimeout)
        }
    }
}

async fn send_open_frame(
    handle: &MuxHandle,
    stream_id: u32,
    sni_hostname: &str,
) -> Result<(), PassthroughError> {
    let open_frame = Frame {
        frame_type: FrameType::Open,
        stream_id,
        payload: sni_hostname.as_bytes().to_vec(),
    };
    handle
        .send_frame(open_frame)
        .await
        .map_err(|_| PassthroughError::ChannelClosed)
}

/// Splice bidirectional data between a client TCP socket and a mux stream.
///
/// `client_hello` contains the buffered TLS ClientHello bytes that must be
/// forwarded as the first DATA frame.
///
/// This function runs until either the client disconnects, the device sends
/// CLOSE, or the mux channel closes. When the client side ends it sends the
/// device one CLOSE. `stream_rx` is dropped on every return, which frees the
/// stream's slot on the device's mux session (#795).
pub async fn splice_stream(
    mut client: TcpStream,
    client_hello: &[u8],
    stream_id: u32,
    mux_handle: &MuxHandle,
    stream_rx: impl Into<StreamReceiver>,
) -> Result<(), PassthroughError> {
    let mut stream_rx = stream_rx.into();
    // 1. Forward buffered ClientHello as DATA
    let data_frame = Frame {
        frame_type: FrameType::Data,
        stream_id,
        payload: client_hello.to_vec(),
    };
    mux_handle
        .send_frame(data_frame)
        .await
        .map_err(|_| PassthroughError::ChannelClosed)?;

    info!(stream_id, "Passthrough splice started");

    // 2. Bidirectional splice
    let mut buf = vec![0u8; 16384];
    loop {
        tokio::select! {
            // Client -> Device: read from TCP, send DATA frame
            result = client.read(&mut buf) => {
                match result {
                    Ok(0) => {
                        // Client closed connection
                        debug!(stream_id, "Client disconnected");
                        let close_frame = Frame {
                            frame_type: FrameType::Close,
                            stream_id,
                            payload: Vec::new(),
                        };
                        let _ = mux_handle.send_frame(close_frame).await;
                        return Ok(());
                    }
                    Ok(n) => {
                        let data_frame = Frame {
                            frame_type: FrameType::Data,
                            stream_id,
                            payload: buf[..n].to_vec(),
                        };
                        if mux_handle.send_frame(data_frame).await.is_err() {
                            // Mux channel closed
                            debug!(stream_id, "Mux channel closed during splice");
                            return Err(PassthroughError::ChannelClosed);
                        }
                    }
                    Err(e) => {
                        debug!(stream_id, error = %e, "Client read error");
                        let close_frame = Frame {
                            frame_type: FrameType::Close,
                            stream_id,
                            payload: Vec::new(),
                        };
                        let _ = mux_handle.send_frame(close_frame).await;
                        return Err(PassthroughError::Io(e));
                    }
                }
            }
            // Device -> Client: receive frame from mux, write to TCP
            frame = stream_rx.recv() => {
                match frame {
                    Some(f) if f.frame_type == FrameType::Data => {
                        if let Err(e) = client.write_all(&f.payload).await {
                            debug!(stream_id, error = %e, "Client write error");
                            let close_frame = Frame {
                                frame_type: FrameType::Close,
                                stream_id,
                                payload: Vec::new(),
                            };
                            let _ = mux_handle.send_frame(close_frame).await;
                            return Err(PassthroughError::Io(e));
                        }
                    }
                    Some(f) if f.frame_type == FrameType::Close => {
                        debug!(stream_id, "Device closed stream");
                        let _ = client.shutdown().await;
                        return Ok(());
                    }
                    Some(f) if f.frame_type == FrameType::Error => {
                        warn!(stream_id, "Device sent ERROR for stream");
                        let _ = client.shutdown().await;
                        return Ok(());
                    }
                    Some(_) => {
                        // Unexpected frame type, ignore
                    }
                    None => {
                        // Mux channel closed (device disconnected)
                        debug!(stream_id, "Mux stream channel closed");
                        let _ = client.shutdown().await;
                        return Err(PassthroughError::ChannelClosed);
                    }
                }
            }
        }
    }
}
