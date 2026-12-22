//! [`RealAcmeClient`] — the [`AcmeClient`] implementation that performs
//! DNS-01 challenges via an injected [`DnsChallengeProvider`] and fetches
//! certs from Let's Encrypt.

use async_trait::async_trait;
use p256::ecdsa::SigningKey;
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;
use tokio_util::task::TaskTracker;
use tracing::{debug, error, info, warn, Level};

use super::account::{ensure_account, load_or_create_account_key, ExternalAccountBinding};
use super::jws::{acme_post, jwk_thumbprint};
use super::protocol::{create_order, get_directory, poll_status, MAX_POLL_ATTEMPTS};
use super::types::{base64url, AcmeAuthorization, AcmeChallenge, AcmeOrder};
use super::{AcmeClient, AcmeError, CertificateBundle};
use crate::dns_challenge::{DnsChallengeProvider, DnsError, TxtHandle};

/// Real ACME client that performs DNS-01 challenges via an injected
/// [`DnsChallengeProvider`].
pub struct RealAcmeClient {
    http: reqwest::Client,
    directory_url: String,
    account_key: SigningKey,
    dns: Arc<dyn DnsChallengeProvider>,
    base_domain: String,
    eab: Option<ExternalAccountBinding>,
    /// Challenge TXT deletes spawned by a dropped [`TxtGuard`]; relay
    /// shutdown waits on these (#885).
    cleanup: TaskTracker,
}

impl RealAcmeClient {
    /// Create a new ACME client using an externally constructed DNS provider.
    pub fn new(
        directory_url: String,
        dns: Arc<dyn DnsChallengeProvider>,
        base_domain: String,
    ) -> Self {
        let account_key = SigningKey::random(&mut rand::thread_rng());
        info!("Generated fresh ACME account key (no key path configured)");

        Self {
            http: crate::http_client::client(),
            directory_url,
            account_key,
            dns,
            base_domain,
            eab: None,
            cleanup: TaskTracker::new(),
        }
    }

    /// Create a new ACME client that persists its account key to disk.
    ///
    /// If `account_key_path` points to an existing PEM file, the key is loaded
    /// from it. Otherwise a new ECDSA P-256 key is generated and saved there.
    /// This keeps the same ACME account across relay restarts, avoiding
    /// "no such authorization" errors from orphaned pending challenges.
    ///
    /// When `require_existing_account` is true and the key file is missing,
    /// construction panics rather than silently generating a new account. Use
    /// this in production to catch deploy misconfigurations that would
    /// otherwise rotate the relay's ACME identity.
    pub fn with_persistent_key(
        directory_url: String,
        dns: Arc<dyn DnsChallengeProvider>,
        base_domain: String,
        account_key_path: &Path,
        require_existing_account: bool,
    ) -> Self {
        let account_key = load_or_create_account_key(account_key_path, require_existing_account);

        Self {
            http: crate::http_client::client(),
            directory_url,
            account_key,
            dns,
            base_domain,
            eab: None,
            cleanup: TaskTracker::new(),
        }
    }

    /// Attach External Account Binding credentials (RFC 8555 §7.3.4).
    ///
    /// Required by GTS (`publicca.googleapis.com`) on first `newAccount`
    /// registration. Subsequent account lookups with the same key succeed
    /// regardless, but an unbound `newAccount` against GTS returns
    /// `urn:ietf:params:acme:error:externalAccountRequired`.
    pub fn with_external_account_binding(mut self, eab: ExternalAccountBinding) -> Self {
        self.eab = Some(eab);
        self
    }
}

/// Convert a [`DnsError`] from the provider into an [`AcmeError`]. DNS-level
/// failures surface as [`AcmeError::ChallengeFailed`] because they mean the
/// DNS-01 challenge cannot complete, not that the ACME server rejected us.
fn dns_to_acme_err(e: DnsError) -> AcmeError {
    match e {
        DnsError::PropagationTimeout => {
            AcmeError::ChallengeFailed("DNS TXT record did not propagate in time".to_string())
        }
        DnsError::Http(msg) => AcmeError::Http(msg),
        DnsError::Provider(msg) => AcmeError::ChallengeFailed(msg),
    }
}

