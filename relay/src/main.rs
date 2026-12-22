//! Rouse relay server entry point.
//!
//! Accepts TLS connections on a single TCP port and routes by SNI:
//! - `relay.rousecontext.com` -> TLS terminate, serve axum HTTP/WS API
//! - `{subdomain}.rousecontext.com` -> TLS passthrough to device via mux

use rouse_relay::api::ws::DeviceIdentity;
use rouse_relay::api::{self, AppState};
use rouse_relay::client_cert_log::{accept_relay_tls, ClientCertRejectLog};
use rouse_relay::config::RelayConfig;
use rouse_relay::firestore::{
    DeviceFieldUpdate, DeviceRecord, FirestoreClient, FirestoreError, UpdateTime,
};
use rouse_relay::maintenance::{self, MaintenanceConfig};
use rouse_relay::passthrough::{self, PassthroughContext, SessionRegistry};
use rouse_relay::rate_limit::{ConnectionRateLimiter, FcmWakeThrottle, WrongSecretThrottle};
use rouse_relay::router::{peek_client_hello, route_connection, CLIENT_HELLO_TIMEOUT};
use rouse_relay::shutdown::ShutdownController;
use rouse_relay::sni::{parse_sni, tls_record_len, RouteDecision};
use rouse_relay::state::RelayState;
use rouse_relay::tls::{build_relay_tls_config, extract_subdomain_from_peer_cert};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio::net::TcpListener;
use tokio_rustls::TlsAcceptor;
use tracing::{debug, error, info, warn};

/// Bound on waiting for ACME issuance cleanup at shutdown (#885), separate
/// from the connection drain.
const ACME_SHUTDOWN_CLEANUP_TIMEOUT: Duration = Duration::from_secs(5);

