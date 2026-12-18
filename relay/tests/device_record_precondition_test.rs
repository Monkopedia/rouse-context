//! Device writes based on an earlier read must not land over a newer record
//! (#945).
//!
//! Each test lands a second write between a writer's read of the record and
//! its own write (or, for the cache test, between its write and its cache
//! update), using the mocks' one-shot gates, then checks what Firestore and
//! the secrets cache hold. No sleeps: every step waits on a signal.

mod test_helpers;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use p256::ecdsa::{signature::Signer, Signature, SigningKey};
use p256::pkcs8::EncodePublicKey;
use rouse_relay::api::ws::DeviceIdentity;
use rouse_relay::api::{build_router, AppState};
use rouse_relay::firestore::{DeviceFieldUpdate, DeviceRecord, FirestoreClient, KeyBinding};
use rouse_relay::maintenance::{run_maintenance_once, MaintenanceConfig, MaintenanceReport};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use test_helpers::*;

const SUB: &str = "brave-falcon";
const UID: &str = "uid-945";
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

/// `/rotate-secret` for [`SUB`]; returns the response's secrets map.
async fn rotate(
    state: &Arc<AppState>,
    integrations: &[&str],
    rotate_all: bool,
) -> HashMap<String, String> {
    let router = build_router(state.clone()).layer(axum::Extension(DeviceIdentity {
        subdomain: SUB.to_string(),
    }));
    let (status, json) = post(
        router,
        "/rotate-secret",
        serde_json::json!({ "integrations": integrations, "rotate_all": rotate_all }),
    )
    .await;
    assert_eq!(status, 200, "rotate failed: {json}");
    serde_json::from_value(json["secrets"].clone()).unwrap()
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

/// The secrets cache entry for [`SUB`] must equal what Firestore holds.
async fn assert_cache_matches_firestore(app: &Arc<AppState>, firestore: &MockFirestore) {
    let stored = firestore.get_device(SUB).await.unwrap();
    let cached = app
        .relay_state
        .get_secrets_cache(SUB)
        .expect("the rotate must leave a cache entry");
    let mut cached_valid = cached.valid.clone();
    let mut stored_valid = stored.valid_secrets.clone();
    cached_valid.sort();
    stored_valid.sort();
    assert_eq!(
        cached_valid, stored_valid,
        "cached valid secrets differ from Firestore"
    );
    let mut cached_stale = cached.stale.clone();
    let mut stored_stale = stored.throttle_exempt_secrets();
    cached_stale.sort();
    stored_stale.sort();
    assert_eq!(
        cached_stale, stored_stale,
        "cached stale secrets differ from Firestore"
    );
}

/// Two rotates for one device read the same record. The one that writes
/// second must build on the first one's result, so no secret the first one
/// handed out disappears from the record without becoming stale.
#[tokio::test]
async fn rotate_write_builds_on_concurrent_rotate() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let firestore =
        Arc::new(MockFirestore::new().with_device(SUB, device(&key, SystemTime::now() + 60 * DAY)));
    let app = state(firestore.clone());
    let (reached, release) = firestore.arm_device_write_gate();

    // A: "Generate new address" for health. Held after its read.
    let a_app = app.clone();
    let a = tokio::spawn(async move { rotate(&a_app, &["health"], true).await });
    reached
        .await
        .expect("rotate A never wrote the device record");

    // B: enables notes, and commits first.
    let b = rotate(&app, &["health", "notes"], false).await;
    let notes = b["notes"].clone();

    release.send(()).unwrap();
    let a = a.await.unwrap();

    let stored = firestore.get_device(SUB).await.unwrap();
    assert_eq!(
        stored.integration_secrets, a,
        "A's response is the final map"
    );
    assert!(
        stored.throttle_exempt_secrets().contains(&notes),
        "rotate A dropped B's notes secret {notes} without retiring it: {stored:?}"
    );
    assert_cache_matches_firestore(&app, &firestore).await;
}

/// Rotate A commits, then rotate B reads A's result, commits and caches. If
/// A updates the cache only after that, it must not replace B's newer entry.
#[tokio::test]
async fn rotate_cache_update_keeps_newer_concurrent_rotate() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let firestore =
        Arc::new(MockFirestore::new().with_device(SUB, device(&key, SystemTime::now() + 60 * DAY)));
    let app = state(firestore.clone());
    let (committed, release) = firestore.arm_device_write_committed_gate();

    // A: disables everything. Held after its write, before its cache update.
    let a_app = app.clone();
    let a = tokio::spawn(async move { rotate(&a_app, &[], false).await });
    committed
        .await
        .expect("rotate A never wrote the device record");

    // B: re-enables health on top of A's record.
    rotate(&app, &["health"], false).await;
    assert!(!firestore
        .get_device(SUB)
        .await
        .unwrap()
        .valid_secrets
        .is_empty());

    release.send(()).unwrap();
    a.await.unwrap();

    assert_cache_matches_firestore(&app, &firestore).await;
}