impl RealAcmeClient {
    async fn issue_certificate_inner(
        &self,
        subdomain: &str,
        device_csr_der: Option<&[u8]>,
    ) -> Result<CertificateBundle, AcmeError> {
        // Wildcard cert: *.{subdomain}.{base_domain} covers all secret prefixes
        let fqdn = format!("*.{subdomain}.{}", self.base_domain);
        info!(fqdn = %fqdn, device_csr = device_csr_der.is_some(), "Starting ACME DNS-01 certificate issuance");

        // Either use the device-provided CSR or generate a fresh keypair + CSR.
        let (csr_der, private_key_pem) = if let Some(csr) = device_csr_der {
            (csr.to_vec(), None)
        } else {
            let key_pair = rcgen::KeyPair::generate()
                .map_err(|e| AcmeError::Http(format!("key generation failed: {e}")))?;
            let pem = key_pair.serialize_pem();

            let mut params = rcgen::CertificateParams::new(vec![fqdn.clone()])
                .map_err(|e| AcmeError::Http(format!("CSR params failed: {e}")))?;
            params.distinguished_name = rcgen::DistinguishedName::new();
            params
                .distinguished_name
                .push(rcgen::DnType::CommonName, &fqdn);

            let csr = params
                .serialize_request(&key_pair)
                .map_err(|e| AcmeError::Http(format!("CSR generation failed: {e}")))?
                .der()
                .to_vec();
            (csr, Some(pem))
        };

        // 1. Fetch directory
        let dir = get_directory(&self.http, &self.directory_url).await?;

        // 2. Create/retrieve account
        let (kid, nonce) =
            ensure_account(&self.http, &self.account_key, &dir, self.eab.as_ref()).await?;

        let mut nonce = nonce;

        // 3. Create an order and drive it to a certificate. A retry after an
        // interrupted attempt (#829) can get back an order or authorization
        // whose state has already moved on, so each step reads the current
        // state instead of assuming a fresh `pending` one (#841).
        let mut seen_stale_authz: HashSet<String> = HashSet::new();
        for attempt in 1..=MAX_ORDER_ATTEMPTS {
            let (order, order_url, new_nonce) =
                create_order(&self.http, &self.account_key, &dir, &kid, &nonce, &fqdn).await?;
            nonce = new_nonce;

            if order.authorizations.is_empty() {
                return Err(AcmeError::ChallengeFailed(
                    "order has no authorizations".to_string(),
                ));
            }
            info!(
                attempt,
                order_url = %order_url,
                order_status = %order.status,
                "ACME order created"
            );

            match self
                .complete_order(&kid, &mut nonce, &order, &order_url, &fqdn, &csr_der)
                .await?
            {
                OrderOutcome::Issued(cert_pem) => {
                    // The one place a certificate leaves this client: never
                    // return one that is not for this CSR's key, whichever
                    // path (fresh finalize or an order an earlier attempt
                    // finalized) produced it.
                    if !cert_matches_csr_key(&cert_pem, &csr_der) {
                        return Err(AcmeError::ChallengeFailed(
                            "issued certificate is not for this CSR's key (order was finalized by an earlier attempt with a different key)".to_string(),
                        ));
                    }
                    info!(fqdn = %fqdn, cert_len = cert_pem.len(), "Certificate issued");
                    return Ok(CertificateBundle {
                        cert_pem,
                        private_key_pem,
                    });
                }
                OrderOutcome::StaleAuthorization(stale) => {
                    for authz_url in stale {
                        // Seen before means the server keeps handing back the
                        // same unusable authorization. Deactivate it so the
                        // next order gets a fresh one (RFC 8555 §7.5.2).
                        if !seen_stale_authz.insert(authz_url.clone()) {
                            self.deactivate_authorization(&kid, &mut nonce, &authz_url)
                                .await?;
                        }
                    }
                    warn!(attempt, fqdn = %fqdn, "Order has an unusable authorization; starting a fresh order");
                }
            }
        }

        Err(AcmeError::ChallengeFailed(format!(
            "no usable authorization after {MAX_ORDER_ATTEMPTS} orders"
        )))
    }