#[tokio::main]
async fn main() {
    // Install aws-lc-rs as the process-wide rustls crypto provider. The
    // relay's own TLS configs bind it explicitly (see rouse_relay::tls), so
    // this only matters for code that asks rustls for the process default.
    // aws-lc-rs implements ML-KEM, so X25519MLKEM768 is offered and preferred.
    if !rouse_relay::tls::install_default_crypto_provider() {
        panic!("Failed to install rustls crypto provider");
    }

    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    // Parse CLI args. Layout is positional:
    //   rouse-relay [config_path] [--test-mode <port>]
    // The `--test-mode` flag is only recognised when the binary was built with
    // the `test-mode` feature; in release builds the flag is silently ignored
    // (and warned about) so a misconfigured systemd unit can't accidentally
    // enable the admin surface.
    let (config_path, test_admin_port) = parse_cli_args();

    let config = if Path::new(&config_path).exists() {
        match RelayConfig::from_file_with_env(Path::new(&config_path)) {
            Ok(cfg) => cfg,
            Err(e) => {
                error!("Failed to load config from {config_path}: {e}");
                std::process::exit(1);
            }
        }
    } else {
        info!("No config file found at {config_path}, using defaults");
        let mut cfg = RelayConfig::default();
        cfg.apply_env_overrides();
        cfg
    };

    // Startup CAA verification (#322). We do this early, before binding
    // sockets, so the log line lands at the top of systemd status output
    // where operators will actually see it.
    //
    // The check is best-effort: a DNS glitch must not crash-loop the relay,
    // so by default a mismatch is logged ERROR but not fatal. Operators who
    // want strict enforcement set `acme.fail_on_caa_mismatch = true`.
    {
        use rouse_relay::caa_check::{
            effective_directory_url, verify_caa, CaaCheckResult, PublicResolverCaaLookup,
        };
        let base_domain = config.server.resolved_base_domain();
        let directory_url = effective_directory_url(&config.acme.directory_url).to_string();
        let result = verify_caa(&PublicResolverCaaLookup, &base_domain, &directory_url).await;
        if let CaaCheckResult::Mismatch { .. } = result {
            if config.acme.fail_on_caa_mismatch {
                error!("fail_on_caa_mismatch=true: exiting due to CAA mismatch");
                std::process::exit(1);
            }
        }
    }

    // Provider blocklist (#852): a missing file makes the endpoint answer 500,
    // so say so at the top of the log rather than on the first phone's fetch.
    rouse_relay::provider_blocklist::log_startup_status(&config.provider_blocklist).await;

    // Load or create the device CA for mTLS client certificates
    let device_ca = {
        let ca_cfg = &config.device_ca;
        let key_path = std::path::PathBuf::from(&ca_cfg.ca_key_path);
        let cert_path = std::path::PathBuf::from(&ca_cfg.ca_cert_path);
        match rouse_relay::device_ca::DeviceCa::load_or_create(&key_path, &cert_path) {
            Ok(ca) => Some(ca),
            Err(e) => {
                warn!("Failed to load/create device CA: {e}, client cert issuance will be unavailable");
                None
            }
        }
    };

    // Build TLS config for relay API (with optional mTLS)
    let tls_config = if !config.tls.cert_path.is_empty() {
        match build_relay_tls_config(&config.tls, device_ca.as_ref()) {
            Ok(cfg) => Some(cfg),
            Err(e) => {
                error!("Failed to build TLS config: {e}");
                std::process::exit(1);
            }
        }
    } else {
        info!("No TLS cert configured, relay API will run without TLS");
        None
    };

    // Bind TCP listener
    let listener = match TcpListener::bind(&config.server.bind_addr).await {
        Ok(l) => l,
        Err(e) => {
            error!(bind_addr = %config.server.bind_addr, "Failed to bind: {e}");
            std::process::exit(1);
        }
    };

    info!(
        bind_addr = %config.server.bind_addr,
        relay_hostname = %config.server.relay_hostname,
        "Rouse relay starting"
    );

    // Build shared state
    let relay_state = Arc::new(RelayState::with_cache_capacity(
        config.server.cache_capacity,
    ));
    let session_registry = Arc::new(SessionRegistry::new());

    // Start the test-mode admin server (no-op unless the binary was built
    // with `--features test-mode` AND --test-mode <port> was passed).
    let _test_metrics = start_test_admin_if_enabled(
        test_admin_port,
        session_registry.clone(),
        relay_state.clone(),
    )
    .await;

    // Build external service clients — use real implementations when a service account is available
    let firestore: Arc<dyn rouse_relay::firestore::FirestoreClient> =
        build_firestore_client(&config);
    // Issuance runs in relay-owned tasks so a client dropping `/register`
    // does not cancel it; retries join or collect the result (#829).
    let acme: Arc<dyn rouse_relay::acme::AcmeClient> = Arc::new(
        rouse_relay::acme::DetachedAcmeClient::new(build_acme_client(&config)),
    );

    let (fcm, firebase_auth): (
        Arc<dyn rouse_relay::fcm::FcmClient>,
        Arc<dyn rouse_relay::firebase_auth::FirebaseAuth>,
    ) = build_service_clients(&config);

    let dns: Arc<dyn rouse_relay::dns::DnsClient> = build_dns_client(&config);

    // UnifiedPush sender for `foss`-flavor devices. Unlike FCM it needs no
    // service account — wake/renew is a plain HTTP POST to the device's stored
    // endpoint URL — so it's always wired. Routing per device's push_kind
    // happens in `push::dispatch_push` (passthrough wake + maintenance nudge).
    let unifiedpush: Arc<dyn rouse_relay::unifiedpush::UnifiedPushClient> =
        Arc::new(rouse_relay::unifiedpush::RealUnifiedPushClient::new());

    let request_subdomain_limiter_cfg = rouse_relay::rate_limit::RateLimitConfig {
        max_tokens: config.limits.request_subdomain_rate_burst,
        refill_interval: Duration::from_secs(config.limits.request_subdomain_rate_refill_secs),
    };

    // FCM-wake throttle is shared between the passthrough connection handler
    // (which decides whether to fire FCM) and the `/ws` upgrade handler
    // (which clears the entry once the device's mux session registers, so a
    // subsequent disconnect+reconnect cycle inside the cooldown window still
    // triggers a fresh wake -- see #423).
    //
    // Throttle must be shorter than fcm_wakeup_timeout so a failed wake
    // allows a retry on the next client connection.
    let fcm_wake_throttle = Arc::new(FcmWakeThrottle::new(Duration::from_secs(10)));

    // Crash-report ingestion (#464). The GitHub filer is `None` when no repo /
    // token is configured — the endpoint then sanitizes + dedups + logs and
    // returns 202 without filing (graceful no-op).
    let crash_filer = rouse_relay::crash::build_filer_from_config(&config.github);
    let crash = Arc::new(rouse_relay::crash::CrashService::with_filer(crash_filer));

    let app_state = Arc::new(AppState {
        relay_state: relay_state.clone(),
        session_registry: session_registry.clone(),
        firestore: firestore.clone(),
        fcm: fcm.clone(),
        acme: acme.clone(),
        dns: dns.clone(),
        firebase_auth,
        subdomain_generator: rouse_relay::subdomain::SubdomainGenerator::new(),
        rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::default(),
        ),
        register_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::register_per_ip(),
        ),
        request_subdomain_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            request_subdomain_limiter_cfg,
        ),
        fcm_wake_throttle: fcm_wake_throttle.clone(),
        crash,
        config: config.clone(),
        device_ca,
        #[cfg(feature = "test-mode")]
        test_metrics: _test_metrics.clone(),
    });

    // Shutdown controller
    let shutdown = ShutdownController::new();

    // Spawn signal handler
    let signal_shutdown = shutdown.clone();
    tokio::spawn(async move {
        signal_shutdown.listen_for_signals().await;
    });

    // Spawn maintenance loop
    let maint_config = MaintenanceConfig {
        relay_hostname: config.server.relay_hostname.clone(),
        stale_device_sweep_days: config.limits.stale_device_sweep_days,
        ..Default::default()
    };
    let maint_shutdown = shutdown.clone();
    tokio::spawn(maintenance::run_maintenance_loop(
        maint_config,
        firestore.clone(),
        fcm.clone(),
        unifiedpush.clone(),
        acme.clone(),
        dns,
        maint_shutdown,
    ));

    // Bot protection: rate limiters for passthrough connections
    // (`fcm_wake_throttle` is constructed earlier so it can be shared with AppState.)
    // All AI-client requests for a given user come from a single backend IP
    // (e.g. Anthropic's MCP gateway), so this limit is effectively per-user,
    // not per-attacker. Claude's integration discovery/setup can fire 10+
    // connections within a second; 20/min got tripped repeatedly in prod
    // logs (ivory subdomain, 2026-04-16). 200/min is comfortably above
    // realistic bursts while still blocking naive scanners. Tunable via
    // `[limits] conn_rate_limit_max / conn_rate_limit_window_secs` (#190).
    let conn_rate_limiter = Arc::new(ConnectionRateLimiter::new(
        config.limits.conn_rate_limit_max,
        Duration::from_secs(config.limits.conn_rate_limit_window_secs),
    ));
    // Separate concern from the volume cap above: block an IP on a subdomain
    // after repeated invalid integration secrets (#811). Tunable via
    // `[limits] wrong_secret_*`.
    let wrong_secret_throttle = Arc::new(WrongSecretThrottle::new(
        config.limits.wrong_secret_max_failures,
        Duration::from_secs(config.limits.wrong_secret_window_secs),
        config.limits.wrong_secret_max_entries,
    ));

    // Spawn rate-limiter sweep loop.
    //
    // The rate-limiter DashMaps would otherwise grow unbounded: an attacker
    // varying source IP or SNI label inserts a fresh entry on every rejected
    // connection and memory climbs until OOM (#203). Every 5 minutes we
    // evict entries whose window/cooldown has fully expired — their state is
    // indistinguishable from a never-seen key, so eviction never changes a
    // rate-limit decision. The interval is short enough to cap memory growth
    // but long enough to stay off the hot path.
    let sweep_shutdown = shutdown.clone();
    let sweep_app_state = app_state.clone();
    let sweep_fcm_throttle = fcm_wake_throttle.clone();
    let sweep_conn_limiter = conn_rate_limiter.clone();
    let sweep_wrong_secret = wrong_secret_throttle.clone();
    tokio::spawn(async move {
        rouse_relay::rate_limit::run_rate_limit_sweep_loop(
            Duration::from_secs(300),
            sweep_app_state,
            sweep_fcm_throttle,
            sweep_conn_limiter,
            sweep_wrong_secret,
            sweep_shutdown,
        )
        .await;
    });

    // WARN on rejected device client certs, at most once per peer per minute
    // (#947). Bounded LRU, so no sweep loop needed.
    let client_cert_reject_log = Arc::new(ClientCertRejectLog::default());

    let relay_hostname = config.server.relay_hostname.clone();
    let base_domain = config.server.resolved_base_domain();
    let fcm_timeout = Duration::from_secs(config.limits.fcm_wakeup_timeout_secs.unwrap_or(20));

    // Accept loop
    info!("Accept loop running");
    loop {
        tokio::select! {
            accept_result = listener.accept() => {
                let (stream, peer_addr) = match accept_result {
                    Ok(v) => v,
                    Err(e) => {
                        warn!("Accept error: {e}");
                        continue;
                    }
                };

                if shutdown.is_shutting_down() {
                    debug!("Rejecting connection during shutdown");
                    drop(stream);
                    continue;
                }

                let conn_ctx = ConnectionContext {
                    tls_config: tls_config.clone(),
                    relay_hostname: relay_hostname.clone(),
                    base_domain: base_domain.clone(),
                    app_state: app_state.clone(),
                    session_registry: session_registry.clone(),
                    relay_state: relay_state.clone(),
                    firestore: firestore.clone(),
                    fcm: fcm.clone(),
                    unifiedpush: unifiedpush.clone(),
                    fcm_timeout,
                    fcm_wake_throttle: fcm_wake_throttle.clone(),
                    conn_rate_limiter: conn_rate_limiter.clone(),
                    wrong_secret_throttle: wrong_secret_throttle.clone(),
                    client_cert_reject_log: client_cert_reject_log.clone(),
                };

                tokio::spawn(async move {
                    if let Err(e) = handle_connection(stream, peer_addr, conn_ctx).await {
                        debug!(peer = %peer_addr, "Connection error: {e}");
                    }
                });
            }
            _ = shutdown.wait_for_shutdown() => {
                info!("Shutdown signal received, stopping accept loop");
                break;
            }
        }
    }

    // Graceful shutdown: drain existing connections
    info!("Draining connections...");
    rouse_relay::shutdown::execute_shutdown(
        &shutdown,
        Duration::from_secs(5),
        || {
            let mux_count = relay_state.active_mux_count();
            let stream_count = relay_state.active_stream_count();
            (mux_count, stream_count)
        },
        async {
            // Wait briefly for in-flight work
            tokio::time::sleep(Duration::from_millis(500)).await;
        },
    )
    .await;

    // Cancel in-flight certificate issuance and wait (bounded) for its
    // challenge TXT records to be deleted (#885).
    acme.shutdown(ACME_SHUTDOWN_CLEANUP_TIMEOUT).await;

    info!("Relay stopped");
}

