//! Issue #841: `/register` retries must complete when the ACME server
//! hands back an authorization from an earlier, interrupted attempt.
//!
//! GTS reuses an account's existing authorization for the same identifier
//! on a new order. If the first attempt already answered the challenge
//! (and was then cancelled, see #829), the reused challenge is no longer
//! `pending`, and POSTing to it again fails with
//! `"Only \"pending\" challenges may be validated"`. These tests drive
//! `RealAcmeClient` against a small stateful mock ACME server that models
//! that reuse and assert the client reads authorization/challenge status
//! before acting on it.

use async_trait::async_trait;
use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, head, post};
use axum::Router;
use base64::Engine as _;
use rouse_relay::acme::{AcmeClient, RealAcmeClient};
use rouse_relay::dns_challenge::{DnsChallengeProvider, DnsError, TxtHandle};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;

/// Server-side state of one authorization.
#[derive(Clone, Debug)]
struct Authz {
    status: String,
    chall_status: String,
    /// While the challenge is `processing`, the number of further authz
    /// fetches that still report `processing` before it flips to `valid`.
    processing_polls_left: u32,
}

impl Authz {
    fn new(status: &str, chall_status: &str) -> Self {
        Self {
            status: status.to_string(),
            chall_status: chall_status.to_string(),
            processing_polls_left: 0,
        }
    }
}

#[derive(Debug)]
struct Order {
    authz_id: u32,
    finalized: bool,
    /// CSR submitted at finalize; the cert is issued for its key.
    csr: Option<Vec<u8>>,
}

#[derive(Default)]
struct Inner {
    /// Authz id handed out on the n-th `newOrder`. GTS-style reuse: an id
    /// listed here is handed out again unless it has been deactivated, in
    /// which case a fresh pending authz is created instead.
    order_authz: Vec<u32>,
    authz: HashMap<u32, Authz>,
    orders: HashMap<u32, Order>,
    /// If set, every new order was already finalized by an earlier attempt:
    /// `newOrder` returns it with this status (`valid` or `processing`), it
    /// reads `valid` afterwards, and it serves this cert.
    preexisting_order: Option<(&'static str, String)>,
    /// The challenge POST loses a race: the validation it asks for is
    /// already under way (and succeeds), but the POST itself gets the
    /// "Only pending" 400.
    chall_race: bool,
    /// Our own challenge answer fails validation.
    chall_fails: bool,
    /// Deactivation is accepted but has no effect; the authz keeps being
    /// reused.
    ignore_deactivate: bool,
    calls: Vec<String>,
}

#[derive(Clone)]
struct Mock {
    base_url: String,
    inner: Arc<Mutex<Inner>>,
}

impl Mock {
    fn calls(&self) -> Vec<String> {
        self.inner.lock().unwrap().calls.clone()
    }
    fn count(&self, prefix: &str) -> usize {
        self.calls()
            .iter()
            .filter(|c| c.starts_with(prefix))
            .count()
    }
    fn count_exact(&self, call: &str) -> usize {
        self.calls().iter().filter(|c| *c == call).count()
    }
}

fn nonce_headers() -> HeaderMap {
    let mut h = HeaderMap::new();
    h.insert("replay-nonce", "n".parse().unwrap());
    h
}

/// Decode the JWS payload of a POST body. Empty string for POST-as-GET.
fn jws_payload(body: &[u8]) -> String {
    let outer: serde_json::Value = serde_json::from_slice(body).expect("JWS body");
    let p = outer["payload"].as_str().unwrap_or("");
    String::from_utf8(
        base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(p)
            .expect("payload b64"),
    )
    .unwrap()
}

fn authz_json(base: &str, id: u32, a: &Authz) -> serde_json::Value {
    serde_json::json!({
        "status": a.status,
        "identifier": {"type": "dns", "value": "sub.example.com"},
        "wildcard": true,
        "challenges": [{
            "type": "dns-01",
            "url": format!("{base}/chall/{id}"),
            "token": format!("token-{id}"),
            "status": a.chall_status,
        }]
    })
}

fn order_status(inner: &Inner, order: &Order) -> &'static str {
    if inner.preexisting_order.is_some() || order.finalized {
        return "valid";
    }
    match inner.authz[&order.authz_id].status.as_str() {
        "valid" => "ready",
        "pending" => "pending",
        _ => "invalid",
    }
}