    /// POST-as-GET `url` and parse the JSON body.
    async fn fetch<T: serde::de::DeserializeOwned>(
        &self,
        kid: &str,
        nonce: &mut String,
        url: &str,
        what: &str,
    ) -> Result<T, AcmeError> {
        let (resp, new_nonce) =
            acme_post(&self.http, &self.account_key, url, nonce, "", Some(kid)).await?;
        *nonce = new_nonce;
        let status = resp.status();
        let body = resp
            .text()
            .await
            .map_err(|e| AcmeError::Http(format!("read {what} body: {e}")))?;
        debug!(url = %url, status = %status, body = %body, "Raw {what} response");
        if !status.is_success() {
            return Err(AcmeError::Http(format!(
                "fetch {what} failed ({status}): {body}"
            )));
        }
        serde_json::from_str(&body)
            .map_err(|e| AcmeError::Http(format!("parse {what}: {e}\n  response body: {body}")))
    }

    /// Drive one order to a certificate according to its current status.
    async fn complete_order(
        &self,
        kid: &str,
        nonce: &mut String,
        order: &AcmeOrder,
        order_url: &str,
        fqdn: &str,
        csr_der: &[u8],
    ) -> Result<OrderOutcome, AcmeError> {
        match order.status.as_str() {
            "valid" => {
                // Already finalized by an earlier attempt. The caller checks
                // its certificate is for this CSR's key.
                info!(order_url = %order_url, "Order already valid; downloading its certificate");
                let cert_pem = self.download_certificate(kid, nonce, order).await?;
                return Ok(OrderOutcome::Issued(cert_pem));
            }
            "processing" => {
                info!(order_url = %order_url, "Order already finalizing; polling");
                let cert_pem = self.await_certificate(kid, nonce, order_url).await?;
                return Ok(OrderOutcome::Issued(cert_pem));
            }
            "ready" => {
                info!(order_url = %order_url, "Order already ready; skipping challenges");
            }
            "invalid" => {
                return Ok(OrderOutcome::StaleAuthorization(
                    order.authorizations.clone(),
                ));
            }
            _ => {
                for authz_url in &order.authorizations {
                    match self
                        .complete_authorization(kid, nonce, authz_url, fqdn)
                        .await?
                    {
                        AuthzOutcome::Valid => {}
                        AuthzOutcome::Stale => {
                            return Ok(OrderOutcome::StaleAuthorization(vec![authz_url.clone()]));
                        }
                    }
                }
                info!("Authorization valid, finalizing order...");
            }
        }

        // Finalize with the CSR, then wait for the certificate.
        let finalize_payload = serde_json::json!({"csr": base64url(csr_der)}).to_string();
        let (resp, new_nonce) = acme_post(
            &self.http,
            &self.account_key,
            &order.finalize,
            nonce,
            &finalize_payload,
            Some(kid),
        )
        .await?;
        *nonce = new_nonce;
        let status = resp.status();
        if !status.is_success() {
            let body = resp.text().await.unwrap_or_default();
            return Err(AcmeError::Http(format!(
                "finalize failed ({status}): {body}"
            )));
        }

        let cert_pem = self.await_certificate(kid, nonce, order_url).await?;
        Ok(OrderOutcome::Issued(cert_pem))
    }