/// All the shared state a connection handler needs.
struct ConnectionContext {
    tls_config: Option<Arc<rustls::ServerConfig>>,
    relay_hostname: String,
    base_domain: String,
    app_state: Arc<AppState>,
    session_registry: Arc<SessionRegistry>,
    relay_state: Arc<RelayState>,
    firestore: Arc<dyn rouse_relay::firestore::FirestoreClient>,
    fcm: Arc<dyn rouse_relay::fcm::FcmClient>,
    unifiedpush: Arc<dyn rouse_relay::unifiedpush::UnifiedPushClient>,
    fcm_timeout: Duration,
    fcm_wake_throttle: Arc<FcmWakeThrottle>,
    conn_rate_limiter: Arc<ConnectionRateLimiter>,
    wrong_secret_throttle: Arc<WrongSecretThrottle>,
    client_cert_reject_log: Arc<ClientCertRejectLog>,
}

/// Render a [`RouteDecision`] for logging without leaking the integration secret.
///
/// The `integration_secret` field on `DevicePassthrough` is a bearer credential;
/// we log only the variant and (for passthrough) the subdomain, which is the
/// relay's public routing identity for the device.
fn route_decision_log(decision: &RouteDecision) -> String {
    match decision {
        RouteDecision::RelayApi => "RelayApi".to_string(),
        RouteDecision::DevicePassthrough { subdomain, .. } => {
            format!("DevicePassthrough {{ subdomain: {subdomain} }}")
        }
        RouteDecision::Reject => "Reject".to_string(),
    }
}

