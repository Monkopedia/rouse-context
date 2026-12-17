//! Tests for POST /renew endpoint.

mod test_helpers;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use p256::ecdsa::SigningKey;
use p256::ecdsa::{signature::Signer, Signature};
use p256::pkcs8::EncodePublicKey;
use rouse_relay::api::build_router;
use rouse_relay::firestore::DeviceRecord;
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use test_helpers::*;

fn make_app(
    firestore: Arc<MockFirestore>,
    acme: MockAcme,
    firebase_auth: MockFirebaseAuth,
) -> axum::Router {
    let state = build_test_state_with_ca(
        firestore,
        Arc::new(MockFcm::new()),
        Arc::new(acme),
        Arc::new(firebase_auth),
    );
    build_router(state)
}

/// Generate a real PKCS#10 CSR using rcgen, returning base64-encoded DER.
fn generate_real_csr() -> String {
    let key_pair = rcgen::KeyPair::generate().unwrap();
    let mut params =
        rcgen::CertificateParams::new(vec!["test.rousecontext.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "test.rousecontext.com");
    let csr = params.serialize_request(&key_pair).unwrap();
    BASE64.encode(csr.der())
}

/// Create a test keypair and device record.
fn setup_device() -> (SigningKey, DeviceRecord) {
    let signing_key = SigningKey::random(&mut rand::thread_rng());
    let verifying_key = signing_key.verifying_key();
    let pub_key_der = verifying_key.to_public_key_der().unwrap();
    let pub_key_b64 = BASE64.encode(pub_key_der.as_bytes());

    let record = DeviceRecord {
        fcm_token: "device-fcm".to_string(),
        firebase_uid: "uid-456".to_string(),
        key_thumbprint: None,
        public_key: pub_key_b64,
        key_binding: rouse_relay::firestore::KeyBinding::Bound,
        cert_expires: SystemTime::now() + Duration::from_secs(86400),
        registered_at: SystemTime::now(),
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
    (signing_key, record)
}

/// Sign a keypair renewal proof (`PURPOSE_RENEW`) with the device key.
fn sign_renew_proof(signing_key: &SigningKey, timestamp: i64, nonce: &str) -> String {
    let msg = rouse_relay::keypair_auth::canonical_message(
        rouse_relay::keypair_auth::PURPOSE_RENEW,
        timestamp,
        nonce,
    );
    let sig: Signature = signing_key.sign(&msg);
    BASE64.encode(sig.to_der().as_bytes())
}

fn now_secs() -> i64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64
}

#[tokio::test]
async fn renew_keypair_path_valid_proof_returns_certs() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    // No Firebase token will be supplied at all.
    let auth = MockFirebaseAuth::new();

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let csr_sig: Signature = signing_key.sign(&csr_der);
    let csr_sig_b64 = BASE64.encode(csr_sig.to_der().as_bytes());

    let ts = now_secs();
    let auth_sig = sign_renew_proof(&signing_key, ts, "renew-nonce-1");

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": csr_sig_b64,
                "auth_timestamp": ts,
                "auth_nonce": "renew-nonce-1",
                "auth_signature": auth_sig
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(
        resp.status(),
        200,
        "keypair renewal proof should be accepted"
    );

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["server_cert"].as_str().unwrap(), "renewed-cert");
}

#[tokio::test]
async fn renew_keypair_path_stale_timestamp_returns_403() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new();

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let csr_sig: Signature = signing_key.sign(&csr_der);
    let csr_sig_b64 = BASE64.encode(csr_sig.to_der().as_bytes());

    // Timestamp far outside the replay window.
    let ts = now_secs() - 3600;
    let auth_sig = sign_renew_proof(&signing_key, ts, "renew-nonce-2");

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": csr_sig_b64,
                "auth_timestamp": ts,
                "auth_nonce": "renew-nonce-2",
                "auth_signature": auth_sig
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 403, "stale keypair proof must be rejected");
}