    /// Bring one authorization to `valid`, acting on its current state.
    async fn complete_authorization(
        &self,
        kid: &str,
        nonce: &mut String,
        authz_url: &str,
        fqdn: &str,
    ) -> Result<AuthzOutcome, AcmeError> {
        let auth: AcmeAuthorization = self.fetch(kid, nonce, authz_url, "authorization").await?;
        match auth.status.as_str() {
            "valid" => {
                info!(authz_url = %authz_url, "Authorization already valid; skipping challenge");
                return Ok(AuthzOutcome::Valid);
            }
            "pending" => {}
            other => {
                warn!(authz_url = %authz_url, status = %other, "Authorization is not usable");
                log_challenge_details(&auth, Level::WARN);
                return Ok(AuthzOutcome::Stale);
            }
        }

        let dns_challenge = auth
            .challenges
            .iter()
            .find(|c| c.challenge_type == "dns-01")
            .ok_or_else(|| {
                AcmeError::ChallengeFailed("no dns-01 challenge in authorization".to_string())
            })?;

        match dns_challenge.status.as_deref().unwrap_or("pending") {
            "pending" => {
                self.answer_dns_challenge(kid, nonce, authz_url, dns_challenge, fqdn)
                    .await?;
                Ok(AuthzOutcome::Valid)
            }
            "processing" | "valid" => {
                // An earlier attempt already answered this challenge. Posting
                // to it again is rejected ("Only pending challenges may be
                // validated"), so wait for the validation in flight.
                info!(authz_url = %authz_url, "Challenge already answered; polling authorization");
                let auth = self.await_authorization(kid, nonce, authz_url).await?;
                if auth.status == "valid" {
                    Ok(AuthzOutcome::Valid)
                } else {
                    log_challenge_details(&auth, Level::WARN);
                    Ok(AuthzOutcome::Stale)
                }
            }
            other => {
                warn!(authz_url = %authz_url, challenge_status = %other, "Challenge is not usable");
                log_challenge_details(&auth, Level::WARN);
                Ok(AuthzOutcome::Stale)
            }
        }
    }

    /// Publish the DNS-01 TXT record, answer the challenge and wait for the
    /// authorization to become valid. The TXT record is always removed.
    async fn answer_dns_challenge(
        &self,
        kid: &str,
        nonce: &mut String,
        authz_url: &str,
        dns_challenge: &AcmeChallenge,
        fqdn: &str,
    ) -> Result<(), AcmeError> {
        if dns_challenge.token.is_empty() {
            return Err(AcmeError::ChallengeFailed(
                "dns-01 challenge has no token".to_string(),
            ));
        }

        // Compute key authorization and DNS TXT value
        let thumbprint = jwk_thumbprint(&self.account_key);
        let key_auth = format!("{}.{thumbprint}", dns_challenge.token);
        let dns_value = base64url(&Sha256::digest(key_auth.as_bytes()));

        info!(
            token = %dns_challenge.token,
            thumbprint = %thumbprint,
            dns_value = %dns_value,
            "Computed DNS-01 challenge response"
        );

        // For wildcards (*.foo.example.com), the TXT record goes at
        // _acme-challenge.foo.example.com (strip the "*." prefix).
        let challenge_domain = fqdn.strip_prefix("*.").unwrap_or(fqdn);
        let txt_name = format!("_acme-challenge.{challenge_domain}");
        info!(
            txt_name = %txt_name,
            txt_value = %dns_value,
            "Setting DNS TXT record for ACME challenge"
        );

        // Delete any stale TXT records at this name before creating a new one.
        // Some providers (Cloudflare) reject identical duplicates; others
        // accumulate orphan records from previous failed attempts. Either
        // way, cleanup first means we start from a known state. See
        // issue #56 for the Cloudflare-specific failure mode.
        self.dns
            .cleanup_stale(&txt_name)
            .await
            .map_err(dns_to_acme_err)?;

        let handle = self
            .dns
            .publish_txt(&txt_name, &dns_value)
            .await
            .map_err(dns_to_acme_err)?;
        // From here on the record is removed on every path, including this
        // future being dropped (#829).
        let txt = TxtGuard {
            dns: self.dns.clone(),
            handle: Some(handle),
            txt_name: txt_name.clone(),
            cleanup: self.cleanup.clone(),
        };

        // Verify DNS propagation by polling public DNS resolvers
        if let Err(e) = self.dns.wait_for_propagation(&txt_name, &dns_value).await {
            txt.delete().await;
            return Err(dns_to_acme_err(e));
        }

        let result = self
            .respond_and_await(kid, nonce, authz_url, dns_challenge)
            .await;

        txt.delete().await;
        result
    }