async fn handle_connection(
    mut stream: tokio::net::TcpStream,
    peer_addr: std::net::SocketAddr,
    ctx: ConnectionContext,
) -> Result<(), Box<dyn std::error::Error>> {
    // Peek the whole first TLS record (it may span TCP segments, #937) to
    // extract SNI. Bounded by CLIENT_HELLO_TIMEOUT; this runs in the
    // connection's own task, so a stalled client never blocks the accept loop.
    let initial_bytes = peek_client_hello(&stream, CLIENT_HELLO_TIMEOUT).await?;

    let decision = route_connection(&initial_bytes, &ctx.relay_hostname);
    // scrub: previously logged full RouteDecision via `?decision` (see #379).
    // RouteDecision::DevicePassthrough carries `integration_secret`, which is
    // the bearer secret an AI client presents in SNI to route to a specific
    // integration -- logging it defeats the whole point of the secret.
    info!(
        peer = %peer_addr,
        decision = route_decision_log(&decision),
        "Routing decision"
    );

    // When TLS is not configured, non-TLS traffic (plain HTTP) should be
    // routed to the relay API instead of being rejected. SNI parsing only
    // works on TLS ClientHello messages, so plain HTTP requests get Reject.
    let decision = if decision == RouteDecision::Reject && ctx.tls_config.is_none() {
        debug!(peer = %peer_addr, "No TLS configured, routing plain HTTP to relay API");
        RouteDecision::RelayApi
    } else {
        decision
    };

    match decision {
        RouteDecision::RelayApi => {
            // SNI for the rejection log. A RelayApi route never carries a
            // passthrough SNI, so no integration secret can reach the log.
            let sni = parse_sni(&initial_bytes);
            handle_relay_api(
                stream,
                peer_addr,
                sni.as_deref(),
                ctx.tls_config,
                &ctx.base_domain,
                ctx.app_state,
                &ctx.client_cert_reject_log,
            )
            .await
        }
        RouteDecision::DevicePassthrough {
            subdomain,
            integration_secret,
        } => {
            // Per-IP rate limit: reject scanners before doing any real work
            if !ctx.conn_rate_limiter.allow(peer_addr.ip(), &subdomain) {
                debug!(
                    peer = %peer_addr,
                    subdomain = %subdomain,
                    "Connection rate limited (per-IP)"
                );
                return Ok(());
            }

            // Consume the peeked ClientHello bytes from the socket. They are
            // all buffered already, so this never waits on the client.
            let mut client_hello = vec![0u8; initial_bytes.len()];
            stream.read_exact(&mut client_hello).await?;

            // Build the SNI hostname for the OPEN frame
            let sni_hostname = format!("{integration_secret}.{subdomain}.{}", ctx.base_domain);

            // Record the routed SNI for test-mode observers. `--test-mode` off
            // (release builds) leaves `test_metrics` as None so this is a
            // single nullable check on the hot path.
            #[cfg(feature = "test-mode")]
            if let Some(metrics) = &ctx.app_state.test_metrics {
                metrics.record_routed_passthrough(&sni_hostname);
            }

            let pt_ctx = PassthroughContext {
                relay_state: ctx.relay_state,
                session_registry: ctx.session_registry,
                firestore: ctx.firestore,
                fcm: ctx.fcm,
                unifiedpush: ctx.unifiedpush,
                relay_hostname: ctx.relay_hostname,
                fcm_wakeup_timeout: ctx.fcm_timeout,
                fcm_wake_throttle: ctx.fcm_wake_throttle,
            };

            let resolved = passthrough::resolve_device_stream_for_client(
                &pt_ctx,
                &ctx.wrong_secret_throttle,
                peer_addr.ip(),
                &subdomain,
                &sni_hostname,
                &integration_secret,
            )
            .await
            .map_err(|e| format!("passthrough resolve failed: {e}"))?;

            passthrough::splice_stream(
                stream,
                &client_hello,
                resolved.stream_id,
                &resolved.handle,
                resolved.stream_rx,
            )
            .await
            .map_err(|e| format!("splice failed: {e}"))?;

            Ok(())
        }
        RouteDecision::Reject => {
            // Lengths only: never log the hello itself, its SNI carries the
            // integration secret (#379).
            info!(
                peer = %peer_addr,
                peeked = initial_bytes.len(),
                expected = ?tls_record_len(&initial_bytes),
                "Rejected: no valid SNI"
            );
            Ok(())
        }
    }
}

async fn handle_relay_api(
    stream: tokio::net::TcpStream,
    peer_addr: std::net::SocketAddr,
    sni: Option<&str>,
    tls_config: Option<Arc<rustls::ServerConfig>>,
    base_domain: &str,
    app_state: Arc<AppState>,
    client_cert_reject_log: &ClientCertRejectLog,
) -> Result<(), Box<dyn std::error::Error>> {
    // Source IP for per-IP rate limiting (e.g. `POST /crash`, #464). Injected
    // as a request extension since the in-handler axum context otherwise has no
    // access to the TCP peer address.
    let client_ip = api::ClientIp(peer_addr.ip());
    let router = api::build_router(app_state).layer(axum::Extension(client_ip));

    match tls_config {
        Some(tls_cfg) => {
            let acceptor = TlsAcceptor::from(tls_cfg);
            let tls_stream =
                accept_relay_tls(&acceptor, stream, peer_addr, sni, client_cert_reject_log).await?;

            // Extract subdomain from client cert if present
            let (_, server_conn) = tls_stream.get_ref();
            // One line per relay-terminated handshake (API + device /ws, never
            // passthrough): which key-exchange group the peer negotiated, so
            // post-quantum (X25519MLKEM768) adoption is visible in prod logs.
            info!(
                peer = %peer_addr,
                kx_group = %rouse_relay::tls::negotiated_kx_group_name(server_conn),
                "TLS handshake"
            );
            let mut device_identity = None;
            if let Some(peer_certs) = server_conn.peer_certificates() {
                if let Some(sub) = extract_subdomain_from_peer_cert(peer_certs, base_domain) {
                    device_identity = Some(DeviceIdentity { subdomain: sub });
                }
            }

            // Add device identity as a layer if present
            let router = if let Some(identity) = device_identity {
                router.layer(axum::Extension(identity))
            } else {
                router
            };

            serve_http(hyper_util::rt::TokioIo::new(tls_stream), router).await
        }
        None => {
            // No TLS - serve plain HTTP (for testing/development)
            // Inject a test device identity so /ws works without mTLS
            let router = router.layer(axum::Extension(DeviceIdentity {
                subdomain: "test-device".to_string(),
            }));
            serve_http(hyper_util::rt::TokioIo::new(stream), router).await
        }
    }
}

async fn serve_http<I>(io: I, router: axum::Router) -> Result<(), Box<dyn std::error::Error>>
where
    I: hyper::rt::Read + hyper::rt::Write + Unpin + Send + 'static,
{
    let service = hyper::service::service_fn(move |req: hyper::Request<hyper::body::Incoming>| {
        let router = router.clone();
        async move {
            let resp = tower::ServiceExt::oneshot(router, req).await;
            resp
        }
    });

    hyper_util::server::conn::auto::Builder::new(hyper_util::rt::TokioExecutor::new())
        .serve_connection_with_upgrades(io, service)
        .await
        .map_err(|e| format!("HTTP serve error: {e}"))?;

    Ok(())
}