#[tokio::test]
async fn renew_keypair_path_forged_proof_returns_403() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new();

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let csr_sig: Signature = signing_key.sign(&csr_der);
    let csr_sig_b64 = BASE64.encode(csr_sig.to_der().as_bytes());

    // Proof signed by an attacker key, not the device's registered key.
    let attacker = SigningKey::random(&mut rand::thread_rng());
    let ts = now_secs();
    let auth_sig = sign_renew_proof(&attacker, ts, "renew-nonce-3");

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": csr_sig_b64,
                "auth_timestamp": ts,
                "auth_nonce": "renew-nonce-3",
                "auth_signature": auth_sig
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 403, "forged keypair proof must be rejected");
}

#[tokio::test]
async fn renew_firebase_path_valid_signature_returns_certs() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let signature: Signature = signing_key.sign(&csr_der);
    let sig_b64 = BASE64.encode(signature.to_der().as_bytes());

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": sig_b64
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 200);

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    // Server cert comes from mock ACME
    assert_eq!(json["server_cert"].as_str().unwrap(), "renewed-cert");
    // Client cert should be present (signed by relay CA)
    assert!(json["client_cert"]
        .as_str()
        .unwrap()
        .contains("BEGIN CERTIFICATE"));
    // Relay CA cert should be present
    assert!(json["relay_ca_cert"]
        .as_str()
        .unwrap()
        .contains("BEGIN CERTIFICATE"));
}

#[tokio::test]
async fn renew_invalid_signature_returns_403() {
    let (_signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let bad_sig = BASE64.encode(b"not-a-real-signature");

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": bad_sig
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 403);
}

#[tokio::test]
async fn renew_wrong_uid_returns_403() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("cert");
    // Token maps to a different UID than the device record
    let auth = MockFirebaseAuth::new().with_token("valid-token", "wrong-uid");

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let signature: Signature = signing_key.sign(&csr_der);
    let sig_b64 = BASE64.encode(signature.to_der().as_bytes());

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": sig_b64
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 403);

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["error"].as_str().unwrap(), "forbidden");
}

#[tokio::test]
async fn renew_device_not_found_returns_404() {
    let firestore = Arc::new(MockFirestore::new()); // empty
    let acme = MockAcme::new("cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "nonexistent",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": BASE64.encode(b"dummy")
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 404);
}

#[tokio::test]
async fn renew_missing_csr_returns_400() {
    let firestore = Arc::new(MockFirestore::new());
    let acme = MockAcme::new("cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");

    let app = make_app(firestore, acme, auth);

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": "",
                "signature": "dummy"
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 400);
}

#[tokio::test]
async fn renew_missing_signature_returns_400() {
    let firestore = Arc::new(MockFirestore::new());
    let acme = MockAcme::new("cert");
    let auth = MockFirebaseAuth::new();

    let app = make_app(firestore, acme, auth);

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": BASE64.encode(b"some-csr")
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 400);
    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert!(json["message"]
        .as_str()
        .unwrap()
        .to_lowercase()
        .contains("signature"));
}

/// Path A ("mTLS-equivalent"): valid signature over CSR, no Firebase token.
/// The device still holds a valid registered key and re-proves control by
/// signing the new CSR.
#[tokio::test]
async fn renew_signature_only_path_a_returns_certs() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new(); // not used

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let signature: Signature = signing_key.sign(&csr_der);
    let sig_b64 = BASE64.encode(signature.to_der().as_bytes());

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": sig_b64
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 200);

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["server_cert"].as_str().unwrap(), "renewed-cert");
    assert!(json["client_cert"]
        .as_str()
        .unwrap()
        .contains("BEGIN CERTIFICATE"));
    assert!(json["relay_ca_cert"]
        .as_str()
        .unwrap()
        .contains("BEGIN CERTIFICATE"));
}

