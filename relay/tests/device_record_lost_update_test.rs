//! Writers of the device record must not revert fields they did not change
//! (#943).
//!
//! Each test lands a real `/rotate-secret` (or `/renew`) between another
//! writer's read of the record and its write, using the mock's one-shot
//! device-write gate, then checks that Firestore still holds what the
//! interleaved request wrote. No sleeps: every step waits on a signal.

mod test_helpers;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use p256::ecdsa::{signature::Signer, Signature, SigningKey};
use p256::pkcs8::EncodePublicKey;
use rouse_relay::api::ws::DeviceIdentity;
use rouse_relay::api::{build_router, AppState};
use rouse_relay::firestore::{DeviceRecord, FirestoreClient, KeyBinding};
use rouse_relay::maintenance::{run_maintenance_once, MaintenanceConfig};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use test_helpers::*;

const SUB: &str = "brave-falcon";
const UID: &str = "uid-943";
const TOKEN: &str = "valid-token";
const DAY: Duration = Duration::from_secs(86400);

/// A bound device with one live integration secret, `brave-health`.
fn device(key: &SigningKey, cert_expires: SystemTime) -> DeviceRecord {
    let public_key = BASE64.encode(key.verifying_key().to_public_key_der().unwrap().as_bytes());
    DeviceRecord {
        fcm_token: "fcm-tok".to_string(),
        firebase_uid: UID.to_string(),
        key_thumbprint: None,
        public_key,
        key_binding: KeyBinding::Bound,
        cert_expires,
        registered_at: SystemTime::now(),
        last_seen: None,
        last_rotation: None,
        renewal_nudge_sent: None,
        secret_prefix: None,
        push_kind: Default::default(),
        push_endpoint: String::new(),
        valid_secrets: vec!["brave-health".to_string()],
        integration_secrets: HashMap::from([("health".to_string(), "brave-health".to_string())]),
        retired_secrets: HashMap::new(),
        stale_secrets: Vec::new(),
    }
}

fn state(firestore: Arc<MockFirestore>) -> Arc<AppState> {
    build_test_state_with_ca(
        firestore,
        Arc::new(MockFcm::new()),
        Arc::new(MockAcme::new("renewed-cert")),
        Arc::new(MockFirebaseAuth::new().with_token(TOKEN, UID)),
    )
}

async fn post(
    router: axum::Router,
    uri: &str,
    body: serde_json::Value,
) -> (u16, serde_json::Value) {
    let req = axum::http::Request::builder()
        .method("POST")
        .uri(uri)
        .header("content-type", "application/json")
        .body(axum::body::Body::from(body.to_string()))
        .unwrap();
    let resp = tower::ServiceExt::oneshot(router, req).await.unwrap();
    let status = resp.status().as_u16();
    let bytes = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
        .await
        .unwrap();
    let json = serde_json::from_slice(&bytes).unwrap_or(serde_json::Value::Null);
    (status, json)
}

/// Disable every integration of [`SUB`] through the real `/rotate-secret`.
async fn rotate_to_empty(state: &Arc<AppState>) {
    let router = build_router(state.clone()).layer(axum::Extension(DeviceIdentity {
        subdomain: SUB.to_string(),
    }));
    let (status, json) = post(
        router,
        "/rotate-secret",
        serde_json::json!({ "integrations": [] }),
    )
    .await;
    assert_eq!(status, 200, "rotate failed: {json}");
}

/// Renew [`SUB`]'s certs through the real `/renew`, signed by `key`.
async fn renew(state: &Arc<AppState>, key: &SigningKey) -> u16 {
    let key_pair = rcgen::KeyPair::generate().unwrap();
    let params = rcgen::CertificateParams::new(vec!["x.rousecontext.com".to_string()]).unwrap();
    let csr = params.serialize_request(&key_pair).unwrap().der().to_vec();
    let sig: Signature = key.sign(&csr);
    post(
        build_router(state.clone()),
        "/renew",
        serde_json::json!({
            "subdomain": SUB,
            "firebase_token": TOKEN,
            "csr": BASE64.encode(&csr),
            "signature": BASE64.encode(sig.to_der().as_bytes()),
        }),
    )
    .await
    .0
}

/// The secret-bearing fields of a record, for comparing whole secret state.
#[derive(Debug, PartialEq)]
struct Secrets {
    valid: Vec<String>,
    integration: HashMap<String, String>,
    retired: HashMap<String, String>,
    stale: Vec<String>,
}

fn secrets_of(r: &DeviceRecord) -> Secrets {
    Secrets {
        valid: r.valid_secrets.clone(),
        integration: r.integration_secrets.clone(),
        retired: r.retired_secrets.clone(),
        stale: r.stale_secrets.clone(),
    }
}