fn order_json(base: &str, id: u32, inner: &Inner) -> serde_json::Value {
    let order = &inner.orders[&id];
    let status = order_status(inner, order);
    let mut v = serde_json::json!({
        "status": status,
        "authorizations": [format!("{base}/authz/{}", order.authz_id)],
        "finalize": format!("{base}/order/{id}/finalize"),
    });
    if status == "valid" {
        v["certificate"] = format!("{base}/cert/{id}").into();
    }
    v
}

async fn directory(State(s): State<Mock>) -> impl IntoResponse {
    axum::Json(serde_json::json!({
        "newNonce": format!("{}/newNonce", s.base_url),
        "newAccount": format!("{}/newAccount", s.base_url),
        "newOrder": format!("{}/newOrder", s.base_url),
    }))
}

async fn new_nonce() -> impl IntoResponse {
    (StatusCode::OK, nonce_headers())
}

async fn new_account(State(s): State<Mock>) -> impl IntoResponse {
    let mut h = nonce_headers();
    h.insert(
        "location",
        format!("{}/account/1", s.base_url).parse().unwrap(),
    );
    (StatusCode::CREATED, h)
}

async fn new_order(State(s): State<Mock>) -> Response {
    let mut g = s.inner.lock().unwrap();
    g.calls.push("newOrder".to_string());
    let n = g.orders.len() as u32;
    let order_id = n + 1;
    let mut authz_id = g.order_authz.get(n as usize).copied().unwrap_or(1000 + n);
    let reusable = g
        .authz
        .get(&authz_id)
        .map(|a| a.status != "deactivated")
        .unwrap_or(true);
    if !reusable {
        authz_id = 1000 + n;
    }
    g.authz
        .entry(authz_id)
        .or_insert_with(|| Authz::new("pending", "pending"));
    g.orders.insert(
        order_id,
        Order {
            authz_id,
            finalized: false,
            csr: None,
        },
    );
    let mut body = order_json(&s.base_url, order_id, &g);
    if let Some((status, _)) = &g.preexisting_order {
        body["status"] = (*status).into();
        if *status != "valid" {
            body.as_object_mut().unwrap().remove("certificate");
        }
    }
    let mut h = nonce_headers();
    h.insert(
        "location",
        format!("{}/order/{order_id}", s.base_url).parse().unwrap(),
    );
    (StatusCode::CREATED, h, axum::Json(body)).into_response()
}

async fn authz_handler(State(s): State<Mock>, Path(id): Path<u32>, body: Bytes) -> Response {
    let payload = jws_payload(&body);
    let mut g = s.inner.lock().unwrap();
    let ignore_deactivate = g.ignore_deactivate;
    let a = g.authz.get_mut(&id).expect("known authz");
    if payload.contains("deactivated") {
        if !ignore_deactivate {
            a.status = "deactivated".to_string();
        }
        let v = authz_json(&s.base_url, id, g.authz.get(&id).unwrap());
        g.calls.push(format!("deactivate/{id}"));
        return (StatusCode::OK, nonce_headers(), axum::Json(v)).into_response();
    }
    if a.chall_status == "processing" {
        if a.processing_polls_left == 0 {
            a.chall_status = "valid".to_string();
            a.status = "valid".to_string();
        } else {
            a.processing_polls_left -= 1;
        }
    }
    let v = authz_json(&s.base_url, id, a);
    g.calls.push(format!("authz/{id}"));
    (StatusCode::OK, nonce_headers(), axum::Json(v)).into_response()
}

async fn chall(State(s): State<Mock>, Path(id): Path<u32>) -> Response {
    let mut g = s.inner.lock().unwrap();
    g.calls.push(format!("chall/{id}"));
    let (race, fails) = (g.chall_race, g.chall_fails);
    let a = g.authz.get_mut(&id).expect("known authz");
    if race && a.chall_status == "pending" {
        a.chall_status = "valid".to_string();
        a.status = "valid".to_string();
    }
    if fails && a.chall_status == "pending" {
        a.chall_status = "invalid".to_string();
        a.status = "invalid".to_string();
        return (
            StatusCode::OK,
            nonce_headers(),
            axum::Json(serde_json::json!({"type": "dns-01", "status": "processing"})),
        )
            .into_response();
    }
    if a.chall_status != "pending" {
        // Exactly what GTS returned in production (#841).
        return (
            StatusCode::BAD_REQUEST,
            nonce_headers(),
            axum::Json(serde_json::json!({
                "type": "urn:ietf:params:acme:error:malformed",
                "detail": "Only \"pending\" challenges may be validated",
            })),
        )
            .into_response();
    }
    a.chall_status = "valid".to_string();
    a.status = "valid".to_string();
    (
        StatusCode::OK,
        nonce_headers(),
        axum::Json(serde_json::json!({
            "type": "dns-01",
            "url": format!("{}/chall/{id}", s.base_url),
            "status": "processing",
        })),
    )
        .into_response()
}

