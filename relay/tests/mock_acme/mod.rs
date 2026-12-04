//! Stateful mock ACME server shared by the ACME integration tests.
//!
//! Models GTS-style authorization reuse (#841) and issues certs for the
//! submitted CSR's key, as a real CA would. Lives in a subdirectory so cargo
//! does not build it as its own test crate.
#![allow(dead_code)]

use async_trait::async_trait;
use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, head, post};
use axum::Router;
use base64::Engine as _;
use rouse_relay::acme::RealAcmeClient;
use rouse_relay::dns_challenge::{DnsChallengeProvider, DnsError, TxtHandle};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;

/// Server-side state of one authorization.
#[derive(Clone, Debug)]
pub struct Authz {
    pub status: String,
    pub chall_status: String,
    /// While the challenge is `processing`, the number of further authz
    /// fetches that still report `processing` before it flips to `valid`.
    pub processing_polls_left: u32,
}

impl Authz {
    pub fn new(status: &str, chall_status: &str) -> Self {
        Self {
            status: status.to_string(),
            chall_status: chall_status.to_string(),
            processing_polls_left: 0,
        }
    }
}

#[derive(Debug)]
pub struct Order {
    pub authz_id: u32,
    pub finalized: bool,
    /// CSR submitted at finalize; the cert is issued for its key.
    pub csr: Option<Vec<u8>>,
}

#[derive(Default)]
pub struct Inner {
    /// Authz id handed out on the n-th `newOrder`. GTS-style reuse: an id
    /// listed here is handed out again unless it has been deactivated, in
    /// which case a fresh pending authz is created instead.
    pub order_authz: Vec<u32>,
    pub authz: HashMap<u32, Authz>,
    pub orders: HashMap<u32, Order>,
    /// If set, every new order was already finalized by an earlier attempt:
    /// `newOrder` returns it with this status (`valid` or `processing`), it
    /// reads `valid` afterwards, and it serves this cert.
    pub preexisting_order: Option<(&'static str, String)>,
    /// The challenge POST loses a race: the validation it asks for is
    /// already under way (and succeeds), but the POST itself gets the
    /// "Only pending" 400.
    pub chall_race: bool,
    /// Our own challenge answer fails validation.
    pub chall_fails: bool,
    /// Deactivation is accepted but has no effect; the authz keeps being
    /// reused.
    pub ignore_deactivate: bool,
    pub calls: Vec<String>,
}

#[derive(Clone)]
pub struct Mock {
    pub base_url: String,
    pub inner: Arc<Mutex<Inner>>,
}

impl Mock {
    pub fn calls(&self) -> Vec<String> {
        self.inner.lock().unwrap().calls.clone()
    }
    pub fn count(&self, prefix: &str) -> usize {
        self.calls()
            .iter()
            .filter(|c| c.starts_with(prefix))
            .count()
    }
    pub fn count_exact(&self, call: &str) -> usize {
        self.calls().iter().filter(|c| *c == call).count()
    }
}

pub fn nonce_headers() -> HeaderMap {
    let mut h = HeaderMap::new();
    h.insert("replay-nonce", "n".parse().unwrap());
    h
}

/// Decode the JWS payload of a POST body. Empty string for POST-as-GET.
pub fn jws_payload(body: &[u8]) -> String {
    let outer: serde_json::Value = serde_json::from_slice(body).expect("JWS body");
    let p = outer["payload"].as_str().unwrap_or("");
    String::from_utf8(
        base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(p)
            .expect("payload b64"),
    )
    .unwrap()
}

pub fn authz_json(base: &str, id: u32, a: &Authz) -> serde_json::Value {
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

pub fn order_status(inner: &Inner, order: &Order) -> &'static str {
    if inner.preexisting_order.is_some() || order.finalized {
        return "valid";
    }
    match inner.authz[&order.authz_id].status.as_str() {
        "valid" => "ready",
        "pending" => "pending",
        _ => "invalid",
    }
}

pub fn order_json(base: &str, id: u32, inner: &Inner) -> serde_json::Value {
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

pub async fn directory(State(s): State<Mock>) -> impl IntoResponse {
    axum::Json(serde_json::json!({
        "newNonce": format!("{}/newNonce", s.base_url),
        "newAccount": format!("{}/newAccount", s.base_url),
        "newOrder": format!("{}/newOrder", s.base_url),
    }))
}

pub async fn new_nonce() -> impl IntoResponse {
    (StatusCode::OK, nonce_headers())
}

pub async fn new_account(State(s): State<Mock>) -> impl IntoResponse {
    let mut h = nonce_headers();
    h.insert(
        "location",
        format!("{}/account/1", s.base_url).parse().unwrap(),
    );
    (StatusCode::CREATED, h)
}

pub async fn new_order(State(s): State<Mock>) -> Response {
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

pub async fn authz_handler(State(s): State<Mock>, Path(id): Path<u32>, body: Bytes) -> Response {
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

pub async fn chall(State(s): State<Mock>, Path(id): Path<u32>) -> Response {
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

pub async fn finalize(State(s): State<Mock>, Path(id): Path<u32>, body: Bytes) -> Response {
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

pub async fn order(State(s): State<Mock>, Path(id): Path<u32>) -> Response {
    let mut g = s.inner.lock().unwrap();
    g.calls.push(format!("order/{id}"));
    let v = order_json(&s.base_url, id, &g);
    (StatusCode::OK, nonce_headers(), axum::Json(v)).into_response()
}

pub async fn cert(State(s): State<Mock>, Path(id): Path<u32>) -> Response {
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
pub struct StubDns {
    pub calls: Mutex<Vec<String>>,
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
pub fn sign_csr(csr_der: &[u8]) -> String {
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

pub fn self_signed(key: &rcgen::KeyPair) -> String {
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    params.self_signed(key).unwrap().pem()
}

pub async fn spawn(order_authz: Vec<u32>, authz: Vec<(u32, Authz)>) -> Mock {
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

pub fn client(mock: &Mock, dns: Arc<dyn DnsChallengeProvider>) -> RealAcmeClient {
    RealAcmeClient::new(
        format!("{}/directory", mock.base_url),
        dns,
        "example.com".to_string(),
    )
}