/// Build the ACME client from config.
///
/// When Cloudflare credentials are configured (zone_id + api_token_env pointing to
/// a set env var), this creates a `RealAcmeClient` that performs DNS-01 challenges
/// via Cloudflare and issues certs from the configured ACME provider (default:
/// Google Trust Services, see #213). Falls back to `StubAcme` with a warning
/// when credentials are missing.
fn build_acme_client(config: &RelayConfig) -> Arc<dyn rouse_relay::acme::AcmeClient> {
    let cf = &config.cloudflare;

    if cf.zone_id.is_empty() {
        info!("No cloudflare.zone_id configured, using stub ACME client");
        return Arc::new(StubAcme);
    }

    let api_token = match cf.resolve_api_token() {
        Ok(token) => token,
        Err(e) => {
            warn!("Cloudflare API token not available ({e}), using stub ACME client");
            return Arc::new(StubAcme);
        }
    };

    // Derive the base domain from config (falls back to stripping "relay." from relay_hostname).
    let base_domain = config.server.resolved_base_domain();

    // Resolve ACME directory URL: config file > default (Google Trust Services).
    // Env var override already applied in apply_env_overrides().
    let directory_url = if !config.acme.directory_url.is_empty() {
        config.acme.directory_url.clone()
    } else {
        rouse_relay::acme::GOOGLE_TRUST_SERVICES_DIRECTORY.to_string()
    };

    // Resolve External Account Binding credentials if the provider (e.g. GTS)
    // requires them. Resolution returns None cleanly when the env vars are
    // unset, which is the correct behaviour for LE-style providers.
    let eab = match config.acme.resolve_eab() {
        Ok(eab) => eab,
        Err(e) => {
            warn!("Failed to resolve ACME EAB credentials ({e}), using stub ACME client");
            return Arc::new(StubAcme);
        }
    };

    let account_key_path = std::path::PathBuf::from(&config.acme.account_key_path);

    info!(
        zone_id = %cf.zone_id,
        base_domain = %base_domain,
        directory_url = %directory_url,
        account_key_path = %account_key_path.display(),
        require_existing_account = config.acme.require_existing_account,
        dns_propagation_timeout_secs = config.acme.dns_propagation_timeout_secs,
        dns_poll_interval_secs = config.acme.dns_poll_interval_secs,
        eab_configured = eab.is_some(),
        "Wiring real ACME client with Cloudflare DNS-01"
    );

    let dns: Arc<dyn rouse_relay::dns_challenge::DnsChallengeProvider> =
        Arc::new(rouse_relay::cloudflare_dns::CloudflareDnsProvider::new(
            api_token,
            cf.zone_id.clone(),
            base_domain.clone(),
            config.acme.dns_propagation_timeout_secs,
            config.acme.dns_poll_interval_secs,
        ));

    let mut client = rouse_relay::acme::RealAcmeClient::with_persistent_key(
        directory_url,
        dns,
        base_domain,
        &account_key_path,
        config.acme.require_existing_account,
    );
    if let Some((kid, hmac_key)) = eab {
        client = client.with_external_account_binding(rouse_relay::acme::ExternalAccountBinding {
            kid,
            hmac_key,
        });
    }
    Arc::new(client)
}

/// Build the DNS client from config.
///
/// When Cloudflare credentials are configured, creates a `CloudflareDnsClient` that
/// can manage CNAME records. Falls back to `StubDnsClient` when credentials are missing.
fn build_dns_client(config: &RelayConfig) -> Arc<dyn rouse_relay::dns::DnsClient> {
    let cf = &config.cloudflare;

    if cf.zone_id.is_empty() {
        info!("No cloudflare.zone_id configured, using stub DNS client");
        return Arc::new(rouse_relay::dns::StubDnsClient);
    }

    let api_token = match cf.resolve_api_token() {
        Ok(token) => token,
        Err(e) => {
            warn!("Cloudflare API token not available ({e}), using stub DNS client");
            return Arc::new(rouse_relay::dns::StubDnsClient);
        }
    };

    let base_domain = config.server.resolved_base_domain();

    info!(
        zone_id = %cf.zone_id,
        base_domain = %base_domain,
        "Wiring Cloudflare DNS client for subdomain management"
    );

    Arc::new(rouse_relay::dns::CloudflareDnsClient::new(
        api_token,
        cf.zone_id.clone(),
        base_domain,
    ))
}

/// Build FCM and Firebase Auth clients from config.
///
/// When `firebase.service_account_path` points to a valid service account JSON file,
/// this creates real clients that talk to Google APIs. Otherwise, falls back to stubs.
fn build_service_clients(
    config: &RelayConfig,
) -> (
    Arc<dyn rouse_relay::fcm::FcmClient>,
    Arc<dyn rouse_relay::firebase_auth::FirebaseAuth>,
) {
    let sa_path = &config.firebase.service_account_path;

    // TEST-ONLY: if verify_tokens is explicitly disabled, swap in a Noop
    // Firebase auth that accepts any token. This knob is only ever set in
    // test fixtures; production configs never flip it.
    let firebase_auth_override: Option<Arc<dyn rouse_relay::firebase_auth::FirebaseAuth>> =
        if !config.firebase.verify_tokens {
            warn!(
                "firebase.verify_tokens = false — accepting any Firebase ID token WITHOUT \
                 verification. This is only safe in integration tests. Do NOT enable in \
                 production: it allows anyone to register a device under any UID."
            );
            Some(Arc::new(NoopFirebaseAuth))
        } else {
            None
        };

    if sa_path.is_empty() || !Path::new(sa_path).exists() {
        if sa_path.is_empty() {
            info!("No firebase.service_account_path configured, using stub FCM + Firebase Auth");
        } else {
            warn!(
                path = %sa_path,
                "Service account file not found, using stub FCM + Firebase Auth"
            );
        }
        let firebase_auth = firebase_auth_override.unwrap_or_else(|| Arc::new(StubFirebaseAuth));
        return (Arc::new(StubFcm), firebase_auth);
    }

    // Load service account key
    let sa_key = match rouse_relay::google_auth::ServiceAccountKey::from_file(Path::new(sa_path)) {
        Ok(key) => key,
        Err(e) => {
            error!(path = %sa_path, "Failed to load service account: {e}");
            return (Arc::new(StubFcm), Arc::new(StubFirebaseAuth));
        }
    };

    let project_id = if config.firebase.project_id.is_empty() {
        // Fall back to the project_id in the service account file
        sa_key.project_id.clone()
    } else {
        config.firebase.project_id.clone()
    };

    info!(
        project_id = %project_id,
        "Service account loaded, wiring real FCM + Firebase Auth"
    );

    // Build token provider for FCM
    let auth_manager = rouse_relay::google_auth::fcm_auth_manager(sa_key);

    // FCM base URL: allow override via env var for testing
    let fcm_base_url = std::env::var("FCM_BASE_URL")
        .unwrap_or_else(|_| rouse_relay::fcm::DEFAULT_FCM_BASE_URL.to_string());

    let fcm: Arc<dyn rouse_relay::fcm::FcmClient> = Arc::new(rouse_relay::fcm::RealFcmClient::new(
        fcm_base_url,
        project_id.clone(),
        auth_manager,
    ));

    let firebase_auth: Arc<dyn rouse_relay::firebase_auth::FirebaseAuth> = firebase_auth_override
        .unwrap_or_else(|| {
            Arc::new(rouse_relay::firebase_auth::RealFirebaseAuth::new(
                project_id,
            ))
        });

    (fcm, firebase_auth)
}