/// Re-registration onto the existing subdomain reads the record, then
/// rewrites it. A renewal that commits in between must keep its new expiry.
#[tokio::test]
async fn reregister_write_keeps_concurrent_renewal() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let firestore =
        Arc::new(MockFirestore::new().with_device(SUB, device(&key, SystemTime::now() + 3 * DAY)));
    let app = state(firestore.clone());
    let (reached, release) = firestore.arm_device_write_gate();

    let sig: Signature = key.sign(TOKEN.as_bytes());
    let reg_app = app.clone();
    let registration = tokio::spawn(async move {
        post(
            build_router(reg_app),
            "/register",
            serde_json::json!({
                "firebase_token": TOKEN,
                "fcm_token": "new-fcm-tok",
                "signature": BASE64.encode(sig.to_der().as_bytes()),
                "integrations": ["health"],
            }),
        )
        .await
    });

    reached
        .await
        .expect("/register never wrote the device record");
    assert_eq!(renew(&app, &key).await, 200);
    let after_renew = firestore.get_device(SUB).await.unwrap();
    assert!(after_renew.cert_expires > SystemTime::now() + 80 * DAY);
    release.send(()).unwrap();
    let (status, json) = registration.await.unwrap();
    assert_eq!(status, 200, "register failed: {json}");
    assert_eq!(json["subdomain"], SUB);

    let stored = firestore.get_device(SUB).await.unwrap();
    assert_eq!(
        stored.cert_expires, after_renew.cert_expires,
        "the re-registration reverted the renewed expiry"
    );
    assert_eq!(
        stored.fcm_token, "new-fcm-tok",
        "the re-registration applies"
    );
    assert_eq!(
        stored.integration_secrets,
        serde_json::from_value::<HashMap<String, String>>(json["secrets"].clone()).unwrap()
    );
}

/// Run one maintenance pass with `dns` and `firestore`; the pass's DNS
/// deletion is gated by the caller.
fn spawn_maintenance(
    firestore: &Arc<MockFirestore>,
    dns: &Arc<MockDns>,
) -> tokio::task::JoinHandle<MaintenanceReport> {
    let fs: Arc<dyn FirestoreClient> = firestore.clone();
    let fcm: Arc<dyn rouse_relay::fcm::FcmClient> = Arc::new(MockFcm::new());
    let up: Arc<dyn rouse_relay::unifiedpush::UnifiedPushClient> = Arc::new(MockUnifiedPush::new());
    let acme: Arc<dyn rouse_relay::acme::AcmeClient> = Arc::new(MockAcme::new("c"));
    let dns: Arc<dyn rouse_relay::dns::DnsClient> = dns.clone();
    let config = MaintenanceConfig {
        interval: Duration::from_secs(1),
        cert_expiry_nudge_days: 7,
        subdomain_reclaim_days: 180,
        stale_device_sweep_days: 180,
        relay_hostname: "relay.rousecontext.com".to_string(),
    };
    tokio::spawn(async move { run_maintenance_once(&config, &fs, &fcm, &up, &acme, &dns).await })
}

/// The stale sweep decides from the `list_devices` snapshot. A device that
/// checks in after the list must not be deleted.
#[tokio::test]
async fn stale_sweep_skips_device_that_checked_in() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let mut record = device(&key, SystemTime::now() + 60 * DAY);
    record.registered_at = SystemTime::now() - 200 * DAY;
    let firestore = Arc::new(MockFirestore::new().with_device(SUB, record));
    let dns = Arc::new(MockDns::new());
    let (reached, release) = dns.arm_delete_gate();

    let maintenance = spawn_maintenance(&firestore, &dns);
    reached.await.expect("the stale sweep never started");
    firestore
        .set_device_last_seen(SUB, SystemTime::now())
        .await
        .unwrap();
    release.send(()).unwrap();
    let report = maintenance.await.unwrap();

    assert!(
        firestore.get_device(SUB).await.is_ok(),
        "the sweep deleted a device that checked in after the list"
    );
    assert_eq!(report.stale_devices_swept, 0);
}

/// Reclamation decides from the `list_devices` snapshot. A device that
/// renews after the list must not be deleted.
#[tokio::test]
async fn reclaim_skips_device_that_renewed() {
    let key = SigningKey::random(&mut rand::thread_rng());
    let firestore = Arc::new(
        MockFirestore::new().with_device(SUB, device(&key, SystemTime::now() - 200 * DAY)),
    );
    let dns = Arc::new(MockDns::new());
    let (reached, release) = dns.arm_delete_gate();

    let maintenance = spawn_maintenance(&firestore, &dns);
    reached.await.expect("reclamation never started");
    // The write `/renew` makes.
    firestore
        .update_device_fields(
            SUB,
            &[
                DeviceFieldUpdate::CertExpires(SystemTime::now() + 90 * DAY),
                DeviceFieldUpdate::RenewalNudgeSent(None),
            ],
        )
        .await
        .unwrap();
    release.send(()).unwrap();
    let report = maintenance.await.unwrap();

    assert!(
        firestore.get_device(SUB).await.is_ok(),
        "reclamation deleted a device that renewed after the list"
    );
    assert_eq!(report.subdomains_reclaimed, 0);
}