/// Path A with a bad signature -- no Firebase token to fall back on, so the
/// signature failure surfaces as a 403.
#[tokio::test]
async fn renew_signature_only_with_bad_signature_returns_403() {
    let (_signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("cert");
    let auth = MockFirebaseAuth::new();

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let bad_sig = BASE64.encode(b"not-a-real-signature");

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": bad_sig
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 403);
}

#[tokio::test]
async fn renew_clears_renewal_nudge_sent() {
    let (signing_key, mut record) = setup_device();
    record.renewal_nudge_sent = Some(SystemTime::now());
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");

    let app = make_app(firestore.clone(), acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let signature: Signature = signing_key.sign(&csr_der);
    let sig_b64 = BASE64.encode(signature.to_der().as_bytes());

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": sig_b64
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 200);

    // Check that renewal_nudge_sent was cleared
    let devices = firestore.devices.lock().unwrap();
    let updated = devices.get("brave-falcon").unwrap();
    assert!(updated.renewal_nudge_sent.is_none());
}

/// A successful renewal is a sign of life: it records `last_seen` with a
/// field-level write so the stale-device sweep keeps the device (#787).
#[tokio::test]
async fn renew_records_last_seen() {
    let (signing_key, mut record) = setup_device();
    record.registered_at = SystemTime::now() - Duration::from_secs(200 * 86400);
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");

    let app = make_app(firestore.clone(), acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let signature: Signature = signing_key.sign(&csr_der);
    let sig_b64 = BASE64.encode(signature.to_der().as_bytes());

    let before = SystemTime::now();
    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": sig_b64
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 200);

    let writes = firestore.last_seen_writes.lock().unwrap();
    assert_eq!(writes.len(), 1, "{writes:?}");
    assert_eq!(writes[0].0, "brave-falcon");
    assert!(writes[0].1 >= before);
}

/// #785: when the CA rate-limits issuance, the relay's 429 carries the CA's
/// delay as a standard `Retry-After` header (the client reads only the
/// header), matching the body's `retry_after_secs`.
#[tokio::test]
async fn renew_acme_rate_limited_sends_retry_after_header() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    // MockAcme::rate_limited() reports a 604800 s (7 day) CA backoff.
    let acme = MockAcme::rate_limited();
    let auth = MockFirebaseAuth::new();

    let app = make_app(firestore, acme, auth);

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let csr_sig: Signature = signing_key.sign(&csr_der);
    let csr_sig_b64 = BASE64.encode(csr_sig.to_der().as_bytes());

    let ts = now_secs();
    let auth_sig = sign_renew_proof(&signing_key, ts, "renew-nonce-429");

    let resp = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": csr_sig_b64,
                "auth_timestamp": ts,
                "auth_nonce": "renew-nonce-429",
                "auth_signature": auth_sig
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, resp).await.unwrap();
    assert_eq!(resp.status(), 429);
    assert_eq!(retry_after_header_secs(resp.headers()), 604_800);

    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["error"], "acme_rate_limited");
    assert_eq!(json["retry_after_secs"], 604_800);
}

/// An absurd CA `Retry-After` is capped at one year before it reaches the
/// device, in both the header and the body (#785 review).
#[tokio::test]
async fn renew_acme_rate_limited_caps_absurd_ca_retry_after() {
    let (signing_key, record) = setup_device();
    let firestore = Arc::new(MockFirestore::new().with_device("brave-falcon", record));
    let acme = MockAcme::rate_limited();
    *acme.should_fail.lock().unwrap() = Some(rouse_relay::acme::AcmeError::RateLimited {
        retry_after_secs: u64::MAX,
    });
    let app = make_app(firestore, acme, MockFirebaseAuth::new());

    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let csr_sig: Signature = signing_key.sign(&csr_der);
    let ts = now_secs();
    let req = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "csr": csr_b64,
                "signature": BASE64.encode(csr_sig.to_der().as_bytes()),
                "auth_timestamp": ts,
                "auth_nonce": "renew-nonce-cap",
                "auth_signature": sign_renew_proof(&signing_key, ts, "renew-nonce-cap")
            })
            .to_string(),
        ))
        .unwrap();

    let resp = tower::ServiceExt::oneshot(app, req).await.unwrap();
    assert_eq!(resp.status(), 429);
    assert_eq!(retry_after_header_secs(resp.headers()), 365 * 86_400);
    let body = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["retry_after_secs"], 365 * 86_400);
}