    async fn respond_and_await(
        &self,
        kid: &str,
        nonce: &mut String,
        authz_url: &str,
        dns_challenge: &AcmeChallenge,
    ) -> Result<(), AcmeError> {
        info!(
            challenge_url = %dns_challenge.url,
            "Notifying ACME server that DNS challenge is ready"
        );

        let (resp, new_nonce) = acme_post(
            &self.http,
            &self.account_key,
            &dns_challenge.url,
            nonce,
            "{}",
            Some(kid),
        )
        .await?;
        *nonce = new_nonce;

        let status = resp.status();
        if !status.is_success() {
            let body = resp.text().await.unwrap_or_default();
            if body.contains(CHALLENGE_NOT_PENDING) {
                // Raced with another answer to the same challenge; its
                // validation is under way, so wait for it like any other.
                warn!(body = %body, "Challenge was already answered; polling authorization");
            } else {
                error!(
                    status = %status,
                    body = %body,
                    "ACME challenge response failed"
                );
                return Err(AcmeError::ChallengeFailed(format!(
                    "challenge response failed ({status}): {body}"
                )));
            }
        } else {
            info!("Challenge response accepted, polling authorization...");
        }

        let auth = self.await_authorization(kid, nonce, authz_url).await?;
        if auth.status != "valid" {
            log_challenge_details(&auth, Level::ERROR);
            return Err(AcmeError::ChallengeFailed(format!(
                "authorization status: {}",
                auth.status
            )));
        }
        Ok(())
    }

    /// Poll an authorization until its validation is no longer in flight.
    async fn await_authorization(
        &self,
        kid: &str,
        nonce: &mut String,
        authz_url: &str,
    ) -> Result<AcmeAuthorization, AcmeError> {
        let (auth, new_nonce): (AcmeAuthorization, String) = poll_status(
            &self.http,
            &self.account_key,
            authz_url,
            kid,
            nonce.clone(),
            MAX_POLL_ATTEMPTS,
        )
        .await?;
        *nonce = new_nonce;
        Ok(auth)
    }

    /// Poll a finalized order until it is valid, then download its certificate.
    async fn await_certificate(
        &self,
        kid: &str,
        nonce: &mut String,
        order_url: &str,
    ) -> Result<String, AcmeError> {
        let (final_order, new_nonce): (AcmeOrder, String) = poll_status(
            &self.http,
            &self.account_key,
            order_url,
            kid,
            nonce.clone(),
            MAX_POLL_ATTEMPTS,
        )
        .await?;
        *nonce = new_nonce;
        self.download_certificate(kid, nonce, &final_order).await
    }

    /// Download the certificate of a `valid` order.
    async fn download_certificate(
        &self,
        kid: &str,
        nonce: &mut String,
        order: &AcmeOrder,
    ) -> Result<String, AcmeError> {
        let cert_url = order.certificate.as_deref().ok_or_else(|| {
            AcmeError::Http(format!(
                "order completed with status '{}' but no certificate URL",
                order.status
            ))
        })?;

        let (resp, new_nonce) = acme_post(
            &self.http,
            &self.account_key,
            cert_url,
            nonce,
            "",
            Some(kid),
        )
        .await?;
        *nonce = new_nonce;

        let status = resp.status();
        if !status.is_success() {
            let body = resp.text().await.unwrap_or_default();
            return Err(AcmeError::Http(format!(
                "cert download failed ({status}): {body}"
            )));
        }

        resp.text()
            .await
            .map_err(|e| AcmeError::Http(format!("read cert body: {e}")))
    }

    /// Deactivate an authorization (RFC 8555 §7.5.2) so the server stops
    /// reusing it. Best effort: a refusal is logged, not returned.
    async fn deactivate_authorization(
        &self,
        kid: &str,
        nonce: &mut String,
        authz_url: &str,
    ) -> Result<(), AcmeError> {
        warn!(authz_url = %authz_url, "Server keeps reusing an unusable authorization; deactivating it");
        let payload = serde_json::json!({"status": "deactivated"}).to_string();
        let (resp, new_nonce) = acme_post(
            &self.http,
            &self.account_key,
            authz_url,
            nonce,
            &payload,
            Some(kid),
        )
        .await?;
        *nonce = new_nonce;
        let status = resp.status();
        if !status.is_success() {
            let body = resp.text().await.unwrap_or_default();
            warn!(status = %status, body = %body, "Authorization deactivation was refused");
        }
        Ok(())
    }
}