/// The maintenance renewal nudge reads the record (via `list_devices`),
/// awaits the push, then writes. A rotate that commits in between must
/// survive the nudge's write.
#[tokio::test]
async fn nudge_write_keeps_concurrent_rotate() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let firestore =
        Arc::new(MockFirestore::new().with_device(SUB, device(&key, SystemTime::now() + 3 * DAY)));
    let app = state(firestore.clone());
    let (reached, release) = firestore.arm_device_write_gate();

    let fs: Arc<dyn FirestoreClient> = firestore.clone();
    let fcm: Arc<dyn rouse_relay::fcm::FcmClient> = Arc::new(MockFcm::new());
    let up: Arc<dyn rouse_relay::unifiedpush::UnifiedPushClient> = Arc::new(MockUnifiedPush::new());
    let acme: Arc<dyn rouse_relay::acme::AcmeClient> = Arc::new(MockAcme::new("c"));
    let dns: Arc<dyn rouse_relay::dns::DnsClient> = Arc::new(MockDns::new());
    let config = MaintenanceConfig {
        interval: Duration::from_secs(1),
        cert_expiry_nudge_days: 7,
        subdomain_reclaim_days: 180,
        stale_device_sweep_days: 180,
        relay_hostname: "relay.rousecontext.com".to_string(),
    };
    let maintenance =
        tokio::spawn(
            async move { run_maintenance_once(&config, &fs, &fcm, &up, &acme, &dns).await },
        );

    // The nudge has its snapshot and is about to write.
    reached.await.expect("nudge never wrote the device record");
    rotate_to_empty(&app).await;
    let after_rotate = firestore.get_device(SUB).await.unwrap();
    assert!(after_rotate.valid_secrets.is_empty());
    release.send(()).unwrap();
    let report = maintenance.await.unwrap();
    assert_eq!(report.nudges_sent, 1);

    let stored = firestore.get_device(SUB).await.unwrap();
    assert_eq!(
        secrets_of(&stored),
        secrets_of(&after_rotate),
        "the nudge write reverted the rotate's secrets"
    );
    assert!(
        stored.renewal_nudge_sent.is_some(),
        "the nudge must still be recorded"
    );
}

/// `/renew` reads the record and writes it back with the new expiry. A rotate
/// that commits in between must survive the renewal's write.
#[tokio::test]
async fn renew_write_keeps_concurrent_rotate() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let mut record = device(&key, SystemTime::now() + 3 * DAY);
    record.renewal_nudge_sent = Some(SystemTime::now() - DAY);
    let firestore = Arc::new(MockFirestore::new().with_device(SUB, record));
    let app = state(firestore.clone());
    let (reached, release) = firestore.arm_device_write_gate();

    let renew_app = app.clone();
    let renew_key = key.clone();
    let renewal = tokio::spawn(async move { renew(&renew_app, &renew_key).await });

    reached.await.expect("renew never wrote the device record");
    rotate_to_empty(&app).await;
    let after_rotate = firestore.get_device(SUB).await.unwrap();
    release.send(()).unwrap();
    assert_eq!(renewal.await.unwrap(), 200);

    let stored = firestore.get_device(SUB).await.unwrap();
    assert_eq!(
        secrets_of(&stored),
        secrets_of(&after_rotate),
        "the renewal write reverted the rotate's secrets"
    );
    assert!(stored.cert_expires > SystemTime::now() + 80 * DAY);
    assert!(stored.renewal_nudge_sent.is_none());
}

/// `/register/certs` reads the record, issues certs, then writes the bound
/// key and expiry. A rotate that commits in between must survive.
#[tokio::test]
async fn register_certs_write_keeps_concurrent_rotate() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let mut record = device(&key, SystemTime::UNIX_EPOCH);
    record.public_key = String::new();
    record.key_binding = KeyBinding::AwaitingFirstKey;
    let firestore = Arc::new(MockFirestore::new().with_device(SUB, record));
    let app = state(firestore.clone());
    let (reached, release) = firestore.arm_device_write_gate();

    let certs_app = app.clone();
    let certs = tokio::spawn(async move {
        let key_pair = rcgen::KeyPair::generate().unwrap();
        let params = rcgen::CertificateParams::new(vec!["x.rousecontext.com".to_string()]).unwrap();
        let csr = params.serialize_request(&key_pair).unwrap().der().to_vec();
        post(
            build_router(certs_app),
            "/register/certs",
            serde_json::json!({ "firebase_token": TOKEN, "csr": BASE64.encode(&csr) }),
        )
        .await
    });

    reached
        .await
        .expect("/register/certs never wrote the device record");
    rotate_to_empty(&app).await;
    let after_rotate = firestore.get_device(SUB).await.unwrap();
    release.send(()).unwrap();
    let (status, json) = certs.await.unwrap();
    assert_eq!(status, 200, "register/certs failed: {json}");

    let stored = firestore.get_device(SUB).await.unwrap();
    assert_eq!(
        secrets_of(&stored),
        secrets_of(&after_rotate),
        "the register/certs write reverted the rotate's secrets"
    );
    assert_eq!(stored.key_binding, KeyBinding::Bound);
    assert!(!stored.public_key.is_empty());
}

/// The reverse direction: `/rotate-secret` reads the record, then writes. A
/// renewal that commits in between must keep its new expiry and its cleared
/// nudge marker, or the maintenance sweep acts on the stale expiry.
#[tokio::test]
async fn rotate_write_keeps_concurrent_renewal() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let mut record = device(&key, SystemTime::now() + 3 * DAY);
    record.renewal_nudge_sent = Some(SystemTime::now() - DAY);
    let firestore = Arc::new(MockFirestore::new().with_device(SUB, record));
    let app = state(firestore.clone());
    let (reached, release) = firestore.arm_device_write_gate();

    let rotate_app = app.clone();
    let rotation = tokio::spawn(async move { rotate_to_empty(&rotate_app).await });

    reached.await.expect("rotate never wrote the device record");
    assert_eq!(renew(&app, &key).await, 200);
    let after_renew = firestore.get_device(SUB).await.unwrap();
    release.send(()).unwrap();
    rotation.await.unwrap();

    let stored = firestore.get_device(SUB).await.unwrap();
    assert_eq!(
        stored.cert_expires, after_renew.cert_expires,
        "the rotate write reverted the renewed expiry"
    );
    assert!(
        stored.renewal_nudge_sent.is_none(),
        "the rotate write restored the nudge marker"
    );
    assert!(stored.valid_secrets.is_empty(), "the rotate still applies");
}
