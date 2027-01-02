//! Test-mode admin HTTP server + instrumentation.
//!
//! Compiled under `#[cfg(feature = "test-mode")]` so it is excluded from
//! release builds. When the `--test-mode <port>` CLI flag (or `TEST_MODE_PORT`
//! env var) is set, the relay binds a second, unauthenticated HTTP listener
//! on `127.0.0.1:<port>` that exposes hooks the integration-test fixture in
//! `core/tunnel/src/jvmTest/...` uses to drive failure scenarios:
//!
//! - `POST /test/kill-ws?subdomain=<sub>` — abort the active mux WebSocket
//!   for a device without sending a close frame. Simulates relay-side crash
//!   or network drop so the device-side half-open detector fires.
//! - `POST /test/fcm-wake?subdomain=<sub>` — record a synthetic FCM wake in
//!   the in-memory fake. The test harness reads this via `/test/stats`.
//! - `POST /test/open-stream?subdomain=<sub>&stream_id=<id>&sni=<host>` —
//!   push a mux OPEN frame to the device as if the relay's passthrough code
//!   had routed an inbound AI-client connection for `stream_id`. Used by
//!   `:app` integration tests to drive inbound mux streams without having to
//!   perform a real SNI-routed TLS handshake (Conscrypt suppresses SNI under
//!   Robolectric — see issue #262). The device-side `MuxDemux` will surface
//!   the new stream on `TunnelClient.incomingSessions`.
//! - `POST /test/emit-stream-error?subdomain=<sub>&stream_id=<id>&code=<n>&message=<s>` —
//!   push a mux ERROR frame onto an already-open stream so tests can assert
//!   that stream-level failures do not tear down the tunnel. `code` is a
//!   `MuxErrorCode` value (1..=4); `message` is an optional UTF-8 diagnostic.
//! - `GET  /test/wait-session-registered?subdomain=<sub>&timeout_ms=<ms>` —
//!   deterministic wait for a device's mux `SessionRegistry` insertion. Used
//!   to replace the 500ms sleep that guarded the relay-insertion race in the
//!   integration tests (issue #377). Returns immediately if already registered.
//! - `POST /test/seed-secrets?subdomain=<sub>&secrets=<a,b,...>` — write a
//!   `valid_secrets` set for a device into the in-memory cache, as
//!   `/register` or `/rotate-secret` would. Fixtures whose devices are
//!   auto-created on `/ws` (empty secret set, which accepts no SNI label
//!   since #810) use this to give the device the label their AI clients use.
//! - `GET  /test/crashes` — every `POST /crash` seen so far: a total, plus the
//!   headers and raw body of the first [`MAX_CAPTURED_CRASHES`], as received and
//!   before any sanitizing. The emulator end-to-end run (#1012) uses it to check
//!   exactly what the app sends.
//! - `GET  /test/stats` — per-endpoint request counters + synthetic-wake log.
//!
//! See issue #249 for the motivating scenarios (#247 integration tier).
//!
//! # Security
//!
//! This admin server has zero authentication. It MUST NEVER be enabled in a
//! release build. The `test-mode` feature guard is the compile-time barrier;
//! the `--test-mode` CLI flag is the runtime barrier.