async fn finalize(State(s): State<Mock>, Path(id): Path<u32>, body: Bytes) -> Response {
    let payload: serde_json::Value = serde_json::from_str(&jws_payload(&body)).unwrap();
    let csr = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(payload["csr"].as_str().unwrap())
        .unwrap();
    let mut g = s.inner.lock().unwrap();
    g.calls.push(format!("finalize/{id}"));
    if order_status(&g, &g.orders[&id]) != "ready" {
        return (
            StatusCode::FORBIDDEN,
            nonce_headers(),
            axum::Json(serde_json::json!({
                "type": "urn:ietf:params:acme:error:orderNotReady",
                "detail": "order is not ready",
            })),
        )
            .into_response();
    }
    let o = g.orders.get_mut(&id).unwrap();
    o.finalized = true;
    o.csr = Some(csr);
    let v = order_json(&s.base_url, id, &g);
    (StatusCode::OK, nonce_headers(), axum::Json(v)).into_response()
}

async fn order(State(s): State<Mock>, Path(id): Path<u32>) -> Response {
    let mut g = s.inner.lock().unwrap();
    g.calls.push(format!("order/{id}"));
    let v = order_json(&s.base_url, id, &g);
    (StatusCode::OK, nonce_headers(), axum::Json(v)).into_response()
}

async fn cert(State(s): State<Mock>, Path(id): Path<u32>) -> Response {
    let mut g = s.inner.lock().unwrap();
    g.calls.push(format!("cert/{id}"));
    let pem = match &g.preexisting_order {
        Some((_, pem)) => pem.clone(),
        None => sign_csr(g.orders[&id].csr.as_ref().expect("finalized")),
    };
    let mut h = nonce_headers();
    h.insert(
        "content-type",
        "application/pem-certificate-chain".parse().unwrap(),
    );
    (StatusCode::OK, h, pem).into_response()
}

#[derive(Default)]
struct StubDns {
    calls: Mutex<Vec<String>>,
}

#[async_trait]
impl DnsChallengeProvider for StubDns {
    async fn publish_txt(&self, name: &str, _value: &str) -> Result<TxtHandle, DnsError> {
        self.calls.lock().unwrap().push(format!("publish {name}"));
        Ok(TxtHandle("stub".to_string()))
    }
    async fn wait_for_propagation(&self, _name: &str, _value: &str) -> Result<(), DnsError> {
        Ok(())
    }
    async fn delete_txt(&self, _handle: &TxtHandle) {
        self.calls.lock().unwrap().push("delete".to_string());
    }
    async fn cleanup_stale(&self, _name: &str) -> Result<(), DnsError> {
        Ok(())
    }
}

/// Issue a cert for the CSR's public key, as a real CA would.
fn sign_csr(csr_der: &[u8]) -> String {
    let ca_key = rcgen::KeyPair::generate().unwrap();
    let mut ca_params = rcgen::CertificateParams::new(Vec::<String>::new()).unwrap();
    ca_params.is_ca = rcgen::IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
    let ca = ca_params.self_signed(&ca_key).unwrap();
    let der = rustls::pki_types::CertificateSigningRequestDer::from(csr_der.to_vec());
    rcgen::CertificateSigningRequestParams::from_der(&der)
        .unwrap()
        .signed_by(&ca, &ca_key)
        .unwrap()
        .pem()
}

fn self_signed(key: &rcgen::KeyPair) -> String {
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    params.self_signed(key).unwrap().pem()
}

