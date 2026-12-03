//! Outbound HTTPS client construction.
//!
//! Every outbound HTTPS call the relay makes (Firestore, FCM, Google OAuth,
//! Firebase JWKs, ACME, Cloudflare DNS, UnifiedPush, GitHub crash filing)
//! goes through a `reqwest::Client` built here, so they all share one rustls
//! `ClientConfig` bound to the relay's crypto provider
//! ([`crate::tls::crypto_provider`], aws-lc-rs). That makes the relay offer
//! the hybrid post-quantum key exchange `X25519MLKEM768` to servers that
//! support it, with classical fallback for those that don't.
//!
//! The config mirrors what reqwest 0.12 builds by default for its
//! `rustls-tls-webpki-roots` backend (Mozilla roots via `webpki-roots`, TLS
//! 1.2 + 1.3, SNI on, ALPN `http/1.1` since the relay doesn't enable
//! reqwest's `http2` feature), differing only in the crypto provider. Passing
//! it via `use_preconfigured_tls` means reqwest never selects a provider on its
//! own (its built-in fallback is ring, which has no ML-KEM).

use std::sync::{Arc, OnceLock};

/// Build the rustls client config shared by all outbound HTTPS clients.
///
/// `roots` is the trust store; production uses [`webpki_root_store`].
pub fn tls_client_config(roots: rustls::RootCertStore) -> rustls::ClientConfig {
    let mut config = rustls::ClientConfig::builder_with_provider(crate::tls::crypto_provider())
        .with_safe_default_protocol_versions()
        .expect("aws-lc-rs supports the default TLS protocol versions")
        .with_root_certificates(roots)
        .with_no_client_auth();
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    config
}

/// Mozilla's root store, as bundled by `webpki-roots` (same roots reqwest's
/// `rustls-tls-webpki-roots` feature uses).
pub fn webpki_root_store() -> rustls::RootCertStore {
    rustls::RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    }
}

fn shared_tls_config() -> &'static rustls::ClientConfig {
    static CONFIG: OnceLock<rustls::ClientConfig> = OnceLock::new();
    CONFIG.get_or_init(|| tls_client_config(webpki_root_store()))
}

/// A `reqwest::ClientBuilder` preloaded with the relay's TLS config. Use this
/// instead of `reqwest::Client::builder()` when extra options are needed.
pub fn builder() -> reqwest::ClientBuilder {
    reqwest::Client::builder().use_preconfigured_tls(shared_tls_config().clone())
}

/// A `reqwest::Client` with the relay's TLS config. Drop-in replacement for
/// `reqwest::Client::new()`.
pub fn client() -> reqwest::Client {
    builder()
        .build()
        .expect("reqwest client with preconfigured rustls TLS must build")
}

/// Exposed for tests: the provider backing [`shared_tls_config`].
#[doc(hidden)]
pub fn shared_tls_provider() -> Arc<rustls::crypto::CryptoProvider> {
    shared_tls_config().crypto_provider().clone()
}
