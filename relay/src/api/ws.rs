//! GET /ws -- Mux WebSocket upgrade for device connections.
//!
//! Devices connect here after FCM wakeup to establish a mux session.
//! The connection flow:
//! 1. mTLS verifies the device's client certificate
//! 2. Subdomain is extracted from the client cert's CN/SAN
//! 3. HTTP connection is upgraded to WebSocket
//! 4. A MuxSession is created and registered in the SessionRegistry
//! 5. Read and write loops run until disconnect
//! 6. On disconnect: session is unregistered, streams cleaned up

use axum::extract::ws::{Message, WebSocket};
use axum::extract::{State, WebSocketUpgrade};
use axum::response::{IntoResponse, Response};
use futures_util::sink::SinkExt;
use futures_util::stream::StreamExt;
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use tokio::sync::mpsc;
use tracing::{debug, error, info, warn};

use crate::api::{ApiError, AppState};
use crate::mux::frame::Frame;
use crate::mux::lifecycle::MuxSession;
use crate::passthrough::{OpenStreamRequest, SessionRegistry};

/// A `/ws` session records `last_seen` only when the stored record's last
/// activity is at least this old, so a busy or reconnecting device writes to
/// Firestore at most about once a day. The stale-device sweep works in months,
/// so a day of lag is immaterial (#787).
const LAST_SEEN_WRITE_INTERVAL: Duration = Duration::from_secs(24 * 60 * 60);

/// Whether a `/ws` session for `record` should write a fresh `last_seen`.
fn last_seen_write_due(record: &crate::firestore::DeviceRecord, now: SystemTime) -> bool {
    now.duration_since(record.last_active())
        .is_ok_and(|age| age >= LAST_SEEN_WRITE_INTERVAL)
}

/// Axum request extension set by the TLS layer when a valid client cert is present.
#[derive(Debug, Clone)]
pub struct DeviceIdentity {
    pub subdomain: String,
}

/// Collected session parameters passed into `handle_mux_session` to avoid
/// exceeding clippy's argument-count limit.
struct SessionParams {
    subdomain: String,
    max_streams: u32,
    ping_interval: Duration,
    read_timeout: Duration,
    relay_state: Arc<crate::state::RelayState>,
    session_registry: Arc<SessionRegistry>,
    firestore: Arc<dyn crate::firestore::FirestoreClient>,
    firestore_has_record: bool,
    /// Write `last_seen` once the session registers (see
    /// [`LAST_SEEN_WRITE_INTERVAL`]).
    record_last_seen: bool,
    /// Shared throttle; cleared on session registration so a quick
    /// disconnect+reconnect cycle still triggers a fresh FCM wake (#423).
    fcm_wake_throttle: Arc<crate::rate_limit::FcmWakeThrottle>,
}

pub async fn handle_ws(
    State(state): State<Arc<AppState>>,
    device: Option<axum::Extension<DeviceIdentity>>,
    ws: WebSocketUpgrade,
) -> Response {
    let subdomain = match device {
        Some(axum::Extension(identity)) => identity.subdomain,
        None => {
            return ApiError::unauthorized("Valid client certificate required").into_response();
        }
    };

    // mTLS client cert is sufficient authentication -- the cert was issued by
    // our relay CA during registration. Normally the device already has a
    // Firestore record from `/register` -> `/register/certs`. If not:
    //   - In production (`allow_ws_auto_create_device` is false, the default),
    //     refuse the connection. Auto-creating a record from a mTLS cert alone
    //     would let a compromised or revoked cert silently resurrect a
    //     subdomain with empty `firebase_uid` / no `valid_secrets` (#209).
    //   - In the test harness (`allow_ws_auto_create_device` is true), the
    //     record is auto-created below so that `InMemoryFirestore`-backed
    //     fixtures don't need to call `/register` first.
    let record = match state.firestore.get_device(&subdomain).await {
        Ok(record) => Some(record),
        Err(crate::firestore::FirestoreError::NotFound(_)) => {
            if state.config.limits.allow_ws_auto_create_device {
                warn!(
                    subdomain = %subdomain,
                    "Device not in Firestore (mTLS cert valid, will auto-create record on connect)"
                );
                None
            } else {
                warn!(
                    subdomain = %subdomain,
                    "Device not registered in Firestore and auto-create is disabled; rejecting /ws"
                );
                return ApiError::forbidden(
                    "Device not registered. Re-run registration before connecting.",
                )
                .into_response();
            }
        }
        Err(e) => {
            error!(subdomain = %subdomain, error = %e, "Firestore lookup failed");
            return ApiError::internal("Firestore lookup failed").into_response();
        }
    };

    let params = SessionParams {
        subdomain,
        max_streams: state.config.limits.max_streams_per_device,
        ping_interval: Duration::from_secs(state.config.limits.ws_ping_interval_secs),
        read_timeout: Duration::from_secs(state.config.limits.ws_read_timeout_secs),
        relay_state: state.relay_state.clone(),
        session_registry: state.session_registry.clone(),
        firestore: state.firestore.clone(),
        firestore_has_record: record.is_some(),
        record_last_seen: record.is_some_and(|r| last_seen_write_due(&r, SystemTime::now())),
        fcm_wake_throttle: state.fcm_wake_throttle.clone(),
    };

    info!(subdomain = %params.subdomain, "Device WebSocket upgrade accepted");

    ws.on_upgrade(move |socket| handle_mux_session(socket, params))
}