async fn spawn(order_authz: Vec<u32>, authz: Vec<(u32, Authz)>) -> Mock {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base_url = format!("http://{}", listener.local_addr().unwrap());
    let mock = Mock {
        base_url,
        inner: Arc::new(Mutex::new(Inner {
            order_authz,
            authz: authz.into_iter().collect(),
            ..Default::default()
        })),
    };
    let app = Router::new()
        .route("/directory", get(directory))
        .route("/newNonce", head(new_nonce))
        .route("/newAccount", post(new_account))
        .route("/newOrder", post(new_order))
        .route("/authz/{id}", post(authz_handler))
        .route("/chall/{id}", post(chall))
        .route("/order/{id}/finalize", post(finalize))
        .route("/order/{id}", post(order))
        .route("/cert/{id}", post(cert))
        .with_state(mock.clone());
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    mock
}

fn client(mock: &Mock, dns: Arc<StubDns>) -> RealAcmeClient {
    RealAcmeClient::new(
        format!("{}/directory", mock.base_url),
        dns,
        "example.com".to_string(),
    )
}

/// Baseline: a fresh pending authz still takes the normal path.
#[tokio::test]
async fn pending_challenge_is_answered_and_cert_issued() {
    let mock = spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns.clone())
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count("chall/"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("newOrder"), 1);
}

/// The retry's order reuses an authz the first attempt already got
/// validated. No challenge POST may be sent; finalize directly.
#[tokio::test]
async fn reused_valid_authz_skips_challenge_and_issues_cert() {
    let mock = spawn(vec![1], vec![(1, Authz::new("valid", "valid"))]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns.clone())
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed with a reused valid authz");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(
        mock.count("chall/"),
        0,
        "no challenge POST expected, calls: {:?}",
        mock.calls()
    );
    assert_eq!(mock.count("finalize/"), 1);
    assert!(
        dns.calls.lock().unwrap().is_empty(),
        "no TXT record needed for a valid authz"
    );
}

/// The reused authz's challenge is still being validated: poll it rather
/// than POSTing to the challenge again.
#[tokio::test]
async fn reused_processing_authz_is_polled_until_valid() {
    let mut a = Authz::new("pending", "processing");
    a.processing_polls_left = 2;
    let mock = spawn(vec![1], vec![(1, a)]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed once the processing authz is valid");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(
        mock.count("chall/"),
        0,
        "no challenge POST expected, calls: {:?}",
        mock.calls()
    );
    assert!(
        mock.count("authz/1") >= 3,
        "expected repeated polls, calls: {:?}",
        mock.calls()
    );
}

/// The reused authz failed validation: start a fresh order, which gets a
/// fresh pending authz, and complete that.
#[tokio::test]
async fn reused_invalid_authz_starts_fresh_order() {
    let mock = spawn(vec![1, 2], vec![(1, Authz::new("invalid", "invalid"))]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed on a fresh order");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count("newOrder"), 2, "calls: {:?}", mock.calls());
    assert_eq!(mock.count_exact("chall/1"), 0, "calls: {:?}", mock.calls());
    assert_eq!(mock.count_exact("chall/2"), 1, "calls: {:?}", mock.calls());
}

/// The server keeps handing back the same invalid authz: deactivate it
/// (RFC 8555 §7.5.2) and then make a new order.
#[tokio::test]
async fn repeatedly_reused_invalid_authz_is_deactivated() {
    let mock = spawn(
        vec![1, 1, 1, 1],
        vec![(1, Authz::new("invalid", "invalid"))],
    )
    .await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed after deactivating the stale authz");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(
        mock.count_exact("deactivate/1"),
        1,
        "calls: {:?}",
        mock.calls()
    );
    assert_eq!(mock.count_exact("chall/1"), 0, "calls: {:?}", mock.calls());
}

/// The order itself comes back already `valid` (finalized by the earlier
/// attempt with the same CSR key): download its certificate.
#[tokio::test]
async fn already_valid_order_with_matching_key_downloads_cert() {
    let key = rcgen::KeyPair::generate().unwrap();
    let leaf = self_signed(&key);
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    let csr = params.serialize_request(&key).unwrap().der().to_vec();

    let mock = spawn(vec![1], vec![(1, Authz::new("valid", "valid"))]).await;
    mock.inner.lock().unwrap().preexisting_order = Some(("valid", leaf.clone()));
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", Some(&csr))
        .await
        .expect("issuance should return the already-issued cert");
    assert_eq!(bundle.cert_pem, leaf);
    assert_eq!(mock.count("chall/"), 0, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("finalize/"), 0, "calls: {:?}", mock.calls());
}

fn device_csr(key: &rcgen::KeyPair) -> Vec<u8> {
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    params.serialize_request(key).unwrap().der().to_vec()
}