use axum::extract::{Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;
use tracing::{info, warn};

use crate::api::crash::MAX_CRASH_BODY_BYTES;
use crate::mux::frame::{ErrorCode, Frame, FrameType};
use crate::passthrough::{EmitFrameError, SessionRegistry};
use crate::state::RelayState;

/// How many `/crash` requests are kept. Bodies are bounded by
/// [`MAX_CRASH_BODY_BYTES`], so this bounds the memory they can take.
pub const MAX_CAPTURED_CRASHES: usize = 16;

/// One `POST /crash` exactly as it arrived.
#[derive(Clone, Serialize)]
pub struct CapturedCrash {
    /// In arrival order, duplicates included.
    pub headers: Vec<(String, String)>,
    /// Base64, so a body that is not UTF-8 is still reported byte for byte.
    pub body_base64: String,
}

/// Per-endpoint request counters and captured synthetic wake events.
///
/// Populated by:
/// - `record_api_request` middleware for each inbound relay-API request
/// - `/test/fcm-wake` admin handler
///
/// Read back via `/test/stats`.
#[derive(Default)]
pub struct TestMetrics {
    pub register_calls: AtomicU64,
    pub register_certs_calls: AtomicU64,
    pub rotate_secret_calls: AtomicU64,
    pub renew_calls: AtomicU64,
    pub ws_calls: AtomicU64,
    pub request_subdomain_calls: AtomicU64,
    /// Last-seen client-cert presence flag per endpoint path.
    /// Indexed by normalised path (e.g. "/renew"). `true` means the request
    /// carried a `DeviceIdentity` extension (mTLS client cert validated).
    pub last_client_cert_seen: Mutex<std::collections::HashMap<String, bool>>,
    /// Synthetic FCM wake events captured via `POST /test/fcm-wake`.
    pub captured_wakes: Mutex<Vec<String>>,
    /// SNI hostnames seen on successfully-routed device-passthrough
    /// connections, in arrival order. Populated by `record_routed_passthrough`
    /// from `main.rs::handle_connection` when a ClientHello is dispatched to
    /// a device's mux session. Used by `:app` integration tests (#262) to
    /// prove the synthetic AI client's outbound TLS actually carried an SNI
    /// extension — previously Conscrypt (Robolectric's default JSSE) silently
    /// dropped it.
    pub routed_passthrough_snis: Mutex<Vec<String>>,
    /// All `/crash` requests, including those too many or too big to keep.
    pub crash_calls: AtomicU64,
    /// The first [`MAX_CAPTURED_CRASHES`] of them.
    pub captured_crashes: Mutex<Vec<CapturedCrash>>,
}

impl TestMetrics {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn record_endpoint(&self, path: &str, had_client_cert: bool) {
        match path {
            "/register" => {
                self.register_calls.fetch_add(1, Ordering::Relaxed);
            }
            "/register/certs" => {
                self.register_certs_calls.fetch_add(1, Ordering::Relaxed);
            }
            "/rotate-secret" => {
                self.rotate_secret_calls.fetch_add(1, Ordering::Relaxed);
            }
            "/renew" => {
                self.renew_calls.fetch_add(1, Ordering::Relaxed);
            }
            "/ws" => {
                self.ws_calls.fetch_add(1, Ordering::Relaxed);
            }
            "/request-subdomain" => {
                self.request_subdomain_calls.fetch_add(1, Ordering::Relaxed);
            }
            _ => {}
        }
        if let Ok(mut map) = self.last_client_cert_seen.lock() {
            map.insert(path.to_string(), had_client_cert);
        }
    }

    /// Record an SNI hostname that was resolved to a device-passthrough route.
    /// Called from the SNI router in `main.rs::handle_connection` right
    /// before the splice task starts.
    pub fn record_routed_passthrough(&self, sni: &str) {
        if let Ok(mut v) = self.routed_passthrough_snis.lock() {
            v.push(sni.to_string());
        }
    }

    /// Keeps a copy of a `/crash` request and hands the request back intact.
    /// `None` if the body is over the limit the real handler enforces.
    async fn capture_crash(&self, req: axum::extract::Request) -> Option<axum::extract::Request> {
        self.crash_calls.fetch_add(1, Ordering::Relaxed);
        let (parts, body) = req.into_parts();
        let body = axum::body::to_bytes(body, MAX_CRASH_BODY_BYTES)
            .await
            .ok()?;
        if let Ok(mut captured) = self.captured_crashes.lock() {
            if captured.len() < MAX_CAPTURED_CRASHES {
                captured.push(CapturedCrash {
                    headers: parts
                        .headers
                        .iter()
                        .map(|(name, value)| {
                            let value = String::from_utf8_lossy(value.as_bytes());
                            (name.to_string(), value.into_owned())
                        })
                        .collect(),
                    body_base64: base64::engine::general_purpose::STANDARD.encode(&body),
                });
            }
        }
        Some(axum::extract::Request::from_parts(parts, body.into()))
    }
}

/// Axum middleware that records each request's path + mTLS identity presence
/// into the shared `TestMetrics`. Attached via
/// `axum::middleware::from_fn_with_state(metrics, record_api_request)` so the
/// non-test-mode router has zero overhead (it never inserts this layer).
pub async fn record_api_request(
    State(metrics): State<Arc<TestMetrics>>,
    req: axum::extract::Request,
    next: axum::middleware::Next,
) -> Response {
    let path = req.uri().path().to_string();
    let has_ident = req
        .extensions()
        .get::<crate::api::ws::DeviceIdentity>()
        .is_some();
    metrics.record_endpoint(&path, has_ident);
    let req = if path == "/crash" {
        match metrics.capture_crash(req).await {
            Some(req) => req,
            None => return StatusCode::PAYLOAD_TOO_LARGE.into_response(),
        }
    } else {
        req
    };
    next.run(req).await
}

#[derive(Clone)]
pub struct AdminState {
    pub metrics: Arc<TestMetrics>,
    pub session_registry: Arc<SessionRegistry>,
    pub relay_state: Arc<RelayState>,
}

#[derive(Deserialize)]
pub struct SeedSecretsQuery {
    pub subdomain: String,
    /// Comma-separated secret labels. Empty means "no secret is valid".
    #[serde(default)]
    pub secrets: String,
}

#[derive(Serialize)]
struct SeedSecretsResponse {
    subdomain: String,
    secrets: Vec<String>,
}

/// Seed the `valid_secrets` cache for a device (see module docs).
pub async fn handle_seed_secrets(
    State(state): State<AdminState>,
    Query(q): Query<SeedSecretsQuery>,
) -> Response {
    let secrets: Vec<String> = q
        .secrets
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();
    state
        .relay_state
        .set_valid_secrets_cache(&q.subdomain, secrets.clone());
    info!(subdomain = %q.subdomain, count = secrets.len(), "test-mode: seeded valid_secrets");
    (
        StatusCode::OK,
        Json(SeedSecretsResponse {
            subdomain: q.subdomain,
            secrets,
        }),
    )
        .into_response()
}

#[derive(Deserialize)]
pub struct SubdomainQuery {
    subdomain: String,
}

#[derive(Serialize)]
pub struct KillResponse {
    killed: bool,
    subdomain: String,
}

pub async fn handle_kill_ws(
    State(state): State<AdminState>,
    Query(q): Query<SubdomainQuery>,
) -> Response {
    let killed = state.session_registry.kill(&q.subdomain);
    warn!(
        subdomain = %q.subdomain,
        killed,
        "test-mode: kill-ws triggered"
    );
    (
        StatusCode::OK,
        Json(KillResponse {
            killed,
            subdomain: q.subdomain,
        }),
    )
        .into_response()
}

#[derive(Serialize)]
pub struct WakeResponse {
    captured: usize,
}

#[derive(Deserialize)]
pub struct WaitSessionQuery {
    subdomain: String,
    /// Upper bound in milliseconds on how long to block waiting for the
    /// device-side WS upgrade to complete `SessionRegistry::insert`.
    /// Defaults to 5s.
    timeout_ms: Option<u64>,
}

#[derive(Serialize)]
pub struct WaitSessionResponse {
    registered: bool,
    subdomain: String,
}

/// Block until the mux session for `subdomain` is registered (or `timeout_ms`
/// elapses). Returns immediately if already registered. Replaces the
/// hardcoded 500ms sleep integration tests used to insert after WS connect
/// (issue #377) — the relay's insertion is on an async task and can be
/// delayed under CI load, racing the AI-client TLS handshake that must
/// route through the newly-registered session.
pub async fn handle_wait_session_registered(
    State(state): State<AdminState>,
    Query(q): Query<WaitSessionQuery>,
) -> Response {
    let timeout = std::time::Duration::from_millis(q.timeout_ms.unwrap_or(5_000));
    let registered = state
        .session_registry
        .wait_until_registered(&q.subdomain, timeout)
        .await;
    (
        StatusCode::OK,
        Json(WaitSessionResponse {
            registered,
            subdomain: q.subdomain,
        }),
    )
        .into_response()
}

pub async fn handle_fcm_wake(
    State(state): State<AdminState>,
    Query(q): Query<SubdomainQuery>,
) -> Response {
    let captured = {
        let mut guard = state.metrics.captured_wakes.lock().unwrap();
        guard.push(q.subdomain.clone());
        guard.len()
    };
    info!(subdomain = %q.subdomain, "test-mode: synthetic FCM wake captured");
    (StatusCode::OK, Json(WakeResponse { captured })).into_response()
}

#[derive(Serialize)]
pub struct StatsResponse {
    pub register_calls: u64,
    pub register_certs_calls: u64,
    pub rotate_secret_calls: u64,
    pub renew_calls: u64,
    pub ws_calls: u64,
    pub request_subdomain_calls: u64,
    pub last_client_cert_seen: std::collections::HashMap<String, bool>,
    pub captured_wakes: Vec<String>,
    pub routed_passthrough_snis: Vec<String>,
}

#[derive(Serialize)]
pub struct CrashesResponse {
    pub total: u64,
    pub captured: Vec<CapturedCrash>,
}

pub async fn handle_crashes(State(state): State<AdminState>) -> Json<CrashesResponse> {
    let m = &state.metrics;
    Json(CrashesResponse {
        total: m.crash_calls.load(Ordering::Relaxed),
        captured: m
            .captured_crashes
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default(),
    })
}

pub async fn handle_stats(State(state): State<AdminState>) -> Response {
    let m = &state.metrics;
    let snapshot = StatsResponse {
        register_calls: m.register_calls.load(Ordering::Relaxed),
        register_certs_calls: m.register_certs_calls.load(Ordering::Relaxed),
        rotate_secret_calls: m.rotate_secret_calls.load(Ordering::Relaxed),
        renew_calls: m.renew_calls.load(Ordering::Relaxed),
        ws_calls: m.ws_calls.load(Ordering::Relaxed),
        request_subdomain_calls: m.request_subdomain_calls.load(Ordering::Relaxed),
        last_client_cert_seen: m
            .last_client_cert_seen
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default(),
        captured_wakes: m
            .captured_wakes
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default(),
        routed_passthrough_snis: m
            .routed_passthrough_snis
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default(),
    };
    (StatusCode::OK, Json(snapshot)).into_response()
}

/// Query parameters for `/test/open-stream`: subdomain + stream id + SNI hostname.
///
/// `sni` is surfaced as the OPEN frame payload so the device side sees the
/// same bytes a real passthrough would carry (the device currently ignores
/// the payload, but keeping the shape identical avoids divergence if it ever
/// starts validating).
#[derive(Deserialize)]
pub struct OpenStreamQuery {
    subdomain: String,
    stream_id: u32,
    #[serde(default)]
    sni: Option<String>,
}

#[derive(Serialize)]
pub struct OpenStreamResponse {
    opened: bool,
    subdomain: String,
    stream_id: u32,
}

/// Push a synthetic OPEN frame to the device. See module docs.
pub async fn handle_open_stream(
    State(state): State<AdminState>,
    Query(q): Query<OpenStreamQuery>,
) -> Response {
    let payload = q.sni.as_deref().unwrap_or_default().as_bytes().to_vec();
    let frame = Frame {
        frame_type: FrameType::Open,
        stream_id: q.stream_id,
        payload,
    };
    match state.session_registry.emit_frame(&q.subdomain, frame).await {
        Ok(true) => {
            info!(
                subdomain = %q.subdomain,
                stream_id = q.stream_id,
                "test-mode: synthetic OPEN frame emitted"
            );
            (
                StatusCode::OK,
                Json(OpenStreamResponse {
                    opened: true,
                    subdomain: q.subdomain,
                    stream_id: q.stream_id,
                }),
            )
                .into_response()
        }
        Ok(false) => (
            StatusCode::NOT_FOUND,
            Json(OpenStreamResponse {
                opened: false,
                subdomain: q.subdomain,
                stream_id: q.stream_id,
            }),
        )
            .into_response(),
        Err(EmitFrameError::ChannelClosed) => (
            StatusCode::CONFLICT,
            Json(OpenStreamResponse {
                opened: false,
                subdomain: q.subdomain,
                stream_id: q.stream_id,
            }),
        )
            .into_response(),
    }
}

/// Query parameters for `/test/emit-stream-error`.
#[derive(Deserialize)]
pub struct EmitStreamErrorQuery {
    subdomain: String,
    stream_id: u32,
    /// Mux error code (1..=4). Defaults to `STREAM_RESET` (2) if omitted.
    #[serde(default)]
    code: Option<u32>,
    /// Optional diagnostic message appended to the ERROR payload.
    #[serde(default)]
    message: Option<String>,
}

#[derive(Serialize)]
pub struct EmitStreamErrorResponse {
    emitted: bool,
    subdomain: String,
    stream_id: u32,
}

/// Push a synthetic ERROR frame onto an already-open stream. See module docs.
pub async fn handle_emit_stream_error(
    State(state): State<AdminState>,
    Query(q): Query<EmitStreamErrorQuery>,
) -> Response {
    let code_raw = q.code.unwrap_or(ErrorCode::StreamReset as u32);
    let code = match ErrorCode::from_u32(code_raw) {
        Ok(c) => c,
        Err(_) => {
            warn!(
                subdomain = %q.subdomain,
                code = code_raw,
                "test-mode: invalid error code on emit-stream-error"
            );
            return (
                StatusCode::BAD_REQUEST,
                Json(EmitStreamErrorResponse {
                    emitted: false,
                    subdomain: q.subdomain,
                    stream_id: q.stream_id,
                }),
            )
                .into_response();
        }
    };
    let payload = code.encode_payload(q.message.as_deref());
    let frame = Frame {
        frame_type: FrameType::Error,
        stream_id: q.stream_id,
        payload,
    };
    match state.session_registry.emit_frame(&q.subdomain, frame).await {
        Ok(true) => {
            info!(
                subdomain = %q.subdomain,
                stream_id = q.stream_id,
                code = code_raw,
                "test-mode: synthetic ERROR frame emitted"
            );
            (
                StatusCode::OK,
                Json(EmitStreamErrorResponse {
                    emitted: true,
                    subdomain: q.subdomain,
                    stream_id: q.stream_id,
                }),
            )
                .into_response()
        }
        Ok(false) => (
            StatusCode::NOT_FOUND,
            Json(EmitStreamErrorResponse {
                emitted: false,
                subdomain: q.subdomain,
                stream_id: q.stream_id,
            }),
        )
            .into_response(),
        Err(EmitFrameError::ChannelClosed) => (
            StatusCode::CONFLICT,
            Json(EmitStreamErrorResponse {
                emitted: false,
                subdomain: q.subdomain,
                stream_id: q.stream_id,
            }),
        )
            .into_response(),
    }
}

pub fn build_admin_router(admin_state: AdminState) -> axum::Router {
    axum::Router::new()
        .route("/test/kill-ws", axum::routing::post(handle_kill_ws))
        .route("/test/fcm-wake", axum::routing::post(handle_fcm_wake))
        .route("/test/open-stream", axum::routing::post(handle_open_stream))
        .route(
            "/test/emit-stream-error",
            axum::routing::post(handle_emit_stream_error),
        )
        .route(
            "/test/wait-session-registered",
            axum::routing::get(handle_wait_session_registered),
        )
        .route(
            "/test/seed-secrets",
            axum::routing::post(handle_seed_secrets),
        )
        .route("/test/crashes", axum::routing::get(handle_crashes))
        .route("/test/stats", axum::routing::get(handle_stats))
        .with_state(admin_state)
}

/// Bind a plain-HTTP admin listener on `127.0.0.1:<port>`. Spawned as a
/// detached tokio task. Intentionally does not participate in graceful
/// shutdown: the relay subprocess is SIGKILL'd by the test fixture.
pub async fn spawn_admin_server(
    port: u16,
    metrics: Arc<TestMetrics>,
    session_registry: Arc<SessionRegistry>,
    relay_state: Arc<RelayState>,
) -> std::io::Result<()> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let listener = TcpListener::bind(addr).await?;
    let actual_addr = listener.local_addr()?;
    info!(addr = %actual_addr, "test-mode admin server listening");

    let router = build_admin_router(AdminState {
        metrics,
        session_registry,
        relay_state,
    });

    tokio::spawn(async move {
        if let Err(e) = axum::serve(listener, router).await {
            warn!(error = %e, "test-mode admin server exited");
        }
    });

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mux::frame::{ErrorCode, FrameType};
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use tokio::sync::mpsc;
    use tower::ServiceExt;

    /// Register a fake session entry on the registry and hand back the
    /// receiver end of its `frame_tx`, so tests can observe what the admin
    /// handler actually enqueued.
    fn register_fake_session(registry: &SessionRegistry, subdomain: &str) -> mpsc::Receiver<Frame> {
        let (open_tx, _open_rx) = mpsc::channel(4);
        let (kill_tx, _kill_rx) = mpsc::channel(1);
        let (frame_tx, frame_rx) = mpsc::channel(16);
        registry.insert(subdomain, open_tx, kill_tx, frame_tx);
        frame_rx
    }

    fn admin_state() -> (AdminState, Arc<SessionRegistry>) {
        let registry = Arc::new(SessionRegistry::new());
        let state = AdminState {
            metrics: Arc::new(TestMetrics::new()),
            session_registry: registry.clone(),
            relay_state: Arc::new(RelayState::new()),
        };
        (state, registry)
    }

    async fn post(router: axum::Router, uri: &str) -> axum::response::Response {
        router
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(uri)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap()
    }

    /// A `/crash` endpoint that answers with the body it got, behind the
    /// instrumentation layer the relay uses.
    fn crash_router(metrics: Arc<TestMetrics>) -> axum::Router {
        axum::Router::new()
            .route(
                "/crash",
                axum::routing::post(|body: axum::body::Bytes| async { body }),
            )
            .layer(axum::middleware::from_fn_with_state(
                metrics,
                record_api_request,
            ))
    }

    async fn post_crash(metrics: &Arc<TestMetrics>, body: Vec<u8>) -> axum::response::Response {
        crash_router(metrics.clone())
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/crash")
                    .header("X-Seen", "yes")
                    .body(Body::from(body))
                    .unwrap(),
            )
            .await
            .unwrap()
    }

    async fn read_crashes(state: AdminState) -> serde_json::Value {
        let resp = build_admin_router(state)
            .oneshot(Request::get("/test/crashes").body(Body::empty()).unwrap())
            .await
            .unwrap();
        let body = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .unwrap();
        serde_json::from_slice(&body).unwrap()
    }

    #[tokio::test]
    async fn crash_is_captured_raw_and_still_reaches_the_handler() {
        let (state, _registry) = admin_state();
        let body = b"{\"USER_EMAIL\":\"a@b.example\"}\xff".to_vec();

        let resp = post_crash(&state.metrics, body.clone()).await;
        let passed_on = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .unwrap();
        assert_eq!(passed_on, body);

        let crashes = read_crashes(state).await;
        assert_eq!(crashes["total"], 1);
        let captured = &crashes["captured"][0];
        assert_eq!(captured["headers"], serde_json::json!([["x-seen", "yes"]]));
        let raw = base64::engine::general_purpose::STANDARD
            .decode(captured["body_base64"].as_str().unwrap())
            .unwrap();
        assert_eq!(raw, body);
    }

    #[tokio::test]
    async fn crash_capture_is_bounded_in_count_and_size() {
        let (state, _registry) = admin_state();
        for _ in 0..MAX_CAPTURED_CRASHES + 1 {
            post_crash(&state.metrics, b"{}".to_vec()).await;
        }
        let resp = post_crash(&state.metrics, vec![b'x'; MAX_CRASH_BODY_BYTES + 1]).await;
        assert_eq!(resp.status(), StatusCode::PAYLOAD_TOO_LARGE);

        let crashes = read_crashes(state).await;
        assert_eq!(crashes["total"], MAX_CAPTURED_CRASHES as u64 + 2);
        assert_eq!(
            crashes["captured"].as_array().unwrap().len(),
            MAX_CAPTURED_CRASHES
        );
    }

    #[tokio::test]
    async fn emit_stream_error_writes_error_frame_to_registered_session() {
        let (state, registry) = admin_state();
        let mut frame_rx = register_fake_session(&registry, "dev-1");

        let router = build_admin_router(state);
        let resp = post(
            router,
            "/test/emit-stream-error?subdomain=dev-1&stream_id=7&code=2&message=boom",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);

        let frame = frame_rx.try_recv().expect("ERROR frame should be enqueued");
        assert_eq!(frame.frame_type, FrameType::Error);
        assert_eq!(frame.stream_id, 7);
        let (code, msg) = ErrorCode::decode_payload(&frame.payload).unwrap();
        assert_eq!(code, ErrorCode::StreamReset);
        assert_eq!(msg.as_deref(), Some("boom"));
    }

    #[tokio::test]
    async fn emit_stream_error_default_code_is_stream_reset() {
        let (state, registry) = admin_state();
        let mut frame_rx = register_fake_session(&registry, "dev-2");

        let router = build_admin_router(state);
        let resp = post(
            router,
            "/test/emit-stream-error?subdomain=dev-2&stream_id=3",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);

        let frame = frame_rx.try_recv().expect("frame expected");
        let (code, msg) = ErrorCode::decode_payload(&frame.payload).unwrap();
        assert_eq!(code, ErrorCode::StreamReset);
        assert!(msg.is_none());
    }

    #[tokio::test]
    async fn emit_stream_error_rejects_unknown_subdomain() {
        let (state, _registry) = admin_state();
        let router = build_admin_router(state);
        let resp = post(
            router,
            "/test/emit-stream-error?subdomain=nope&stream_id=1&code=2",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn emit_stream_error_on_torn_down_session_is_conflict_not_not_found() {
        // The session is registered but its reader is gone -- a teardown racing
        // the emit. This is the `EmitFrameError::ChannelClosed` arm, and it must
        // stay distinguishable from "no such subdomain": 409 says the device was
        // there and went away, 404 says it was never there. Before this was a
        // named error it was `Err(())`, which said neither.
        let (state, registry) = admin_state();
        let frame_rx = register_fake_session(&registry, "dev-gone");
        drop(frame_rx);

        let router = build_admin_router(state);
        let resp = post(
            router,
            "/test/emit-stream-error?subdomain=dev-gone&stream_id=1&code=2",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn open_stream_on_torn_down_session_is_conflict_not_not_found() {
        let (state, registry) = admin_state();
        let frame_rx = register_fake_session(&registry, "dev-gone-2");
        drop(frame_rx);

        let router = build_admin_router(state);
        let resp = post(router, "/test/open-stream?subdomain=dev-gone-2&stream_id=1").await;
        assert_eq!(resp.status(), StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn emit_stream_error_rejects_invalid_code() {
        let (state, registry) = admin_state();
        let _frame_rx = register_fake_session(&registry, "dev-3");
        let router = build_admin_router(state);
        let resp = post(
            router,
            "/test/emit-stream-error?subdomain=dev-3&stream_id=1&code=999",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn open_stream_writes_open_frame_with_sni_payload() {
        let (state, registry) = admin_state();
        let mut frame_rx = register_fake_session(&registry, "dev-4");

        let router = build_admin_router(state);
        let resp = post(
            router,
            "/test/open-stream?subdomain=dev-4&stream_id=5&sni=ai.example.com",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);

        let frame = frame_rx.try_recv().expect("OPEN frame should be enqueued");
        assert_eq!(frame.frame_type, FrameType::Open);
        assert_eq!(frame.stream_id, 5);
        assert_eq!(frame.payload, b"ai.example.com");
    }

    #[tokio::test]
    async fn open_stream_rejects_unknown_subdomain() {
        let (state, _registry) = admin_state();
        let router = build_admin_router(state);
        let resp = post(router, "/test/open-stream?subdomain=missing&stream_id=1").await;
        assert_eq!(resp.status(), StatusCode::NOT_FOUND);
    }

    async fn get(router: axum::Router, uri: &str) -> axum::response::Response {
        router
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(uri)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap()
    }

    async fn read_body(resp: axum::response::Response) -> String {
        let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
            .await
            .unwrap();
        String::from_utf8(bytes.to_vec()).unwrap()
    }

    #[tokio::test]
    async fn wait_session_registered_returns_immediately_when_already_registered() {
        let (state, registry) = admin_state();
        let _frame_rx = register_fake_session(&registry, "already");
        let router = build_admin_router(state);
        let resp = get(
            router,
            "/test/wait-session-registered?subdomain=already&timeout_ms=50",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let body = read_body(resp).await;
        assert!(body.contains("\"registered\":true"), "body was: {body}");
    }

    #[tokio::test]
    async fn wait_session_registered_unblocks_on_insert_before_timeout() {
        let (state, registry) = admin_state();
        let router = build_admin_router(state);

        let reg_for_task = registry.clone();
        let inserter = tokio::spawn(async move {
            // Delay well under the admin call's timeout so the waiter is
            // guaranteed to be parked on `notified()` before we fire.
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            let (open_tx, _open_rx) = mpsc::channel(4);
            let (kill_tx, _kill_rx) = mpsc::channel(1);
            let (frame_tx, _frame_rx) = mpsc::channel(16);
            reg_for_task.insert("later", open_tx, kill_tx, frame_tx);
        });

        let resp = get(
            router,
            "/test/wait-session-registered?subdomain=later&timeout_ms=2000",
        )
        .await;
        inserter.await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let body = read_body(resp).await;
        assert!(body.contains("\"registered\":true"), "body was: {body}");
    }

    #[tokio::test]
    async fn wait_session_registered_reports_false_on_timeout() {
        let (state, _registry) = admin_state();
        let router = build_admin_router(state);
        let resp = get(
            router,
            "/test/wait-session-registered?subdomain=never&timeout_ms=25",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        let body = read_body(resp).await;
        assert!(body.contains("\"registered\":false"), "body was: {body}");
    }

    #[tokio::test]
    async fn seed_secrets_writes_valid_secrets_cache() {
        let (state, _registry) = admin_state();
        let relay_state = state.relay_state.clone();
        let router = build_admin_router(state);
        let resp = post(
            router.clone(),
            "/test/seed-secrets?subdomain=dev-seed&secrets=ai,other",
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(
            relay_state.get_valid_secrets_cache("dev-seed"),
            Some(vec!["ai".to_string(), "other".to_string()])
        );

        let resp = post(router, "/test/seed-secrets?subdomain=dev-seed&secrets=").await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(
            relay_state.get_valid_secrets_cache("dev-seed"),
            Some(vec![])
        );
    }
}