/// Auto-create a placeholder record for an mTLS-authenticated device that has
/// no Firestore record (test-harness only; see `allow_ws_auto_create_device`).
///
/// Create-only: if a record appeared since the upgrade-time lookup, it is left
/// untouched. The device already holds a relay-CA client cert, so its key is
/// treated as bound; the placeholder can never accept an unsigned first key.
pub async fn create_placeholder_record(
    firestore: &dyn crate::firestore::FirestoreClient,
    subdomain: &str,
) {
    let placeholder = crate::firestore::DeviceRecord {
        fcm_token: String::new(),
        firebase_uid: String::new(),
        key_thumbprint: None,
        public_key: String::new(),
        key_binding: crate::firestore::KeyBinding::Bound,
        cert_expires: std::time::SystemTime::now() + std::time::Duration::from_secs(86400 * 90),
        registered_at: std::time::SystemTime::now(),
        last_seen: None,
        last_rotation: None,
        renewal_nudge_sent: None,
        secret_prefix: None,
        push_kind: Default::default(),
        push_endpoint: String::new(),
        valid_secrets: Vec::new(),
        integration_secrets: std::collections::HashMap::new(),
        retired_secrets: std::collections::HashMap::new(),
        stale_secrets: Vec::new(),
    };
    match firestore.create_device(subdomain, &placeholder).await {
        Ok(()) => info!(subdomain = %subdomain, "Auto-created Firestore record from mTLS cert"),
        Err(crate::firestore::FirestoreError::AlreadyExists(_)) => {
            info!(subdomain = %subdomain, "Firestore record already exists; not auto-creating")
        }
        Err(e) => {
            warn!(subdomain = %subdomain, error = %e, "Failed to auto-create Firestore record")
        }
    }
}