/// Orders to try before giving up. A server that keeps reusing an unusable
/// authorization costs two (seen once, then seen again and deactivated)
/// before the order that gets a fresh one.
const MAX_ORDER_ATTEMPTS: u32 = 4;

/// Detail ACME servers (GTS, Boulder) return when a challenge that is no
/// longer `pending` is answered again.
const CHALLENGE_NOT_PENDING: &str = r#"Only \"pending\" challenges may be validated"#;

enum OrderOutcome {
    Issued(String),
    /// The order cannot complete because of these authorizations; a fresh
    /// order is needed.
    StaleAuthorization(Vec<String>),
}

enum AuthzOutcome {
    Valid,
    /// Invalid, expired, deactivated, or failed validation started by an
    /// earlier attempt.
    Stale,
}

/// Log each challenge of an unusable authorization. `Level::WARN` for a
/// stale authorization a fresh order can recover from, `Level::ERROR` for a
/// validation this attempt started that failed.
fn log_challenge_details(auth: &AcmeAuthorization, level: Level) {
    for c in &auth.challenges {
        let error_detail = c
            .error
            .as_ref()
            .map(|e| e.to_string())
            .unwrap_or_else(|| "none".to_string());
        macro_rules! detail {
            ($mac:ident) => {
                $mac!(
                    authz_status = %auth.status,
                    challenge_type = %c.challenge_type,
                    challenge_status = c.status.as_deref().unwrap_or("unknown"),
                    challenge_url = %c.url,
                    error = %error_detail,
                    "Challenge detail in failed authorization"
                )
            };
        }
        if level == Level::ERROR {
            detail!(error);
        } else {
            detail!(warn);
        }
    }
}

/// Whether the leaf certificate in `cert_pem` carries the public key of the
/// CSR. Every certificate is checked before it is returned.
fn cert_matches_csr_key(cert_pem: &str, csr_der: &[u8]) -> bool {
    use x509_parser::certification_request::X509CertificationRequest;
    use x509_parser::prelude::FromDer;

    let Ok(leaf) = pem::parse(cert_pem) else {
        return false;
    };
    let Ok((_, cert)) = x509_parser::parse_x509_certificate(leaf.contents()) else {
        return false;
    };
    let Ok((_, csr)) = X509CertificationRequest::from_der(csr_der) else {
        return false;
    };
    cert.tbs_certificate.subject_pki.raw == csr.certification_request_info.subject_pki.raw
}

/// Deletes a published challenge TXT record. [`TxtGuard::delete`] removes it
/// inline; if the guard is dropped first (the issuance future was
/// cancelled), the delete runs in a task on the client's cleanup tracker,
/// which [`AcmeClient::shutdown`] waits on (#885).
struct TxtGuard {
    dns: Arc<dyn DnsChallengeProvider>,
    handle: Option<TxtHandle>,
    txt_name: String,
    cleanup: TaskTracker,
}

impl TxtGuard {
    async fn delete(mut self) {
        if let Some(handle) = &self.handle {
            self.dns.delete_txt(handle).await;
        }
        self.handle = None;
    }
}

impl Drop for TxtGuard {
    fn drop(&mut self) {
        let Some(handle) = self.handle.take() else {
            return;
        };
        // Only the scheduling is certain here: whether the delete completes
        // depends on the runtime staying up. Shutdown waits for it (bounded)
        // and logs if it did not finish.
        match tokio::runtime::Handle::try_current() {
            Ok(rt) => {
                warn!(
                    txt_name = %self.txt_name,
                    "ACME issuance cancelled with the challenge TXT record published; scheduled its delete"
                );
                let dns = self.dns.clone();
                self.cleanup
                    .spawn_on(async move { dns.delete_txt(&handle).await }, &rt);
            }
            Err(_) => warn!(
                txt_name = %self.txt_name,
                "ACME issuance cancelled with the challenge TXT record published and no runtime to delete it; the next issuance's stale cleanup removes it"
            ),
        }
    }
}