/// An order an earlier attempt finalized: `status` as returned by
/// `newOrder`, serving a cert for `cert_key`.
async fn spawn_preexisting(status: &'static str, cert_key: &rcgen::KeyPair) -> Mock {
    let mock = spawn(vec![1], vec![(1, Authz::new("valid", "valid"))]).await;
    mock.inner.lock().unwrap().preexisting_order = Some((status, self_signed(cert_key)));
    mock
}

/// Never hand a device a cert that is not for its key: an already-`valid`
/// order finalized with a different key is an error.
#[tokio::test]
async fn already_valid_order_with_other_key_is_rejected() {
    let device_key = rcgen::KeyPair::generate().unwrap();
    let other_key = rcgen::KeyPair::generate().unwrap();
    let mock = spawn_preexisting("valid", &other_key).await;
    let result = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", Some(&device_csr(&device_key)))
        .await;
    assert!(result.is_err(), "mismatched cert must not be returned");
    assert_eq!(mock.count("finalize/"), 0, "calls: {:?}", mock.calls());
}

/// The order is still `processing` (finalized by an earlier attempt):
/// poll it and return its cert when it is for this key.
#[tokio::test]
async fn processing_order_with_matching_key_returns_cert() {
    let device_key = rcgen::KeyPair::generate().unwrap();
    let mock = spawn_preexisting("processing", &device_key).await;
    let bundle = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", Some(&device_csr(&device_key)))
        .await
        .expect("cert for this key should be returned");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count("finalize/"), 0, "calls: {:?}", mock.calls());
    assert!(mock.count("order/1") >= 1, "calls: {:?}", mock.calls());
}

/// ... and is an error when that earlier attempt used a different key.
#[tokio::test]
async fn processing_order_with_other_key_is_rejected() {
    let device_key = rcgen::KeyPair::generate().unwrap();
    let other_key = rcgen::KeyPair::generate().unwrap();
    let mock = spawn_preexisting("processing", &other_key).await;
    let result = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", Some(&device_csr(&device_key)))
        .await;
    assert!(result.is_err(), "mismatched cert must not be returned");
}

/// Relay-generated key (no device CSR): a pre-existing order's cert can
/// never be for the fresh key, so it is rejected rather than returned
/// alongside a private key it does not match.
#[tokio::test]
async fn preexisting_order_without_device_csr_is_rejected() {
    for status in ["valid", "processing"] {
        let other_key = rcgen::KeyPair::generate().unwrap();
        let mock = spawn_preexisting(status, &other_key).await;
        let result = client(&mock, Arc::new(StubDns::default()))
            .issue_certificate("sub", None)
            .await;
        assert!(
            result.is_err(),
            "{status}: mismatched cert must not be returned"
        );
    }
}

/// The authz read `pending`, but the challenge POST gets the "Only
/// pending" 400 because the validation is already under way: poll instead
/// of failing.
#[tokio::test]
async fn challenge_post_race_falls_through_to_polling() {
    let mock = spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await;
    mock.inner.lock().unwrap().chall_race = true;
    let bundle = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed after the race");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count_exact("chall/1"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("newOrder"), 1);
}

/// A validation we started ourselves that fails is a real failure (e.g.
/// DNS): no fresh order, no extra quota.
#[tokio::test]
async fn own_failed_validation_makes_no_new_order() {
    let mock = spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await;
    mock.inner.lock().unwrap().chall_fails = true;
    let err = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", None)
        .await
        .expect_err("failed validation must fail issuance");
    assert!(err.to_string().contains("invalid"), "{err}");
    assert_eq!(mock.count("newOrder"), 1, "calls: {:?}", mock.calls());
}

/// A server that keeps reusing an unusable authz even after deactivation
/// costs at most 4 orders before giving up.
#[tokio::test]
async fn stale_authz_retries_are_capped_at_four_orders() {
    let mock = spawn(vec![1; 10], vec![(1, Authz::new("invalid", "invalid"))]).await;
    mock.inner.lock().unwrap().ignore_deactivate = true;
    let err = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", None)
        .await
        .expect_err("must give up");
    assert!(err.to_string().contains("after 4 orders"), "{err}");
    assert_eq!(mock.count("newOrder"), 4, "calls: {:?}", mock.calls());
    assert_eq!(mock.count_exact("chall/1"), 0, "calls: {:?}", mock.calls());
}