async fn handle_mux_session(socket: WebSocket, params: SessionParams) {
    let SessionParams {
        subdomain,
        max_streams,
        ping_interval,
        read_timeout,
        relay_state,
        session_registry,
        firestore,
        firestore_has_record,
        record_last_seen,
        fcm_wake_throttle,
    } = params;

    // If no Firestore record exists (e.g. after relay restart), auto-create one
    // with a placeholder FCM token. The device will send its real token shortly.
    if !firestore_has_record {
        create_placeholder_record(firestore.as_ref(), &subdomain).await;
    }
    let mut session = MuxSession::new(subdomain.clone(), max_streams);
    let frame_rx = match session.take_frame_rx() {
        Some(rx) => rx,
        None => {
            error!(subdomain = %subdomain, "Failed to take frame_rx from MuxSession");
            return;
        }
    };

    // Channel for passthrough code to request new streams
    let (open_stream_tx, mut open_stream_rx) = mpsc::channel::<OpenStreamRequest>(16);

    // Channel for test-mode admin to abort this ws session without sending a
    // close frame. Capacity 1 since one kill is sufficient; extra triggers are
    // coalesced via try_send. In production this sender is never fired.
    //
    // We keep `_kill_tx_keepalive` as a local clone so that the receiver side
    // never sees `None` when the SessionEntry is replaced (e.g. a second
    // connection for the same subdomain evicts the first). Without this, the
    // `kill_rx.recv()` branch in the session select below would fire on
    // entry-replacement and incorrectly abort the surviving session.
    let (kill_tx, mut kill_rx) = mpsc::channel::<()>(1);
    let _kill_tx_keepalive = kill_tx.clone();

    // Register the session so passthrough can find it.
    // Order matters: insert into registry FIRST so try_open_stream() works,
    // THEN signal waiters via register_mux_connection(). Otherwise, FCM
    // waiters wake up but find no session entry and get StreamRefused.
    //
    // `frame_tx` is a clone of the session's outbound channel (same one the
    // write loop consumes from). Exposed on the registry so the test-mode
    // admin endpoints in `test_mode.rs` (`/test/emit-stream-error`,
    // `/test/open-stream`) can inject synthetic frames without a real AI
    // client — see issue #266.
    let registry_frame_tx = session.handle().frame_tx.clone();
    // Both return ids for this registration: cleanup below removes by id, so a
    // reconnect that has since replaced these entries is left alone (#809).
    let registry_id =
        session_registry.insert(&subdomain, open_stream_tx, kill_tx, registry_frame_tx);
    let mux_id = relay_state.register_mux_connection(&subdomain);

    // The wake's job is done: drop the throttle entry so any subsequent
    // disconnect+reconnect cycle (e.g. OOM kill, swipe-away, network blip)
    // inside the cooldown window still triggers a fresh FCM push instead of
    // silently waiting out a non-existent in-flight wake (#423).
    fcm_wake_throttle.clear(&subdomain);

    info!(subdomain = %subdomain, "Mux session registered");

    if record_last_seen {
        let firestore = firestore.clone();
        let subdomain = subdomain.clone();
        tokio::spawn(async move {
            if let Err(e) = firestore
                .set_device_last_seen(&subdomain, SystemTime::now())
                .await
            {
                warn!(subdomain = %subdomain, error = %e, "Failed to record last_seen");
            }
        });
    }

    let (mut ws_sender, mut ws_receiver) = socket.split();

    // Channel for the read loop to dispatch incoming frames
    let (incoming_tx, incoming_rx) = mpsc::channel::<Frame>(256);

    // Spawn WebSocket read task: reads WS messages, decodes frames, sends to incoming_tx.
    // Text messages are used as a control channel (e.g. FCM token registration).
    // A read timeout detects stale connections: if no message (including Pong
    // responses to our periodic Pings) arrives within `read_timeout`, the
    // connection is considered dead.
    let read_subdomain = subdomain.clone();
    let read_firestore = firestore.clone();
    let read_task = tokio::spawn(async move {
        loop {
            match tokio::time::timeout(read_timeout, ws_receiver.next()).await {
                Ok(Some(msg)) => match msg {
                    Ok(Message::Binary(data)) => match Frame::decode(&data) {
                        Ok(frame) => {
                            if incoming_tx.send(frame).await.is_err() {
                                debug!(subdomain = %read_subdomain, "Incoming channel closed");
                                break;
                            }
                        }
                        Err(e) => {
                            warn!(subdomain = %read_subdomain, error = %e, "Bad frame from device");
                        }
                    },
                    Ok(Message::Text(text)) => {
                        handle_control_message(&read_subdomain, &text, &read_firestore).await;
                    }
                    Ok(Message::Close(_)) => {
                        debug!(subdomain = %read_subdomain, "Device sent WS close");
                        break;
                    }
                    Ok(Message::Ping(_) | Message::Pong(_)) => {
                        // axum handles ping/pong automatically; these still reset our timeout
                    }
                    Err(e) => {
                        debug!(subdomain = %read_subdomain, error = %e, "WebSocket read error");
                        break;
                    }
                },
                Ok(None) => {
                    // Stream ended (WebSocket closed)
                    debug!(subdomain = %read_subdomain, "WebSocket stream ended");
                    break;
                }
                Err(_) => {
                    // Timeout: no message received within the deadline
                    info!(
                        subdomain = %read_subdomain,
                        timeout_secs = read_timeout.as_secs(),
                        "No WebSocket activity, closing stale connection"
                    );
                    break;
                }
            }
        }
        drop(incoming_tx);
    });

    // Spawn WebSocket write task: reads from frame_rx, encodes, sends to WS.
    // Also sends periodic Ping frames so the device's Pong responses keep the
    // read task's timeout from firing on idle-but-alive connections.
    let write_subdomain = subdomain.clone();
    let write_task = tokio::spawn(async move {
        let mut frame_rx = frame_rx;
        let mut ping_ticker = tokio::time::interval(ping_interval);
        // The first tick fires immediately; skip it so we don't ping on connect.
        ping_ticker.tick().await;
        loop {
            tokio::select! {
                frame = frame_rx.recv() => {
                    match frame {
                        Some(f) => {
                            let data = f.encode();
                            if let Err(e) = ws_sender.send(Message::Binary(data.into())).await {
                                debug!(subdomain = %write_subdomain, error = %e, "WebSocket write error");
                                break;
                            }
                        }
                        None => {
                            // Session closed, no more frames to send
                            break;
                        }
                    }
                }
                _ = ping_ticker.tick() => {
                    if let Err(e) = ws_sender.send(Message::Ping(vec![].into())).await {
                        debug!(subdomain = %write_subdomain, error = %e, "WebSocket ping error");
                        break;
                    }
                }
            }
        }
    });

    // Run the mux dispatch loop concurrently with open-stream request handling.
    // The read loop processes incoming frames from the device.
    // The open-stream handler processes requests from passthrough code.
    //
    // We use select! to handle both in the same task, which owns the MuxSession
    // without needing a mutex.
    //
    // If `kill_rx` receives an explicit kill message (test-mode admin invoked
    // `POST /test/kill-ws`), abort the read/write tasks so the WebSocket
    // sockets are dropped mid-frame. `_kill_tx_keepalive` above ensures the
    // receiver never observes `None` from a dropped sender, so the only way
    // we enter this branch with `Some(())` is an explicit kill.
    tokio::select! {
        _ = run_session_loop(
            &mut session,
            incoming_rx,
            &mut open_stream_rx,
            &relay_state,
        ) => {}
        kill_signal = kill_rx.recv() => {
            if kill_signal.is_some() {
                warn!(
                    subdomain = %subdomain,
                    "test-mode: killing ws session without close frame"
                );
                read_task.abort();
                write_task.abort();
            }
        }
    }

    // Clean up
    session_registry.remove(&subdomain, registry_id);
    relay_state.remove_mux_connection(&subdomain, mux_id);

    // Wait for read/write tasks to finish (abort() causes them to return Err)
    let _ = read_task.await;
    let _ = write_task.await;

    info!(subdomain = %subdomain, "Mux session ended");
}