/// Build the Firestore client from config.
///
/// When `firebase.service_account_path` points to a valid service account JSON
/// file, this creates a `RealFirestoreClient` that talks to the Firestore REST
/// API. Falls back to `InMemoryFirestore` when no service account is available.
fn build_firestore_client(
    config: &RelayConfig,
) -> Arc<dyn rouse_relay::firestore::FirestoreClient> {
    let sa_path = &config.firebase.service_account_path;

    if sa_path.is_empty() || !Path::new(sa_path).exists() {
        info!("No service account for Firestore, using in-memory store (data lost on restart)");
        return Arc::new(InMemoryFirestore::new());
    }

    let sa_key = match rouse_relay::google_auth::ServiceAccountKey::from_file(Path::new(sa_path)) {
        Ok(key) => key,
        Err(e) => {
            warn!(path = %sa_path, "Failed to load service account for Firestore: {e}, falling back to in-memory");
            return Arc::new(InMemoryFirestore::new());
        }
    };

    let project_id = if config.firebase.project_id.is_empty() {
        sa_key.project_id.clone()
    } else {
        config.firebase.project_id.clone()
    };

    let auth_manager = Arc::new(rouse_relay::google_auth::GoogleAuthManager::new(
        sa_key,
        vec![rouse_relay::firestore_client::FIRESTORE_SCOPE.to_string()],
    ));

    info!(project_id = %project_id, "Using real Firestore REST API client");
    Arc::new(rouse_relay::firestore_client::RealFirestoreClient::new(
        &project_id,
        auth_manager,
    ))
}

// --- Stub implementations for external services ---
// Used as fallbacks when no service account is configured.

/// In-memory Firestore implementation for development/testing.
/// Persists data for the relay's lifetime but not across restarts.
/// Deliberate fallback when no service account is configured; the default is
/// `RealFirestoreClient` (see `build_firestore_client`).
struct InMemoryFirestore {
    /// Each device record with its update time.
    devices: std::sync::Mutex<std::collections::HashMap<String, (DeviceRecord, UpdateTime)>>,
    pending_certs:
        std::sync::Mutex<std::collections::HashMap<String, rouse_relay::firestore::PendingCert>>,
    reservations: std::sync::Mutex<
        std::collections::HashMap<String, rouse_relay::firestore::SubdomainReservation>,
    >,
}

impl InMemoryFirestore {
    fn new() -> Self {
        Self {
            devices: std::sync::Mutex::new(std::collections::HashMap::new()),
            pending_certs: std::sync::Mutex::new(std::collections::HashMap::new()),
            reservations: std::sync::Mutex::new(std::collections::HashMap::new()),
        }
    }

    /// Apply `write` to the stored record of `subdomain` if it exists and,
    /// when `read_at` is given, was last written then; returns its new
    /// update time.
    fn write_device(
        &self,
        subdomain: &str,
        read_at: Option<UpdateTime>,
        write: impl FnOnce(&mut DeviceRecord),
    ) -> Result<UpdateTime, FirestoreError> {
        let mut devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        let (record, at) = devices
            .get_mut(subdomain)
            .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))?;
        if read_at.is_some_and(|read_at| read_at != *at) {
            return Err(FirestoreError::PreconditionFailed(subdomain.to_string()));
        }
        write(record);
        *at = UpdateTime::next(Some(*at));
        Ok(*at)
    }
}

/// A whole-record write of `record` over `stored`: like the real client, it
/// leaves `last_seen` as stored.
fn replace_device_record(stored: &mut DeviceRecord, record: &DeviceRecord) {
    let last_seen = stored.last_seen;
    *stored = record.clone();
    stored.last_seen = last_seen;
}

#[async_trait::async_trait]
impl FirestoreClient for InMemoryFirestore {
    async fn get_device(&self, subdomain: &str) -> Result<DeviceRecord, FirestoreError> {
        Ok(self.get_device_versioned(subdomain).await?.0)
    }

