//! Real-handshake tests for client-cert rejection logging (#947).
//!
//! Drives handshakes against the relay's own `build_relay_tls_config` (device
//! CA in memory, as in production) through `accept_relay_tls`, and pins:
//!
//! - a client cert from an unknown CA is rejected and logged at WARN with the
//!   peer IP, the SNI and the rustls error kind;
//! - a valid device cert and a cert-less client (unauthenticated endpoints)
//!   produce no WARN;
//! - a handshake that fails for a reason other than our client-cert check
//!   (the client distrusts the server) produces no WARN.

use rcgen::{CertificateParams, DistinguishedName, DnType, IsCa, KeyPair};
use rouse_relay::client_cert_log::{accept_relay_tls, ClientCertRejectLog};
use rouse_relay::config::TlsConfig;
use rouse_relay::device_ca::DeviceCa;
use rouse_relay::tls::build_relay_tls_config;
use rustls::crypto::aws_lc_rs;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName};
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio_rustls::{TlsAcceptor, TlsConnector};
use tracing_test::traced_test;

const BASE_DOMAIN: &str = "rousecontext.com";

struct Fixture {
    _dir: tempfile::TempDir,
    server_config: Arc<rustls::ServerConfig>,
    server_ca: CertificateDer<'static>,
    device_ca: DeviceCa,
}

fn self_signed_ca(cn: &str) -> (rcgen::Certificate, KeyPair) {
    let key = KeyPair::generate().unwrap();
    let mut params = CertificateParams::default();
    params.is_ca = IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
    let mut dn = DistinguishedName::new();
    dn.push(DnType::CommonName, cn);
    params.distinguished_name = dn;
    (params.self_signed(&key).unwrap(), key)
}

fn fixture() -> Fixture {
    let dir = tempfile::tempdir().unwrap();
    let (ca_cert, ca_key) = self_signed_ca("reject-log test server CA");
    let server_key = KeyPair::generate().unwrap();
    let server_cert = CertificateParams::new(vec!["localhost".to_string()])
        .unwrap()
        .signed_by(&server_key, &ca_cert, &ca_key)
        .unwrap();
    let device_ca = DeviceCa::load_or_create(
        &dir.path().join("device-ca.key"),
        &dir.path().join("device-ca.pem"),
    )
    .unwrap();

    std::fs::write(dir.path().join("server.pem"), server_cert.pem()).unwrap();
    std::fs::write(dir.path().join("server.key"), server_key.serialize_pem()).unwrap();
    let tls = TlsConfig {
        cert_path: dir.path().join("server.pem").to_string_lossy().into_owned(),
        key_path: dir.path().join("server.key").to_string_lossy().into_owned(),
        ca_cert_path: String::new(),
    };
    let server_config = build_relay_tls_config(&tls, Some(&device_ca)).unwrap();

    Fixture {
        _dir: dir,
        server_config,
        server_ca: CertificateDer::from(ca_cert.der().to_vec()),
        device_ca,
    }
}

type Identity = (Vec<CertificateDer<'static>>, PrivateKeyDer<'static>);

fn device_identity(ca: &DeviceCa, subdomain: &str) -> Identity {
    let device_key = KeyPair::generate().unwrap();
    let bundle = ca
        .sign_client_cert(&device_key.public_key_der(), subdomain, BASE_DOMAIN)
        .unwrap();
    let cert = rustls_pemfile::certs(&mut bundle.cert_pem.as_bytes())
        .next()
        .unwrap()
        .unwrap();
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(device_key.serialize_der()));
    (vec![cert], key)
}

/// A client cert for a device subdomain, issued by a CA the relay does not trust.
fn foreign_identity(subdomain: &str) -> Identity {
    let (ca_cert, ca_key) = self_signed_ca("not the device CA");
    let key = KeyPair::generate().unwrap();
    let cert = CertificateParams::new(vec![format!("{subdomain}.{BASE_DOMAIN}")])
        .unwrap()
        .signed_by(&key, &ca_cert, &ca_key)
        .unwrap();
    (
        vec![CertificateDer::from(cert.der().to_vec())],
        PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der())),
    )
}