/// JSON control message sent by the device over a WebSocket text frame.
#[derive(serde::Deserialize)]
struct ControlMessage {
    #[serde(rename = "type")]
    msg_type: String,
    /// FCM registration token (legacy shape: `msg_type == "fcm_token"`).
    #[serde(default)]
    token: String,
    /// Push transport (generalized shape: `msg_type == "push_endpoint"`),
    /// `"fcm"` or `"unifiedpush"`.
    #[serde(default)]
    kind: String,
    /// Push target value (generalized shape): an FCM token or a UnifiedPush
    /// endpoint URL, per [`Self::kind`].
    #[serde(default)]
    value: String,
}

/// Parse a control message into a `(push_kind, target_value)` update, or `None`
/// if it is not a (well-formed) push update.
///
/// Accepts two shapes:
/// - legacy `{"type":"fcm_token","token":"..."}` → `(Fcm, token)`
/// - generalized `{"type":"push_endpoint","kind":"fcm"|"unifiedpush","value":"..."}`
///   → `(kind, value)`
fn parse_push_update(msg: &ControlMessage) -> Option<(crate::firestore::PushKind, String)> {
    use crate::firestore::PushKind;
    match msg.msg_type.as_str() {
        "fcm_token" => {
            if msg.token.is_empty() {
                None
            } else {
                Some((PushKind::Fcm, msg.token.clone()))
            }
        }
        "push_endpoint" => {
            if msg.value.is_empty() {
                return None;
            }
            let kind = PushKind::from_wire(&msg.kind)?;
            // Validate UnifiedPush endpoint URLs to prevent SSRF — the relay
            // POSTs to this address on every wake/renew, so we must not accept
            // loopback, link-local, RFC1918, or non-https URLs. FCM tokens are
            // opaque strings (not URLs) and are not validated here.
            if kind == PushKind::UnifiedPush {
                crate::unifiedpush::validate_push_endpoint(&msg.value).ok()?;
            }
            Some((kind, msg.value.clone()))
        }
        _ => None,
    }
}

/// The device-record fields a parsed push update writes: `push_kind` and the
/// matching target field, clearing the opposite so routing has a clean
/// discriminator.
fn push_update_fields(
    push_kind: crate::firestore::PushKind,
    value: String,
) -> [crate::firestore::DeviceFieldUpdate; 3] {
    use crate::firestore::{DeviceFieldUpdate, PushKind};
    let (fcm_token, push_endpoint) = match push_kind {
        PushKind::Fcm => (value, String::new()),
        PushKind::UnifiedPush => (String::new(), value),
    };
    [
        DeviceFieldUpdate::PushKind(push_kind),
        DeviceFieldUpdate::FcmToken(fcm_token),
        DeviceFieldUpdate::PushEndpoint(push_endpoint),
    ]
}

/// Handle a text WebSocket message as a control-plane command.
///
/// Supported (both update the device's stored push target in Firestore so the
/// relay can wake it after a restart):
/// - `{"type":"fcm_token","token":"..."}` (legacy, `google` flavor)
/// - `{"type":"push_endpoint","kind":"fcm"|"unifiedpush","value":"..."}`
///   (generalized; carries the push kind + target)
async fn handle_control_message(
    subdomain: &str,
    text: &str,
    firestore: &Arc<dyn crate::firestore::FirestoreClient>,
) {
    let msg: ControlMessage = match serde_json::from_str(text) {
        Ok(m) => m,
        Err(e) => {
            warn!(subdomain = %subdomain, error = %e, "Ignoring unparseable control message");
            return;
        }
    };

    let (push_kind, value) = match parse_push_update(&msg) {
        Some(update) => update,
        None => {
            match msg.msg_type.as_str() {
                "fcm_token" | "push_endpoint" => {
                    warn!(subdomain = %subdomain, msg_type = %msg.msg_type, "Ignoring malformed push update");
                }
                other => {
                    debug!(subdomain = %subdomain, msg_type = %other, "Unknown control message type");
                }
            }
            return;
        }
    };

    // Only the push fields: a read-modify-write of the whole record would
    // revert anything changed concurrently, such as a secret rotate (#943).
    let updates = push_update_fields(push_kind, value);
    match firestore.update_device_fields(subdomain, &updates).await {
        Ok(()) => {
            info!(
                subdomain = %subdomain,
                push_kind = push_kind.as_wire(),
                "Push target updated from device control message"
            );
        }
        Err(crate::firestore::FirestoreError::NotFound(_)) => {
            warn!(subdomain = %subdomain, "No Firestore record to update push target on");
        }
        Err(e) => {
            error!(subdomain = %subdomain, error = %e, "Failed to update push target");
        }
    }
}

