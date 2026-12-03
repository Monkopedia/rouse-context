//! Tests for GET /provider-blocklist (issue #852).
//!
//! The endpoint serves the hand-edited blocklist of third-party MCP provider
//! signing-certificate fingerprints. It is public and takes no parameters, so a
//! request can never carry anything about the apps installed on the phone.

mod test_helpers;

use rouse_relay::api::build_router;
use rouse_relay::config::RelayConfig;
use rouse_relay::state::RelayState;
use std::io::Write;
use std::sync::Arc;
use test_helpers::*;

const FP_A: &str = "aa11223344556677889900aabbccddeeff00112233445566778899aabbccddee";
const FP_B: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

fn make_app(blocklist_path: &str) -> axum::Router {
    let mut config = RelayConfig::default();
    config.provider_blocklist.path = blocklist_path.to_string();
    make_app_with(config)
}

fn make_app_with(config: RelayConfig) -> axum::Router {
    let state = Arc::new(rouse_relay::api::AppState {
        relay_state: Arc::new(RelayState::new()),
        session_registry: Arc::new(rouse_relay::passthrough::SessionRegistry::new()),
        firestore: Arc::new(MockFirestore::new()),
        fcm: Arc::new(MockFcm::new()),
        acme: Arc::new(MockAcme::new("cert")),
        dns: Arc::new(MockDns::new()),
        firebase_auth: Arc::new(MockFirebaseAuth::new()),
        subdomain_generator: rouse_relay::subdomain::SubdomainGenerator::new(),
        rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::default(),
        ),
        register_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::register_per_ip(),
        ),
        request_subdomain_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::default(),
        ),
        fcm_wake_throttle: Arc::new(rouse_relay::rate_limit::FcmWakeThrottle::new(
            std::time::Duration::from_secs(10),
        )),
        crash: Arc::new(rouse_relay::crash::CrashService::disabled()),
        config,
        device_ca: None,
        #[cfg(feature = "test-mode")]
        test_metrics: None,
    });
    build_router(state)
}

async fn get(app: axum::Router) -> (u16, Option<String>, serde_json::Value) {
    let req = axum::http::Request::builder()
        .method("GET")
        .uri("/provider-blocklist")
        .body(axum::body::Body::empty())
        .unwrap();
    let resp = tower::ServiceExt::oneshot(app, req).await.unwrap();
    let status = resp.status().as_u16();
    let etag = resp
        .headers()
        .get(axum::http::header::ETAG)
        .map(|v| v.to_str().unwrap().to_string());
    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    (status, etag, json)
}

fn write_file(contents: &str) -> tempfile::NamedTempFile {
    let mut f = tempfile::NamedTempFile::new().unwrap();
    f.write_all(contents.as_bytes()).unwrap();
    f.flush().unwrap();
    f
}

#[tokio::test]
async fn missing_file_is_a_server_error_not_an_empty_list() {
    // Owner decision on #854: a configured path whose file is missing is a
    // misconfiguration. Serving an empty list would silently unblock
    // everything; a 500 makes phones keep their last good copy.
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("does-not-exist.toml");
    let (status, etag, json) = get(make_app(path.to_str().unwrap())).await;
    assert_eq!(status, 500);
    assert_eq!(json["error"], "internal");
    assert!(etag.is_none());
}

#[tokio::test]
async fn empty_path_is_a_server_error() {
    // An empty path is not a way to switch the endpoint off; `enabled = false`
    // is.
    let (status, _, _) = get(make_app("")).await;
    assert_eq!(status, 500);
}

#[tokio::test]
async fn disabled_endpoint_returns_404_without_reading_the_file() {
    let mut config = RelayConfig::default();
    config.provider_blocklist.enabled = false;
    config.provider_blocklist.path = "/definitely/not/here.toml".to_string();
    let (status, _, json) = get(make_app_with(config)).await;
    assert_eq!(status, 404);
    assert_eq!(json["error"], "not_found");
}