/// Send a Firebase-path renewal for `brave-falcon` signed by `signing_key`.
async fn send_renew(app: axum::Router, signing_key: &SigningKey) -> axum::http::StatusCode {
    let csr_b64 = generate_real_csr();
    let csr_der = BASE64.decode(&csr_b64).unwrap();
    let signature: Signature = signing_key.sign(&csr_der);
    let sig_b64 = BASE64.encode(signature.to_der().as_bytes());

    let req = axum::http::Request::builder()
        .method("POST")
        .uri("/renew")
        .header("content-type", "application/json")
        .body(axum::body::Body::from(
            serde_json::json!({
                "subdomain": "brave-falcon",
                "firebase_token": "valid-token",
                "csr": csr_b64,
                "signature": sig_b64
            })
            .to_string(),
        ))
        .unwrap();
    tower::ServiceExt::oneshot(app, req).await.unwrap().status()
}

/// #620: if the device record cannot be updated, `/renew` must not report
/// success. A 200 here would leave the stale `cert_expires` in Firestore,
/// arming subdomain reclamation on a device that holds a valid cert, and the
/// still-set `renewal_nudge_sent` would suppress any further nudge.
#[tokio::test]
async fn renew_fails_when_device_record_write_keeps_failing() {
    let (signing_key, mut record) = setup_device();
    let nudged_at = SystemTime::now();
    record.renewal_nudge_sent = Some(nudged_at);
    let stale_expiry = record.cert_expires;
    let firestore = Arc::new(
        MockFirestore::new()
            .with_device("brave-falcon", record)
            .with_device_write_failures(u32::MAX),
    );
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");
    let app = make_app(firestore.clone(), acme, auth);

    let status = send_renew(app, &signing_key).await;

    assert!(
        status.is_server_error(),
        "renew must not return success when the record write fails, got {status}"
    );
    assert!(
        *firestore.device_write_attempts.lock().unwrap() > 1,
        "a transient write failure should be retried before giving up"
    );
    let devices = firestore.devices.lock().unwrap();
    let stored = devices.get("brave-falcon").unwrap();
    assert_eq!(stored.cert_expires, stale_expiry);
    assert_eq!(stored.renewal_nudge_sent, Some(nudged_at));
}

/// #620: a single transient write failure is absorbed by the retry, so the
/// device gets its certs and the record reflects the renewal.
#[tokio::test]
async fn renew_retries_transient_device_record_write_failure() {
    let (signing_key, mut record) = setup_device();
    record.renewal_nudge_sent = Some(SystemTime::now());
    let firestore = Arc::new(
        MockFirestore::new()
            .with_device("brave-falcon", record)
            .with_device_write_failures(1),
    );
    let acme = MockAcme::new("renewed-cert");
    let auth = MockFirebaseAuth::new().with_token("valid-token", "uid-456");
    let app = make_app(firestore.clone(), acme, auth);

    let status = send_renew(app, &signing_key).await;

    assert_eq!(status, 200);
    assert_eq!(*firestore.device_write_attempts.lock().unwrap(), 2);
    let devices = firestore.devices.lock().unwrap();
    let stored = devices.get("brave-falcon").unwrap();
    assert!(stored.renewal_nudge_sent.is_none());
    assert!(stored.cert_expires > SystemTime::now() + Duration::from_secs(80 * 86400));
}