/// Run the mux session's main loop. Handles:
/// - Incoming frames from the WebSocket (via incoming_rx)
/// - Open-stream requests from passthrough code (via open_stream_rx)
///
/// The session is owned by this function and not shared, avoiding mutex issues.
async fn run_session_loop(
    session: &mut MuxSession,
    mut incoming_rx: mpsc::Receiver<Frame>,
    open_stream_rx: &mut mpsc::Receiver<OpenStreamRequest>,
    relay_state: &Arc<crate::state::RelayState>,
) {
    info!(subdomain = %session.subdomain, "Mux session loop started");

    loop {
        tokio::select! {
            frame = incoming_rx.recv() => {
                match frame {
                    Some(f) => {
                        session.dispatch_incoming(f, relay_state).await;
                    }
                    None => {
                        // WebSocket closed
                        info!(
                            subdomain = %session.subdomain,
                            active_streams = session.active_stream_count(),
                            "Mux WebSocket closed, cleaning up"
                        );
                        break;
                    }
                }
            }
            // A client splice ended (its StreamReceiver dropped): free the
            // slot and update the count now, not only at the next open (#795).
            _ = session.release_next_ended_stream(relay_state) => {}
            req = open_stream_rx.recv() => {
                match req {
                    Some(open_req) => {
                        let result = session
                            .open_stream_and_report(relay_state)
                            .map(|stream| (session.handle(), stream));
                        // If the requester is gone the stream is dropped
                        // here, which releases its slot again.
                        let _ = open_req.reply.send(result);
                    }
                    None => {
                        // A reconnect replaced this session's registry entry
                        // (#809). Exit; cleanup leaves the new entry alone.
                        info!(subdomain = %session.subdomain, "Mux session replaced by a newer one");
                        break;
                    }
                }
            }
        }
    }

    session.close_all_streams().await;
    relay_state
        .total_sessions_served
        .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::firestore::PushKind;

    fn control(json: &str) -> ControlMessage {
        serde_json::from_str(json).unwrap()
    }

    #[test]
    fn parse_legacy_fcm_token_shape() {
        let msg = control(r#"{"type":"fcm_token","token":"abc"}"#);
        assert_eq!(
            parse_push_update(&msg),
            Some((PushKind::Fcm, "abc".to_string()))
        );
    }

    #[test]
    fn parse_legacy_fcm_token_empty_is_none() {
        let msg = control(r#"{"type":"fcm_token","token":""}"#);
        assert_eq!(parse_push_update(&msg), None);
    }

    #[test]
    fn parse_push_endpoint_fcm() {
        let msg = control(r#"{"type":"push_endpoint","kind":"fcm","value":"tok"}"#);
        assert_eq!(
            parse_push_update(&msg),
            Some((PushKind::Fcm, "tok".to_string()))
        );
    }

    #[test]
    fn parse_push_endpoint_unifiedpush() {
        let msg =
            control(r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://ntfy.sh/x"}"#);
        assert_eq!(
            parse_push_update(&msg),
            Some((PushKind::UnifiedPush, "https://ntfy.sh/x".to_string()))
        );
    }

    #[test]
    fn parse_push_endpoint_bad_kind_is_none() {
        let msg = control(r#"{"type":"push_endpoint","kind":"carrier-pigeon","value":"x"}"#);
        assert_eq!(parse_push_update(&msg), None);
    }

    #[test]
    fn parse_push_endpoint_ssrf_targets_rejected() {
        // Non-https and internal-range endpoints must be rejected — the relay
        // POSTs to device-supplied URLs and must not be weaponised as an SSRF
        // proxy. FCM tokens (kind="fcm") are opaque strings, not URLs, and are
        // not subject to URL validation.
        for bad in &[
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"http://ntfy.sh/x"}"#,
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://169.254.169.254/metadata"}"#,
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://127.0.0.1/x"}"#,
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://10.0.0.1/x"}"#,
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://192.168.1.1/x"}"#,
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://metadata.google.internal/x"}"#,
            r#"{"type":"push_endpoint","kind":"unifiedpush","value":"https://localhost/x"}"#,
        ] {
            let msg = control(bad);
            assert_eq!(
                parse_push_update(&msg),
                None,
                "expected rejection for: {bad}"
            );
        }
    }

    #[test]
    fn parse_push_endpoint_empty_value_is_none() {
        let msg = control(r#"{"type":"push_endpoint","kind":"unifiedpush","value":""}"#);
        assert_eq!(parse_push_update(&msg), None);
    }

    #[test]
    fn parse_unknown_type_is_none() {
        let msg = control(r#"{"type":"something_else"}"#);
        assert_eq!(parse_push_update(&msg), None);
    }

    #[test]
    fn apply_unifiedpush_sets_endpoint_and_clears_fcm_token() {
        let mut record = crate::firestore::DeviceRecord {
            fcm_token: "old-fcm".to_string(),
            firebase_uid: "u".to_string(),
            key_thumbprint: None,
            public_key: String::new(),
            key_binding: crate::firestore::KeyBinding::AwaitingFirstKey,
            cert_expires: std::time::SystemTime::UNIX_EPOCH,
            registered_at: std::time::SystemTime::now(),
            last_seen: None,
            last_rotation: None,
            renewal_nudge_sent: None,
            secret_prefix: None,
            push_kind: PushKind::Fcm,
            push_endpoint: String::new(),
            valid_secrets: Vec::new(),
            integration_secrets: std::collections::HashMap::new(),
            retired_secrets: std::collections::HashMap::new(),
            stale_secrets: Vec::new(),
        };
        for update in push_update_fields(PushKind::UnifiedPush, "https://ntfy.sh/x".to_string()) {
            update.apply(&mut record);
        }
        assert_eq!(record.push_kind, PushKind::UnifiedPush);
        assert_eq!(record.push_endpoint, "https://ntfy.sh/x");
        assert!(record.fcm_token.is_empty());
    }
    use crate::api::{self, AppState};
    use crate::config::RelayConfig;
    use crate::passthrough::SessionRegistry;
    use crate::state::RelayState;
    use axum::http::StatusCode;

    /// Mock Firestore that returns Ok for known subdomains and NotFound for others.
    struct MockFirestore {
        registered: Vec<String>,
    }

    #[async_trait::async_trait]
    impl crate::firestore::FirestoreClient for MockFirestore {
        async fn get_device(
            &self,
            subdomain: &str,
        ) -> Result<crate::firestore::DeviceRecord, crate::firestore::FirestoreError> {
            if self.registered.contains(&subdomain.to_string()) {
                Ok(crate::firestore::DeviceRecord {
                    fcm_token: "tok".to_string(),
                    firebase_uid: "uid".to_string(),
                    key_thumbprint: None,
                    public_key: String::new(),
                    key_binding: crate::firestore::KeyBinding::AwaitingFirstKey,
                    cert_expires: std::time::SystemTime::now(),
                    registered_at: std::time::SystemTime::now(),
                    last_seen: None,
                    last_rotation: None,
                    renewal_nudge_sent: None,
                    secret_prefix: None,
                    push_kind: Default::default(),
                    push_endpoint: String::new(),
                    valid_secrets: Vec::new(),
                    integration_secrets: std::collections::HashMap::new(),
                    retired_secrets: std::collections::HashMap::new(),
                    stale_secrets: Vec::new(),
                })
            } else {
                Err(crate::firestore::FirestoreError::NotFound(
                    subdomain.to_string(),
                ))
            }
        }
        async fn get_device_versioned(
            &self,
            _s: &str,
        ) -> Result<
            (crate::firestore::DeviceRecord, crate::firestore::UpdateTime),
            crate::firestore::FirestoreError,
        > {
            unimplemented!("the /ws handler reads no versioned record")
        }
        async fn find_device_by_uid(
            &self,
            _uid: &str,
        ) -> Result<
            Option<(String, crate::firestore::DeviceRecord)>,
            crate::firestore::FirestoreError,
        > {
            Ok(None)
        }
        async fn find_device_by_thumbprint(
            &self,
            _thumbprint: &str,
        ) -> Result<
            Option<(String, crate::firestore::DeviceRecord)>,
            crate::firestore::FirestoreError,
        > {
            Ok(None)
        }
        async fn create_device(
            &self,
            _s: &str,
            _r: &crate::firestore::DeviceRecord,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn put_device(
            &self,
            _s: &str,
            _r: &crate::firestore::DeviceRecord,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn put_device_if(
            &self,
            _s: &str,
            _r: &crate::firestore::DeviceRecord,
            _t: crate::firestore::UpdateTime,
        ) -> Result<crate::firestore::UpdateTime, crate::firestore::FirestoreError> {
            unimplemented!("the /ws handler makes no conditional write")
        }
        async fn update_device_fields(
            &self,
            _s: &str,
            _u: &[crate::firestore::DeviceFieldUpdate],
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn update_device_fields_if(
            &self,
            _s: &str,
            _u: &[crate::firestore::DeviceFieldUpdate],
            _t: crate::firestore::UpdateTime,
        ) -> Result<crate::firestore::UpdateTime, crate::firestore::FirestoreError> {
            unimplemented!("the /ws handler makes no conditional write")
        }
        async fn set_device_last_seen(
            &self,
            _s: &str,
            _t: std::time::SystemTime,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn delete_device(&self, _s: &str) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn delete_device_if(
            &self,
            _s: &str,
            _t: crate::firestore::UpdateTime,
        ) -> Result<(), crate::firestore::FirestoreError> {
            unimplemented!("the /ws handler makes no conditional write")
        }
        async fn put_pending_cert(
            &self,
            _s: &str,
            _p: &crate::firestore::PendingCert,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn get_pending_cert(
            &self,
            s: &str,
        ) -> Result<crate::firestore::PendingCert, crate::firestore::FirestoreError> {
            Err(crate::firestore::FirestoreError::NotFound(s.to_string()))
        }
        async fn delete_pending_cert(
            &self,
            _s: &str,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn list_devices(
            &self,
        ) -> Result<
            Vec<(
                String,
                crate::firestore::DeviceRecord,
                crate::firestore::UpdateTime,
            )>,
            crate::firestore::FirestoreError,
        > {
            Ok(Vec::new())
        }
        async fn list_pending_certs(
            &self,
        ) -> Result<Vec<(String, crate::firestore::PendingCert)>, crate::firestore::FirestoreError>
        {
            Ok(Vec::new())
        }
        async fn put_reservation(
            &self,
            _s: &str,
            _r: &crate::firestore::SubdomainReservation,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn get_reservation(
            &self,
            s: &str,
        ) -> Result<crate::firestore::SubdomainReservation, crate::firestore::FirestoreError>
        {
            Err(crate::firestore::FirestoreError::NotFound(s.to_string()))
        }
        async fn find_reservation_by_uid(
            &self,
            _uid: &str,
        ) -> Result<
            Option<(String, crate::firestore::SubdomainReservation)>,
            crate::firestore::FirestoreError,
        > {
            Ok(None)
        }
        async fn delete_reservation(
            &self,
            _s: &str,
        ) -> Result<(), crate::firestore::FirestoreError> {
            Ok(())
        }
        async fn list_reservations(
            &self,
        ) -> Result<
            Vec<(String, crate::firestore::SubdomainReservation)>,
            crate::firestore::FirestoreError,
        > {
            Ok(Vec::new())
        }
    }

    struct StubFcm;
    #[async_trait::async_trait]
    impl crate::fcm::FcmClient for StubFcm {
        async fn send_data_message(
            &self,
            _t: &str,
            _d: &crate::fcm::FcmData,
            _h: bool,
        ) -> Result<(), crate::fcm::FcmError> {
            Ok(())
        }
    }

    struct StubAcme;
    #[async_trait::async_trait]
    impl crate::acme::AcmeClient for StubAcme {
        async fn issue_certificate(
            &self,
            _s: &str,
            _csr_der: Option<&[u8]>,
        ) -> Result<crate::acme::CertificateBundle, crate::acme::AcmeError> {
            Ok(crate::acme::CertificateBundle {
                cert_pem: String::new(),
                private_key_pem: None,
            })
        }
    }

    struct StubFirebaseAuth;
    #[async_trait::async_trait]
    impl crate::firebase_auth::FirebaseAuth for StubFirebaseAuth {
        async fn verify_id_token(
            &self,
            _t: &str,
        ) -> Result<crate::firebase_auth::FirebaseClaims, crate::firebase_auth::FirebaseAuthError>
        {
            Err(crate::firebase_auth::FirebaseAuthError::InvalidToken(
                "stub".to_string(),
            ))
        }
    }

    fn build_test_state(registered_subdomains: Vec<String>) -> Arc<AppState> {
        Arc::new(AppState {
            relay_state: Arc::new(RelayState::new()),
            session_registry: Arc::new(SessionRegistry::new()),
            firestore: Arc::new(MockFirestore {
                registered: registered_subdomains,
            }),
            fcm: Arc::new(StubFcm),
            acme: Arc::new(StubAcme),
            dns: Arc::new(crate::dns::StubDnsClient),
            firebase_auth: Arc::new(StubFirebaseAuth),
            subdomain_generator: crate::subdomain::SubdomainGenerator::new(),
            rate_limiter: crate::rate_limit::RateLimiter::new(
                crate::rate_limit::RateLimitConfig::default(),
            ),
            register_rate_limiter: crate::rate_limit::RateLimiter::new(
                crate::rate_limit::RateLimitConfig::register_per_ip(),
            ),
            request_subdomain_rate_limiter: crate::rate_limit::RateLimiter::new(
                crate::rate_limit::RateLimitConfig::default(),
            ),
            fcm_wake_throttle: Arc::new(crate::rate_limit::FcmWakeThrottle::new(
                Duration::from_secs(10),
            )),
            crash: Arc::new(crate::crash::CrashService::disabled()),
            config: RelayConfig::default(),
            device_ca: None,
            #[cfg(feature = "test-mode")]
            test_metrics: None,
        })
    }

    /// Helper that mirrors the auth check from handle_ws (mTLS only, no
    /// Firestore gate), without requiring a WebSocket upgrade.
    async fn auth_check(
        _state: State<Arc<AppState>>,
        device: Option<axum::Extension<DeviceIdentity>>,
    ) -> Response {
        match device {
            Some(axum::Extension(_identity)) => StatusCode::OK.into_response(),
            None => ApiError::unauthorized("Valid client certificate required").into_response(),
        }
    }

    fn request(uri: &str) -> axum::http::Request<axum::body::Body> {
        axum::http::Request::builder()
            .uri(uri)
            .body(axum::body::Body::empty())
            .unwrap()
    }

    /// /status is accessible without any client certificate.
    #[tokio::test]
    async fn status_accessible_without_client_cert() {
        let app = api::build_router(build_test_state(vec![]));
        let resp = tower::ServiceExt::oneshot(app, request("/status"))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }

    /// No DeviceIdentity extension (no client cert) -> 401.
    #[tokio::test]
    async fn ws_without_client_cert_returns_401() {
        let state = build_test_state(vec![]);
        let app = axum::Router::new()
            .route("/ws", axum::routing::get(auth_check))
            .with_state(state);

        let resp = tower::ServiceExt::oneshot(app, request("/ws"))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
    }

    /// Valid cert for an unregistered subdomain -> 200 via the auth-only
    /// shim (the Firestore gate is exercised separately — see
    /// `ws_auto_create_gate_rejects_unregistered_device` below and the
    /// integration tests).
    #[tokio::test]
    async fn ws_with_cert_for_unregistered_subdomain_accepted_by_auth_check() {
        let state = build_test_state(vec![]); // no registered subdomains
        let app = axum::Router::new()
            .route("/ws", axum::routing::get(auth_check))
            .with_state(state)
            .layer(axum::Extension(DeviceIdentity {
                subdomain: "unknown-device".to_string(),
            }));

        let resp = tower::ServiceExt::oneshot(app, request("/ws"))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }

    /// Valid cert for a registered subdomain -> accepted (200).
    #[tokio::test]
    async fn ws_with_cert_for_registered_subdomain_accepted() {
        let state = build_test_state(vec!["my-device".to_string()]);
        let app = axum::Router::new()
            .route("/ws", axum::routing::get(auth_check))
            .with_state(state)
            .layer(axum::Extension(DeviceIdentity {
                subdomain: "my-device".to_string(),
            }));

        let resp = tower::ServiceExt::oneshot(app, request("/ws"))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }

    /// Build an AppState whose Firestore knows nothing and whose config has
    /// the gate set to `allow`.
    fn state_with_auto_create(allow: bool) -> Arc<AppState> {
        let mut config = RelayConfig::default();
        config.limits.allow_ws_auto_create_device = allow;
        Arc::new(AppState {
            relay_state: Arc::new(RelayState::new()),
            session_registry: Arc::new(SessionRegistry::new()),
            firestore: Arc::new(MockFirestore {
                registered: Vec::new(),
            }),
            fcm: Arc::new(StubFcm),
            acme: Arc::new(StubAcme),
            dns: Arc::new(crate::dns::StubDnsClient),
            firebase_auth: Arc::new(StubFirebaseAuth),
            subdomain_generator: crate::subdomain::SubdomainGenerator::new(),
            rate_limiter: crate::rate_limit::RateLimiter::new(
                crate::rate_limit::RateLimitConfig::default(),
            ),
            register_rate_limiter: crate::rate_limit::RateLimiter::new(
                crate::rate_limit::RateLimitConfig::register_per_ip(),
            ),
            request_subdomain_rate_limiter: crate::rate_limit::RateLimiter::new(
                crate::rate_limit::RateLimitConfig::default(),
            ),
            fcm_wake_throttle: Arc::new(crate::rate_limit::FcmWakeThrottle::new(
                Duration::from_secs(10),
            )),
            crash: Arc::new(crate::crash::CrashService::disabled()),
            config,
            device_ca: None,
            #[cfg(feature = "test-mode")]
            test_metrics: None,
        })
    }

    /// With the gate closed (default / production), `/ws` rejects a valid
    /// mTLS cert whose subdomain has no Firestore record. This is the #209
    /// fix: the relay must not silently resurrect a Firestore record from
    /// a client certificate alone.
    ///
    /// We run a real TCP server here rather than `tower::oneshot` because
    /// axum's `WebSocketUpgrade` extractor refuses non-upgrade requests with
    /// 426 before the handler body runs, which would hide the gate logic.
    #[tokio::test]
    async fn ws_auto_create_gate_rejects_unregistered_device() {
        use tokio::net::TcpListener;

        let state = state_with_auto_create(false);
        let router = axum::Router::new()
            .route("/ws", axum::routing::get(handle_ws))
            .with_state(state)
            .layer(axum::Extension(DeviceIdentity {
                subdomain: "ghost-device".to_string(),
            }));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, router).await.unwrap();
        });

        let url = format!("ws://127.0.0.1:{}/ws", addr.port());
        let err = tokio_tungstenite::connect_async(&url)
            .await
            .expect_err("unregistered device must be refused at /ws when auto-create is off");

        match err {
            tokio_tungstenite::tungstenite::Error::Http(response) => {
                assert_eq!(
                    response.status(),
                    StatusCode::FORBIDDEN,
                    "expected 403 Forbidden when the auto-create gate is closed"
                );
            }
            other => panic!("expected HTTP 403 error, got {other:?}"),
        }
    }

    /// When the test harness flag is set, the gate is open and `/ws` accepts
    /// a fresh device even without a Firestore record, auto-creating one.
    #[tokio::test]
    async fn ws_auto_create_gate_allows_unregistered_device_when_enabled() {
        use tokio::net::TcpListener;

        let state = state_with_auto_create(true);
        let router = axum::Router::new()
            .route("/ws", axum::routing::get(handle_ws))
            .with_state(state)
            .layer(axum::Extension(DeviceIdentity {
                subdomain: "ghost-device".to_string(),
            }));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, router).await.unwrap();
        });

        let url = format!("ws://127.0.0.1:{}/ws", addr.port());
        // A successful upgrade returns Ok(...). We do not need to exchange
        // frames — the fact that the handshake completed proves the gate
        // let us through.
        let _ = tokio_tungstenite::connect_async(&url)
            .await
            .expect("with auto-create enabled, /ws must accept the upgrade");
    }
}