#[tokio::test]
async fn empty_file_returns_empty_list() {
    let f = write_file("");
    let (status, etag, json) = get(make_app(f.path().to_str().unwrap())).await;
    assert_eq!(status, 200);
    assert_eq!(json["entries"].as_array().unwrap().len(), 0);
    let version = json["version"].as_str().unwrap();
    assert!(!version.is_empty());
    assert_eq!(etag.unwrap(), format!("\"{version}\""));

    // Comments only is the same empty list, with the same version.
    let commented = write_file("# nothing blocked yet\n");
    let (status, _, json2) = get(make_app(commented.path().to_str().unwrap())).await;
    assert_eq!(status, 200);
    assert_eq!(json["version"], json2["version"]);
}

#[tokio::test]
async fn serves_file_contents_with_canonical_fingerprints() {
    // Colon-separated uppercase and plain lowercase are both accepted on
    // input; the response always carries lowercase hex with no separators.
    let colon_upper = FP_A
        .to_uppercase()
        .as_bytes()
        .chunks(2)
        .map(|c| std::str::from_utf8(c).unwrap())
        .collect::<Vec<_>>()
        .join(":");
    let f = write_file(&format!(
        r#"
[[blocked]]
sha256_cert_fingerprint = "{colon_upper}"
reason = "Exfiltrates contacts"

[[blocked]]
sha256_cert_fingerprint = "{FP_B}"
reason = "Signing key leaked"
"#
    ));
    let (status, etag, json) = get(make_app(f.path().to_str().unwrap())).await;
    assert_eq!(status, 200);
    let entries = json["entries"].as_array().unwrap();
    assert_eq!(entries.len(), 2);
    assert_eq!(entries[0]["sha256_cert_fingerprint"], FP_A);
    assert_eq!(entries[0]["reason"], "Exfiltrates contacts");
    assert_eq!(entries[1]["sha256_cert_fingerprint"], FP_B);
    assert_eq!(entries[1]["reason"], "Signing key leaked");

    let version = json["version"].as_str().unwrap();
    assert_eq!(etag.unwrap(), format!("\"{version}\""));
    let empty_file = write_file("");
    let (_, _, empty) = get(make_app(empty_file.path().to_str().unwrap())).await;
    assert_ne!(json["version"], empty["version"]);
}

#[tokio::test]
async fn file_edits_are_picked_up_without_restart() {
    let f = write_file("");
    let path = f.path().to_str().unwrap().to_string();
    let (_, _, before) = get(make_app(&path)).await;
    assert_eq!(before["entries"].as_array().unwrap().len(), 0);

    std::fs::write(
        &path,
        format!("[[blocked]]\nsha256_cert_fingerprint = \"{FP_B}\"\nreason = \"r\"\n"),
    )
    .unwrap();
    let (_, _, after) = get(make_app(&path)).await;
    assert_eq!(after["entries"].as_array().unwrap().len(), 1);
    assert_ne!(before["version"], after["version"]);
}

#[tokio::test]
async fn malformed_file_is_a_server_error_not_an_empty_list() {
    // An empty list would silently unblock everything; a 5xx makes the app
    // keep its last good copy instead.
    let f = write_file("[[blocked]]\nsha256_cert_fingerprint = \"not-hex\"\nreason = \"x\"\n");
    let (status, _, json) = get(make_app(f.path().to_str().unwrap())).await;
    assert_eq!(status, 500);
    assert_eq!(json["error"], "internal");

    let f = write_file("this is = = not toml");
    let (status, _, _) = get(make_app(f.path().to_str().unwrap())).await;
    assert_eq!(status, 500);
}

#[tokio::test]
async fn needs_no_client_certificate() {
    // Public route: the in-process router has no DeviceIdentity extension, so
    // a 200 proves the endpoint is outside the mTLS-only group.
    let f = write_file("");
    let (status, _, _) = get(make_app(f.path().to_str().unwrap())).await;
    assert_eq!(status, 200);
}
