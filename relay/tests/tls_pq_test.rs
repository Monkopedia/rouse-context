//! Post-quantum TLS tests for the relay's own TLS endpoints.
//!
//! The relay terminates TLS only for its API / device `/ws` listener (device
//! traffic for MCP clients is SNI passthrough and never touched). These tests
//! drive real handshakes against the `rustls::ServerConfig` that
//! `build_relay_tls_config` produces, and against the outbound HTTPS client
//! config, to pin:
//!
//! - a client offering ONLY the hybrid group X25519MLKEM768 can connect;
//! - a classical X25519-only client still connects;
//! - device mTLS (P-256 client cert from the relay's device CA) is verified
//!   exactly as before: valid device certs are accepted and identify the
//!   subdomain, certs from any other CA are rejected, and cert-less clients
//!   are still allowed at the TLS layer (the /ws handler enforces the cert);
//! - the mTLS trust anchor is the in-memory device CA, not whatever happens
//!   to be in `tls.ca_cert_path` on disk (#887);
//! - outbound HTTPS clients prefer X25519MLKEM768.
//!
//! Deliberately, nothing here installs a process-wide rustls CryptoProvider:
//! the relay's configs must carry their provider themselves.

use rcgen::{CertificateParams, DistinguishedName, DnType, IsCa, KeyPair};
use rouse_relay::config::TlsConfig;
use rouse_relay::device_ca::DeviceCa;
use rouse_relay::tls::{build_relay_tls_config, extract_subdomain_from_peer_cert};
use rustls::crypto::{aws_lc_rs, CryptoProvider, SupportedKxGroup};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName};
use rustls::NamedGroup;
use std::path::Path;
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio_rustls::{TlsAcceptor, TlsConnector};

const BASE_DOMAIN: &str = "rousecontext.com";

/// Server-side test fixture: a relay TLS config on disk, the CA that signed
/// its server cert (for clients to trust), and the relay's device CA.
struct Fixture {
    dir: tempfile::TempDir,
    /// Server cert/key paths, with `ca_cert_path` left empty.
    tls: TlsConfig,
    server_config: Arc<rustls::ServerConfig>,
    server_ca: CertificateDer<'static>,
    device_ca: DeviceCa,
}

fn fixture() -> Fixture {
    let dir = tempfile::tempdir().unwrap();

    // Server CA + server cert for "localhost" (ECDSA P-256, like production).
    let ca_key = KeyPair::generate().unwrap();
    let mut ca_params = CertificateParams::default();
    ca_params.is_ca = IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
    let mut dn = DistinguishedName::new();
    dn.push(DnType::CommonName, "tls_pq_test server CA");
    ca_params.distinguished_name = dn;
    let ca_cert = ca_params.self_signed(&ca_key).unwrap();

    let server_key = KeyPair::generate().unwrap();
    let server_cert = CertificateParams::new(vec!["localhost".to_string()])
        .unwrap()
        .signed_by(&server_key, &ca_cert, &ca_key)
        .unwrap();

    // The relay's real device CA implementation (P-256, self-signed).
    let device_ca = DeviceCa::load_or_create(
        &dir.path().join("device-ca.key"),
        &dir.path().join("device-ca.pem"),
    )
    .unwrap();

    write(dir.path(), "server.pem", &server_cert.pem());
    write(dir.path(), "server.key", &server_key.serialize_pem());
    let tls = TlsConfig {
        cert_path: path_str(dir.path(), "server.pem"),
        key_path: path_str(dir.path(), "server.key"),
        ca_cert_path: String::new(),
    };
    // As in production: the device CA is handed over in memory.
    let server_config = build_relay_tls_config(&tls, Some(&device_ca)).unwrap();

    Fixture {
        dir,
        tls,
        server_config,
        server_ca: CertificateDer::from(ca_cert.der().to_vec()),
        device_ca,
    }
}

fn write(dir: &Path, name: &str, body: &str) {
    std::fs::write(dir.join(name), body).unwrap();
}

fn path_str(dir: &Path, name: &str) -> String {
    dir.join(name).to_string_lossy().into_owned()
}