fn client_config(
    trust: Option<&CertificateDer<'static>>,
    identity: Option<Identity>,
) -> Arc<rustls::ClientConfig> {
    let mut roots = rustls::RootCertStore::empty();
    if let Some(ca) = trust {
        roots.add(ca.clone()).unwrap();
    } else {
        // Trust an unrelated CA so the client rejects the server's cert.
        let (other, _) = self_signed_ca("unrelated");
        roots
            .add(CertificateDer::from(other.der().to_vec()))
            .unwrap();
    }
    let builder =
        rustls::ClientConfig::builder_with_provider(Arc::new(aws_lc_rs::default_provider()))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots);
    Arc::new(match identity {
        Some((chain, key)) => builder.with_client_auth_cert(chain, key).unwrap(),
        None => builder.with_no_client_auth(),
    })
}

/// Run one handshake through `accept_relay_tls`. Returns whether the server
/// side accepted.
async fn run(fx: &Fixture, client: Arc<rustls::ClientConfig>, log: &ClientCertRejectLog) -> bool {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();

    let client_task = tokio::spawn(async move {
        let tcp = TcpStream::connect(addr).await.unwrap();
        if let Ok(mut tls) = TlsConnector::from(client)
            .connect(ServerName::try_from("localhost").unwrap(), tcp)
            .await
        {
            // TLS 1.3 client auth failures surface on the first read.
            let _ = tls.write_all(b"x").await;
            let mut b = [0u8; 1];
            let _ = tls.read_exact(&mut b).await;
        }
    });

    let (tcp, peer) = listener.accept().await.unwrap();
    let acceptor = TlsAcceptor::from(fx.server_config.clone());
    let accepted = match accept_relay_tls(&acceptor, tcp, peer, Some("localhost"), log).await {
        Ok(mut tls) => {
            let mut b = [0u8; 1];
            tls.read_exact(&mut b).await.unwrap();
            tls.write_all(&b).await.unwrap();
            tls.shutdown().await.ok();
            true
        }
        Err(_) => false,
    };
    client_task.await.unwrap();
    accepted
}

#[tokio::test]
#[traced_test]
async fn unknown_ca_client_cert_is_rejected_and_warned() {
    let fx = fixture();
    let log = ClientCertRejectLog::default();
    let client = client_config(Some(&fx.server_ca), Some(foreign_identity("abc123")));

    assert!(
        !run(&fx, client, &log).await,
        "foreign client cert must be rejected"
    );
    assert!(logs_contain("WARN"));
    assert!(logs_contain("Rejected client certificate"));
    assert!(logs_contain("127.0.0.1"));
    assert!(logs_contain("localhost"));
    assert!(logs_contain("UnknownIssuer"));
}

#[tokio::test]
#[traced_test]
async fn valid_device_cert_does_not_warn() {
    let fx = fixture();
    let log = ClientCertRejectLog::default();
    let client = client_config(
        Some(&fx.server_ca),
        Some(device_identity(&fx.device_ca, "abc123")),
    );

    assert!(run(&fx, client, &log).await);
    assert!(!logs_contain("WARN"));
}

#[tokio::test]
#[traced_test]
async fn certless_client_does_not_warn() {
    let fx = fixture();
    let log = ClientCertRejectLog::default();
    let client = client_config(Some(&fx.server_ca), None);

    assert!(run(&fx, client, &log).await);
    assert!(!logs_contain("WARN"));
    assert!(log.is_empty());
}

#[tokio::test]
#[traced_test]
async fn client_distrusting_server_does_not_warn() {
    let fx = fixture();
    let log = ClientCertRejectLog::default();
    let client = client_config(None, Some(device_identity(&fx.device_ca, "abc123")));

    assert!(!run(&fx, client, &log).await);
    assert!(!logs_contain("WARN"));
    assert!(log.is_empty());
}