    async fn get_device_versioned(
        &self,
        subdomain: &str,
    ) -> Result<(DeviceRecord, UpdateTime), FirestoreError> {
        let devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        devices
            .get(subdomain)
            .cloned()
            .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))
    }

    async fn find_device_by_uid(
        &self,
        firebase_uid: &str,
    ) -> Result<Option<(String, DeviceRecord)>, FirestoreError> {
        let devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        Ok(devices
            .iter()
            .find(|(_, (r, _))| r.firebase_uid == firebase_uid)
            .map(|(k, (r, _))| (k.clone(), r.clone())))
    }

    async fn find_device_by_thumbprint(
        &self,
        key_thumbprint: &str,
    ) -> Result<Option<(String, DeviceRecord)>, FirestoreError> {
        let devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        Ok(devices
            .iter()
            .find(|(_, (r, _))| r.key_thumbprint.as_deref() == Some(key_thumbprint))
            .map(|(k, (r, _))| (k.clone(), r.clone())))
    }

    async fn create_device(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
    ) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        if devices.contains_key(subdomain) {
            return Err(FirestoreError::AlreadyExists(subdomain.to_string()));
        }
        devices.insert(
            subdomain.to_string(),
            (record.clone(), UpdateTime::next(None)),
        );
        Ok(())
    }

    async fn put_device(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
    ) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        match devices.get_mut(subdomain) {
            Some((stored, at)) => {
                replace_device_record(stored, record);
                *at = UpdateTime::next(Some(*at));
            }
            None => {
                let mut record = record.clone();
                record.last_seen = None;
                devices.insert(subdomain.to_string(), (record, UpdateTime::next(None)));
            }
        }
        Ok(())
    }

    async fn put_device_if(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
        read_at: UpdateTime,
    ) -> Result<UpdateTime, FirestoreError> {
        self.write_device(subdomain, Some(read_at), |stored| {
            replace_device_record(stored, record)
        })
    }

    async fn update_device_fields(
        &self,
        subdomain: &str,
        updates: &[DeviceFieldUpdate],
    ) -> Result<(), FirestoreError> {
        if updates.is_empty() {
            return Err(FirestoreError::EmptyUpdate(subdomain.to_string()));
        }
        self.write_device(subdomain, None, |record| {
            updates.iter().for_each(|u| u.apply(record))
        })?;
        Ok(())
    }

    async fn update_device_fields_if(
        &self,
        subdomain: &str,
        updates: &[DeviceFieldUpdate],
        read_at: UpdateTime,
    ) -> Result<UpdateTime, FirestoreError> {
        if updates.is_empty() {
            return Err(FirestoreError::EmptyUpdate(subdomain.to_string()));
        }
        self.write_device(subdomain, Some(read_at), |record| {
            updates.iter().for_each(|u| u.apply(record))
        })
    }

    async fn set_device_last_seen(
        &self,
        subdomain: &str,
        last_seen: std::time::SystemTime,
    ) -> Result<(), FirestoreError> {
        self.write_device(subdomain, None, |record| record.last_seen = Some(last_seen))?;
        Ok(())
    }

    async fn delete_device(&self, subdomain: &str) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        devices.remove(subdomain);
        Ok(())
    }

    async fn delete_device_if(
        &self,
        subdomain: &str,
        read_at: UpdateTime,
    ) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        match devices.get(subdomain) {
            None => Err(FirestoreError::NotFound(subdomain.to_string())),
            Some((_, at)) if *at != read_at => {
                Err(FirestoreError::PreconditionFailed(subdomain.to_string()))
            }
            Some(_) => {
                devices.remove(subdomain);
                Ok(())
            }
        }
    }

    async fn put_pending_cert(
        &self,
        subdomain: &str,
        pending: &rouse_relay::firestore::PendingCert,
    ) -> Result<(), rouse_relay::firestore::FirestoreError> {
        let mut certs = self.pending_certs.lock().unwrap_or_else(|e| e.into_inner());
        certs.insert(subdomain.to_string(), pending.clone());
        Ok(())
    }

    async fn get_pending_cert(
        &self,
        subdomain: &str,
    ) -> Result<rouse_relay::firestore::PendingCert, rouse_relay::firestore::FirestoreError> {
        let certs = self.pending_certs.lock().unwrap_or_else(|e| e.into_inner());
        certs
            .get(subdomain)
            .cloned()
            .ok_or_else(|| rouse_relay::firestore::FirestoreError::NotFound(subdomain.to_string()))
    }

    async fn delete_pending_cert(
        &self,
        subdomain: &str,
    ) -> Result<(), rouse_relay::firestore::FirestoreError> {
        let mut certs = self.pending_certs.lock().unwrap_or_else(|e| e.into_inner());
        certs.remove(subdomain);
        Ok(())
    }

    async fn list_devices(
        &self,
    ) -> Result<Vec<(String, DeviceRecord, UpdateTime)>, FirestoreError> {
        let devices = self.devices.lock().unwrap_or_else(|e| e.into_inner());
        Ok(devices
            .iter()
            .map(|(k, (r, at))| (k.clone(), r.clone(), *at))
            .collect())
    }

    async fn list_pending_certs(
        &self,
    ) -> Result<
        Vec<(String, rouse_relay::firestore::PendingCert)>,
        rouse_relay::firestore::FirestoreError,
    > {
        let certs = self.pending_certs.lock().unwrap_or_else(|e| e.into_inner());
        Ok(certs.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
    }

    async fn put_reservation(
        &self,
        subdomain: &str,
        reservation: &rouse_relay::firestore::SubdomainReservation,
    ) -> Result<(), rouse_relay::firestore::FirestoreError> {
        let mut map = self.reservations.lock().unwrap_or_else(|e| e.into_inner());
        map.insert(subdomain.to_string(), reservation.clone());
        Ok(())
    }

    async fn get_reservation(
        &self,
        subdomain: &str,
    ) -> Result<rouse_relay::firestore::SubdomainReservation, rouse_relay::firestore::FirestoreError>
    {
        let map = self.reservations.lock().unwrap_or_else(|e| e.into_inner());
        map.get(subdomain)
            .cloned()
            .ok_or_else(|| rouse_relay::firestore::FirestoreError::NotFound(subdomain.to_string()))
    }

    async fn find_reservation_by_uid(
        &self,
        firebase_uid: &str,
    ) -> Result<
        Option<(String, rouse_relay::firestore::SubdomainReservation)>,
        rouse_relay::firestore::FirestoreError,
    > {
        let map = self.reservations.lock().unwrap_or_else(|e| e.into_inner());
        Ok(map
            .iter()
            .find(|(_, r)| r.firebase_uid == firebase_uid)
            .map(|(k, v)| (k.clone(), v.clone())))
    }

    async fn delete_reservation(
        &self,
        subdomain: &str,
    ) -> Result<(), rouse_relay::firestore::FirestoreError> {
        let mut map = self.reservations.lock().unwrap_or_else(|e| e.into_inner());
        map.remove(subdomain);
        Ok(())
    }

    async fn list_reservations(
        &self,
    ) -> Result<
        Vec<(String, rouse_relay::firestore::SubdomainReservation)>,
        rouse_relay::firestore::FirestoreError,
    > {
        let map = self.reservations.lock().unwrap_or_else(|e| e.into_inner());
        Ok(map.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
    }
}

struct StubFcm;

#[async_trait::async_trait]
impl rouse_relay::fcm::FcmClient for StubFcm {
    async fn send_data_message(
        &self,
        _fcm_token: &str,
        _data: &rouse_relay::fcm::FcmData,
        _high_priority: bool,
    ) -> Result<(), rouse_relay::fcm::FcmError> {
        Ok(())
    }
}

struct StubAcme;

#[async_trait::async_trait]
impl rouse_relay::acme::AcmeClient for StubAcme {
    async fn issue_certificate(
        &self,
        _subdomain: &str,
        _csr_der: Option<&[u8]>,
    ) -> Result<rouse_relay::acme::CertificateBundle, rouse_relay::acme::AcmeError> {
        Ok(rouse_relay::acme::CertificateBundle {
            cert_pem: "stub-cert".to_string(),
            private_key_pem: None,
        })
    }
}

struct StubFirebaseAuth;

#[async_trait::async_trait]
impl rouse_relay::firebase_auth::FirebaseAuth for StubFirebaseAuth {
    async fn verify_id_token(
        &self,
        _token: &str,
    ) -> Result<
        rouse_relay::firebase_auth::FirebaseClaims,
        rouse_relay::firebase_auth::FirebaseAuthError,
    > {
        Err(rouse_relay::firebase_auth::FirebaseAuthError::InvalidToken(
            "stub".to_string(),
        ))
    }
}

/// TEST-ONLY Firebase auth that accepts any non-empty token and derives a
/// deterministic `uid` from the token bytes. Selected via the `FirebaseConfig::
/// verify_tokens = false` config knob. See the comment on that field for
/// security notes.
struct NoopFirebaseAuth;

#[async_trait::async_trait]
impl rouse_relay::firebase_auth::FirebaseAuth for NoopFirebaseAuth {
    async fn verify_id_token(
        &self,
        token: &str,
    ) -> Result<
        rouse_relay::firebase_auth::FirebaseClaims,
        rouse_relay::firebase_auth::FirebaseAuthError,
    > {
        if token.is_empty() {
            return Err(rouse_relay::firebase_auth::FirebaseAuthError::InvalidToken(
                "empty token".to_string(),
            ));
        }
        // Derive a deterministic uid so repeated calls with the same token
        // map to the same device record, matching real Firebase behavior.
        Ok(rouse_relay::firebase_auth::FirebaseClaims {
            uid: format!("test-uid-{}", stable_uid_hash(token)),
        })
    }
}

fn stable_uid_hash(token: &str) -> String {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    let mut hasher = DefaultHasher::new();
    token.hash(&mut hasher);
    format!("{:016x}", hasher.finish())
}

/// Parse CLI args into `(config_path, test_admin_port)`. See issue #249.
fn parse_cli_args() -> (String, Option<u16>) {
    let mut config_path = "relay.toml".to_string();
    let mut test_admin_port: Option<u16> = None;

    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    let mut config_set = false;
    while i < args.len() {
        let arg = &args[i];
        if arg == "--test-mode" {
            // Accept `--test-mode <port>` or `--test-mode=<port>`. We
            // deliberately do NOT error on unknown flags after this for
            // forward-compat.
            let port_str = args.get(i + 1).cloned();
            match port_str.as_deref().and_then(|s| s.parse::<u16>().ok()) {
                Some(port) => {
                    test_admin_port = Some(port);
                    i += 2;
                    continue;
                }
                None => {
                    error!("--test-mode requires a port number argument");
                    std::process::exit(2);
                }
            }
        }
        if let Some(value) = arg.strip_prefix("--test-mode=") {
            match value.parse::<u16>() {
                Ok(port) => test_admin_port = Some(port),
                Err(_) => {
                    error!("--test-mode=<port> could not be parsed");
                    std::process::exit(2);
                }
            }
            i += 1;
            continue;
        }
        if !arg.starts_with("--") && !config_set {
            config_path = arg.clone();
            config_set = true;
        }
        i += 1;
    }

    // Env-var fallback so CI can pass TEST_MODE_PORT without touching argv.
    if test_admin_port.is_none() {
        if let Ok(v) = std::env::var("TEST_MODE_PORT") {
            if let Ok(port) = v.parse::<u16>() {
                test_admin_port = Some(port);
            }
        }
    }

    (config_path, test_admin_port)
}

#[cfg(feature = "test-mode")]
async fn start_test_admin_if_enabled(
    port: Option<u16>,
    session_registry: Arc<SessionRegistry>,
    relay_state: Arc<RelayState>,
) -> Option<Arc<rouse_relay::test_mode::TestMetrics>> {
    let port = port?;
    let metrics = Arc::new(rouse_relay::test_mode::TestMetrics::new());
    if let Err(e) = rouse_relay::test_mode::spawn_admin_server(
        port,
        metrics.clone(),
        session_registry,
        relay_state,
    )
    .await
    {
        error!(port, "Failed to start test-mode admin server: {e}");
        std::process::exit(1);
    }
    warn!(
        port,
        "test-mode admin server started — DO NOT ENABLE IN PRODUCTION"
    );
    Some(metrics)
}

#[cfg(not(feature = "test-mode"))]
async fn start_test_admin_if_enabled(
    port: Option<u16>,
    _session_registry: Arc<SessionRegistry>,
    _relay_state: Arc<RelayState>,
) -> Option<()> {
    if port.is_some() {
        warn!(
            "--test-mode / TEST_MODE_PORT set but binary built without the \
             `test-mode` feature; ignoring"
        );
    }
    None
}