/// Logs a WARN naming the subdomain if issuance is dropped before it
/// finishes, so a cancellation is never silent (#829).
struct CancelGuard<'a> {
    subdomain: &'a str,
    finished: bool,
}

impl Drop for CancelGuard<'_> {
    fn drop(&mut self) {
        if !self.finished {
            warn!(subdomain = %self.subdomain, "ACME certificate issuance cancelled before completion");
        }
    }
}

#[async_trait]
impl AcmeClient for RealAcmeClient {
    async fn issue_certificate(
        &self,
        subdomain: &str,
        device_csr_der: Option<&[u8]>,
    ) -> Result<CertificateBundle, AcmeError> {
        let mut cancelled = CancelGuard {
            subdomain,
            finished: false,
        };
        let result = self
            .issue_certificate_inner(subdomain, device_csr_der)
            .await;
        cancelled.finished = true;
        if let Err(e) = &result {
            // Callers turn this into an HTTP error for the device and do not
            // log it, so without this line an issuance failure leaves no trace
            // on the relay.
            error!(subdomain = %subdomain, error = %e, "ACME certificate issuance failed");
        }
        result
    }

    /// Waits, at most `timeout`, for TXT deletes scheduled by cancelled
    /// issuances. Issuance itself is cancelled by the caller dropping it
    /// (see [`super::DetachedAcmeClient`]).
    async fn shutdown(&self, timeout: Duration) -> bool {
        self.cleanup.close();
        tokio::time::timeout(timeout, self.cleanup.wait())
            .await
            .is_ok()
    }
}

#[cfg(test)]
mod tests {
    //! Orchestration tests that verify [`RealAcmeClient`] drives the
    //! [`DnsChallengeProvider`] in the expected sequence. Cloudflare-specific
    //! HTTP tests live alongside the provider in
    //! [`crate::cloudflare_dns`].

    use super::*;
    use std::sync::Mutex;

    /// A DNS provider that records calls, returns configured results, and
    /// is injected into [`RealAcmeClient`] to exercise orchestration
    /// without a real DNS backend.
    #[derive(Default)]
    struct MockDnsProvider {
        calls: Mutex<Vec<String>>,
    }

    impl MockDnsProvider {
        fn calls(&self) -> Vec<String> {
            self.calls.lock().unwrap().clone()
        }
    }

    #[async_trait]
    impl DnsChallengeProvider for MockDnsProvider {
        async fn publish_txt(&self, name: &str, value: &str) -> Result<TxtHandle, DnsError> {
            self.calls
                .lock()
                .unwrap()
                .push(format!("publish_txt({name},{value})"));
            Ok(TxtHandle("mock-handle".to_string()))
        }

        async fn wait_for_propagation(&self, name: &str, value: &str) -> Result<(), DnsError> {
            self.calls
                .lock()
                .unwrap()
                .push(format!("wait_for_propagation({name},{value})"));
            Ok(())
        }

        async fn delete_txt(&self, handle: &TxtHandle) {
            self.calls
                .lock()
                .unwrap()
                .push(format!("delete_txt({})", handle.0));
        }

        async fn cleanup_stale(&self, name: &str) -> Result<(), DnsError> {
            self.calls
                .lock()
                .unwrap()
                .push(format!("cleanup_stale({name})"));
            Ok(())
        }
    }

    /// The RealAcmeClient constructor accepts any DnsChallengeProvider.
    /// This test just verifies the wiring compiles and an Arc<Mock> can be
    /// substituted — end-to-end flow is exercised in integration tests
    /// that hit a mock ACME server.
    #[test]
    fn accepts_mock_dns_provider() {
        let dns: Arc<dyn DnsChallengeProvider> = Arc::new(MockDnsProvider::default());
        let _client = RealAcmeClient::new(
            "https://unused/directory".to_string(),
            dns.clone(),
            "rousecontext.com".to_string(),
        );
        // Nothing else to do: issuing a cert requires a live ACME server.
        // The mock provider's `calls` accessor is exercised in tests that
        // drive `issue_certificate` against a mock ACME directory.
        let _ = MockDnsProvider::default().calls();
    }
}