/// aws-lc-rs provider restricted to exactly the given key-exchange groups.
fn provider_with_groups(groups: Vec<&'static dyn SupportedKxGroup>) -> Arc<CryptoProvider> {
    Arc::new(CryptoProvider {
        kx_groups: groups,
        ..aws_lc_rs::default_provider()
    })
}

/// A device client identity: P-256 key generated "on device", cert issued by
/// `ca` exactly as /register does (DeviceCa::sign_client_cert on the SPKI).
fn device_identity(
    ca: &DeviceCa,
    subdomain: &str,
) -> (Vec<CertificateDer<'static>>, PrivateKeyDer<'static>) {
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

fn client_config(
    fx: &Fixture,
    groups: Vec<&'static dyn SupportedKxGroup>,
    identity: Option<(Vec<CertificateDer<'static>>, PrivateKeyDer<'static>)>,
) -> Arc<rustls::ClientConfig> {
    let mut roots = rustls::RootCertStore::empty();
    roots.add(fx.server_ca.clone()).unwrap();
    let builder = rustls::ClientConfig::builder_with_provider(provider_with_groups(groups))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_root_certificates(roots);
    Arc::new(match identity {
        Some((chain, key)) => builder.with_client_auth_cert(chain, key).unwrap(),
        None => builder.with_no_client_auth(),
    })
}

/// What the server observed on a successful handshake.
struct ServerView {
    kx_group: Option<NamedGroup>,
    kx_group_name: String,
    peer_subdomain: Option<String>,
}

/// Run one handshake (plus a 1-byte round trip) between `client` and
/// `server`. Returns the server's view, or the first error from either side.
async fn handshake(
    server: Arc<rustls::ServerConfig>,
    client: Arc<rustls::ClientConfig>,
) -> Result<ServerView, String> {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();

    let server_task = tokio::spawn(async move {
        let (tcp, _) = listener.accept().await.map_err(|e| e.to_string())?;
        let mut tls = TlsAcceptor::from(server)
            .accept(tcp)
            .await
            .map_err(|e| format!("server: {e}"))?;
        let (_, conn) = tls.get_ref();
        let view = ServerView {
            kx_group: conn.negotiated_key_exchange_group().map(|g| g.name()),
            kx_group_name: rouse_relay::tls::negotiated_kx_group_name(conn),
            peer_subdomain: conn
                .peer_certificates()
                .and_then(|c| extract_subdomain_from_peer_cert(c, BASE_DOMAIN)),
        };
        let mut b = [0u8; 1];
        tls.read_exact(&mut b).await.map_err(|e| e.to_string())?;
        tls.write_all(&b).await.map_err(|e| e.to_string())?;
        tls.shutdown().await.ok();
        Ok::<_, String>(view)
    });

    let client_result = async {
        let tcp = TcpStream::connect(addr).await.map_err(|e| e.to_string())?;
        let mut tls = TlsConnector::from(client)
            .connect(ServerName::try_from("localhost").unwrap(), tcp)
            .await
            .map_err(|e| format!("client: {e}"))?;
        // TLS 1.3 client auth failures surface on the first read.
        tls.write_all(b"x")
            .await
            .map_err(|e| format!("client: {e}"))?;
        let mut b = [0u8; 1];
        tls.read_exact(&mut b)
            .await
            .map_err(|e| format!("client: {e}"))?;
        Ok::<_, String>(())
    }
    .await;

    let server_result = server_task.await.unwrap();
    // Prefer the server's error: it names the reason (e.g. which cert check
    // failed), whereas the client only sees the alert.
    match (client_result, server_result) {
        (Ok(()), Ok(view)) => Ok(view),
        (_, Err(e)) | (Err(e), _) => Err(e),
    }
}

#[tokio::test]
async fn pq_only_client_negotiates_x25519mlkem768() {
    let fx = fixture();
    let client = client_config(&fx, vec![aws_lc_rs::kx_group::X25519MLKEM768], None);

    let view = handshake(fx.server_config.clone(), client)
        .await
        .expect("a client offering only X25519MLKEM768 must be able to connect");
    assert_eq!(view.kx_group, Some(NamedGroup::X25519MLKEM768));
    assert_eq!(view.kx_group_name, "X25519MLKEM768");
}

#[tokio::test]
async fn default_aws_lc_rs_client_prefers_x25519mlkem768() {
    // A client offering the full default group list (hybrid + classical)
    // lands on the hybrid group, i.e. the server doesn't downgrade.
    let fx = fixture();
    let groups = aws_lc_rs::default_provider().kx_groups;
    let client = client_config(&fx, groups, None);

    let view = handshake(fx.server_config.clone(), client).await.unwrap();
    assert_eq!(view.kx_group, Some(NamedGroup::X25519MLKEM768));
}

#[tokio::test]
async fn classical_x25519_only_client_still_connects() {
    let fx = fixture();
    let client = client_config(&fx, vec![aws_lc_rs::kx_group::X25519], None);

    let view = handshake(fx.server_config.clone(), client)
        .await
        .expect("classical X25519-only clients must keep working");
    assert_eq!(view.kx_group, Some(NamedGroup::X25519));
    assert_eq!(view.kx_group_name, "X25519");
}

#[tokio::test]
async fn classical_p256_only_client_still_connects() {
    // Older Android Conscrypt builds may offer only NIST curves.
    let fx = fixture();
    let client = client_config(&fx, vec![aws_lc_rs::kx_group::SECP256R1], None);

    let view = handshake(fx.server_config.clone(), client).await.unwrap();
    assert_eq!(view.kx_group, Some(NamedGroup::secp256r1));
}

#[tokio::test]
async fn device_mtls_cert_from_device_ca_is_verified_over_pq() {
    let fx = fixture();
    let identity = device_identity(&fx.device_ca, "abc123");
    let client = client_config(
        &fx,
        vec![aws_lc_rs::kx_group::X25519MLKEM768],
        Some(identity),
    );

    let view = handshake(fx.server_config.clone(), client)
        .await
        .expect("device with a device-CA client cert must connect");
    assert_eq!(view.kx_group, Some(NamedGroup::X25519MLKEM768));
    assert_eq!(view.peer_subdomain.as_deref(), Some("abc123"));
}

#[tokio::test]
async fn device_mtls_cert_verified_for_classical_client() {
    let fx = fixture();
    let identity = device_identity(&fx.device_ca, "def456");
    let client = client_config(&fx, vec![aws_lc_rs::kx_group::X25519], Some(identity));

    let view = handshake(fx.server_config.clone(), client).await.unwrap();
    assert_eq!(view.peer_subdomain.as_deref(), Some("def456"));
}

#[tokio::test]
async fn client_cert_from_foreign_ca_is_rejected() {
    let fx = fixture();
    let rogue_dir = tempfile::tempdir().unwrap();
    let rogue_ca = DeviceCa::load_or_create(
        &rogue_dir.path().join("rogue.key"),
        &rogue_dir.path().join("rogue.pem"),
    )
    .unwrap();
    let identity = device_identity(&rogue_ca, "abc123");
    let client = client_config(
        &fx,
        vec![aws_lc_rs::kx_group::X25519MLKEM768],
        Some(identity),
    );

    let err = handshake(fx.server_config.clone(), client)
        .await
        .err()
        .expect("a client cert not issued by the device CA must be rejected");
    // The rogue CA has the same subject DN as the real device CA (both come
    // from DeviceCa), so webpki reaches signature verification and fails
    // there; a CA with a different DN would fail as UnknownIssuer instead.
    assert!(
        err.starts_with("server: invalid peer certificate"),
        "unexpected error: {err}"
    );
}

/// A second, unrelated device CA, standing in for a stale or foreign CA file.
fn other_device_ca(dir: &Path) -> DeviceCa {
    DeviceCa::load_or_create(&dir.join("other-ca.key"), &dir.join("other-ca.pem")).unwrap()
}

#[tokio::test]
async fn in_memory_device_ca_is_trusted_over_stale_ca_cert_path() {
    // #887: the relay used to copy the device CA into `tls.ca_cert_path` and
    // have the verifier read that file back. In production the copy failed
    // (EACCES), so the verifier trusted whatever stale file was there. The
    // in-memory device CA must be the trust anchor regardless of that file.
    let fx = fixture();
    let stale_ca = other_device_ca(fx.dir.path());
    let tls = TlsConfig {
        ca_cert_path: path_str(fx.dir.path(), "other-ca.pem"),
        ..fx.tls.clone()
    };
    let server = build_relay_tls_config(&tls, Some(&fx.device_ca)).unwrap();

    let current = client_config(
        &fx,
        vec![aws_lc_rs::kx_group::X25519],
        Some(device_identity(&fx.device_ca, "abc123")),
    );
    let view = handshake(server.clone(), current)
        .await
        .expect("a cert from the loaded device CA must be accepted");
    assert_eq!(view.peer_subdomain.as_deref(), Some("abc123"));

    let stale = client_config(
        &fx,
        vec![aws_lc_rs::kx_group::X25519],
        Some(device_identity(&stale_ca, "abc123")),
    );
    let err = handshake(server, stale)
        .await
        .err()
        .expect("a cert from the CA in the stale file must not be trusted");
    assert!(
        err.starts_with("server: invalid peer certificate"),
        "unexpected error: {err}"
    );
}

#[tokio::test]
async fn ca_cert_path_is_the_trust_anchor_when_no_device_ca_is_loaded() {
    let fx = fixture();
    let tls = TlsConfig {
        ca_cert_path: path_str(fx.dir.path(), "device-ca.pem"),
        ..fx.tls.clone()
    };
    let server = build_relay_tls_config(&tls, None).unwrap();
    let client = client_config(
        &fx,
        vec![aws_lc_rs::kx_group::X25519],
        Some(device_identity(&fx.device_ca, "def456")),
    );

    let view = handshake(server, client).await.unwrap();
    assert_eq!(view.peer_subdomain.as_deref(), Some("def456"));
}

#[tokio::test]
async fn certless_client_still_allowed_at_tls_layer() {
    // allow_unauthenticated(): /status, /register etc. work without a cert.
    let fx = fixture();
    let client = client_config(&fx, vec![aws_lc_rs::kx_group::X25519MLKEM768], None);

    let view = handshake(fx.server_config.clone(), client).await.unwrap();
    assert_eq!(view.peer_subdomain, None);
}

// --- outbound HTTPS client config ------------------------------------

#[test]
fn outbound_client_prefers_x25519mlkem768() {
    let provider = rouse_relay::http_client::shared_tls_provider();
    assert_eq!(
        provider.kx_groups.first().map(|g| g.name()),
        Some(NamedGroup::X25519MLKEM768),
        "outbound HTTPS must offer the hybrid PQ group first"
    );
}

#[test]
fn outbound_reqwest_client_builds_without_process_default_provider() {
    // reqwest is built with `-no-provider`; clients must still build because
    // they carry a preconfigured aws-lc-rs ClientConfig.
    let _ = rouse_relay::http_client::client();
    let _ = rouse_relay::http_client::builder().build().unwrap();
}

#[tokio::test]
async fn outbound_client_config_handshakes_with_pq_only_server() {
    // A server that ONLY accepts X25519MLKEM768, so a classical-only client
    // (the old ring-backed reqwest default) would fail here.
    let pq_server = {
        let ca_key = KeyPair::generate().unwrap();
        let mut ca_params = CertificateParams::default();
        ca_params.is_ca = IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
        let ca_cert = ca_params.self_signed(&ca_key).unwrap();
        let key = KeyPair::generate().unwrap();
        let cert = CertificateParams::new(vec!["localhost".to_string()])
            .unwrap()
            .signed_by(&key, &ca_cert, &ca_key)
            .unwrap();
        let server = rustls::ServerConfig::builder_with_provider(provider_with_groups(vec![
            aws_lc_rs::kx_group::X25519MLKEM768,
        ]))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![CertificateDer::from(cert.der().to_vec())],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der())),
        )
        .unwrap();
        (
            Arc::new(server),
            CertificateDer::from(ca_cert.der().to_vec()),
        )
    };
    let mut roots = rustls::RootCertStore::empty();
    roots.add(pq_server.1).unwrap();
    let client = Arc::new(rouse_relay::http_client::tls_client_config(roots));

    let view = handshake(pq_server.0, client)
        .await
        .expect("outbound client config must speak X25519MLKEM768");
    assert_eq!(view.kx_group, Some(NamedGroup::X25519MLKEM768));
}
