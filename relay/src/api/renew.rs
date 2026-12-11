//! POST /renew -- Certificate renewal.
//!
//! Two auth paths, both body-driven:
//! - Path A (signature, "mTLS-equivalent"): valid cert still held by device.
//!   Device signs the CSR DER bytes with its registered private key and sends
//!   `{ csr, subdomain, signature }`. No Firebase token needed.
//! - Path B (Firebase + signature, expired cert): `{ csr, subdomain,
//!   firebase_token, signature }`. Firebase re-authenticates the user; the
//!   signature still proves control of the registered private key.
//!
//! In both paths the subdomain is taken from the request body. `signature`
//! is verified against the public key stored at registration time.

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use p256::ecdsa::signature::Verifier;
use p256::ecdsa::{Signature, VerifyingKey};
use p256::pkcs8::DecodePublicKey;
use serde::{Deserialize, Serialize};
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use tracing::{error, warn};

use crate::api::{ApiError, AppState};

#[derive(Debug, Deserialize)]
pub struct RenewRequest {
    /// Base64-encoded DER PKCS#10 CSR.
    pub csr: String,
    /// The device's assigned subdomain.
    pub subdomain: String,
    /// Firebase ID token. Used for Path B (expired cert) on the `google` flavor.
    pub firebase_token: Option<String>,
    /// Base64-encoded DER ECDSA signature over the raw CSR DER bytes, using
    /// the device's registered private key. Always required.
    pub signature: Option<String>,

    // ── Keypair Path B (foss flavor, issue #462) ──
    /// Unix-seconds client timestamp the renewal proof was signed at. Present
    /// on the `foss` expired-cert path in lieu of a Firebase token.
    pub auth_timestamp: Option<i64>,
    /// Opaque client nonce included in the signed renewal proof.
    pub auth_nonce: Option<String>,
    /// Base64-encoded DER ECDSA signature over the canonical renewal proof
    /// message (see [`crate::keypair_auth::canonical_message`]), verified
    /// against the device's stored public key.
    pub auth_signature: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct RenewResponse {
    /// PEM-encoded ACME server certificate (Let's Encrypt, serverAuth).
    pub server_cert: String,
    /// PEM-encoded relay CA client certificate (clientAuth).
    pub client_cert: String,
    /// PEM-encoded relay CA root certificate.
    pub relay_ca_cert: String,
}

pub async fn handle_renew(
    State(state): State<Arc<AppState>>,
    Json(req): Json<RenewRequest>,
) -> Response {
    // Validate required fields
    if req.csr.is_empty() {
        return ApiError::bad_request("Missing required field: csr").into_response();
    }
    if req.subdomain.is_empty() {
        return ApiError::bad_request("Missing required field: subdomain").into_response();
    }

    let csr_der = match BASE64.decode(&req.csr) {
        Ok(bytes) => bytes,
        Err(_) => return ApiError::bad_request("Invalid Base64 in csr field").into_response(),
    };

    // Signature is always required -- it proves control of the registered
    // private key, independent of which auth path we're on.
    let sig_b64 =
        match req.signature.as_deref() {
            Some(s) if !s.is_empty() => s,
            _ => return ApiError::bad_request(
                "Missing required field: signature (or firebase_token for expired-cert renewals)",
            )
            .into_response(),
        };

    // If a Firebase token is present, verify it first so we can reject
    // renewal attempts that pretend to be an expired-cert path but hand us
    // garbage credentials. An absent token means Path A: signature alone.
    if let Some(token) = req.firebase_token.as_deref() {
        if token.is_empty() {
            return ApiError::bad_request("Missing required field: firebase_token").into_response();
        }
        let claims = match state.firebase_auth.verify_id_token(token).await {
            Ok(c) => c,
            Err(e) => {
                return ApiError::unauthorized(format!("Invalid Firebase ID token: {e}"))
                    .into_response()
            }
        };

        let record = match state.firestore.get_device(&req.subdomain).await {
            Ok(r) => r,
            Err(crate::firestore::FirestoreError::NotFound(_)) => {
                return ApiError::not_found("Device not found").into_response()
            }
            Err(e) => {
                return ApiError::internal(format!("Firestore lookup failed: {e}")).into_response()
            }
        };

        if record.firebase_uid != claims.uid {
            return ApiError::forbidden("Firebase UID does not match device record")
                .into_response();
        }
    }

    // Load device record (again for Path A; redundant but cheap for Path B)
    let record = match state.firestore.get_device(&req.subdomain).await {
        Ok(r) => r,
        Err(crate::firestore::FirestoreError::NotFound(_)) => {
            return ApiError::not_found("Device not found").into_response()
        }
        Err(e) => {
            return ApiError::internal(format!("Firestore lookup failed: {e}")).into_response()
        }
    };

    // Keypair Path B (foss, issue #462): when a keypair renewal proof is
    // supplied (in lieu of a Firebase token), verify it against the device's
    // stored public key with the bounded replay window. This is the foss
    // analogue of the Firebase re-authentication above; the CSR signature below
    // is still always checked.
    if req.auth_signature.is_some() || req.auth_timestamp.is_some() || req.auth_nonce.is_some() {
        let timestamp = match req.auth_timestamp {
            Some(t) => t,
            None => {
                return ApiError::bad_request("Missing required field: auth_timestamp")
                    .into_response()
            }
        };
        let nonce = match req.auth_nonce.as_deref() {
            Some(n) => n,
            None => {
                return ApiError::bad_request("Missing required field: auth_nonce").into_response()
            }
        };
        let auth_sig = match req.auth_signature.as_deref() {
            Some(s) if !s.is_empty() => s,
            _ => {
                return ApiError::bad_request("Missing required field: auth_signature")
                    .into_response()
            }
        };
        let public_key_der = match BASE64.decode(&record.public_key) {
            Ok(bytes) => bytes,
            Err(e) => {
                return ApiError::internal(format!("Stored public key not decodable: {e}"))
                    .into_response()
            }
        };
        let now_secs = SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);
        if let Err(e) = crate::keypair_auth::verify_proof(
            &public_key_der,
            crate::keypair_auth::PURPOSE_RENEW,
            timestamp,
            nonce,
            auth_sig,
            now_secs,
        ) {
            return ApiError::forbidden(format!("Keypair renewal proof rejected: {e}"))
                .into_response();
        }
    }

    // Verify signature over CSR DER using the registered public key.
    if let Err(e) = verify_signature(&record.public_key, &csr_der, sig_b64) {
        return ApiError::forbidden(format!("Signature verification failed: {e}")).into_response();
    }

    let subdomain = req.subdomain.clone();

    // Extract public key from CSR for client cert issuance
    let public_key_der = match crate::device_ca::extract_public_key_from_csr_der(&csr_der) {
        Ok(spki) => spki,
        Err(e) => {
            return ApiError::bad_request(format!("Failed to parse CSR: {e}")).into_response()
        }
    };

    // Issue ACME server cert using the device's CSR
    let acme_bundle = match state
        .acme
        .issue_certificate(&subdomain, Some(&csr_der))
        .await
    {
        Ok(b) => b,
        Err(crate::acme::AcmeError::RateLimited { retry_after_secs }) => {
            return ApiError::acme_rate_limited(
                "Certificate issuance rate limited",
                retry_after_secs,
            )
            .into_response();
        }
        Err(crate::acme::AcmeError::ChallengeFailed(msg)) => {
            return ApiError::acme_failure(format!("ACME DNS-01 challenge failed: {msg}"))
                .into_response();
        }
        Err(e) => {
            return ApiError::internal(format!("ACME error: {e}")).into_response();
        }
    };

    // Issue relay CA client cert using the device's public key
    let device_ca = match &state.device_ca {
        Some(ca) => ca,
        None => {
            return ApiError::internal("Device CA not configured").into_response();
        }
    };

    let base_domain = state.config.server.resolved_base_domain();

    let client_bundle = match device_ca.sign_client_cert(&public_key_der, &subdomain, &base_domain)
    {
        Ok(b) => b,
        Err(e) => {
            return ApiError::internal(format!("Failed to sign client cert: {e}")).into_response()
        }
    };

    // Update cert_expires and clear renewal_nudge_sent. This write is what
    // keeps the maintenance sweep from reclaiming the subdomain on the stale
    // expiry, and what re-arms the renewal nudge, so it must not fail
    // silently (#620): retry transient errors, then refuse to report success.
    if let Err(e) = record_renewal(state.firestore.as_ref(), &subdomain).await {
        error!(
            subdomain = %subdomain,
            error = %e,
            "Renewed certs issued but device record update failed; returning 500 so the device retries"
        );
        return ApiError::internal("Failed to record renewal").into_response();
    }
    if let Err(e) = state
        .firestore
        .set_device_last_seen(&subdomain, SystemTime::now())
        .await
    {
        warn!(subdomain = %subdomain, error = %e, "Failed to record last_seen on renew");
    }

    (
        StatusCode::OK,
        Json(RenewResponse {
            server_cert: acme_bundle.cert_pem,
            client_cert: client_bundle.cert_pem,
            relay_ca_cert: device_ca.ca_cert_pem().to_string(),
        }),
    )
        .into_response()
}

/// Attempts made at the post-issuance device-record update before `/renew`
/// gives up and returns 500.
const RECORD_RENEWAL_ATTEMPTS: u32 = 3;

/// Base delay between record-update attempts; doubles each retry.
const RECORD_RENEWAL_BACKOFF: Duration = Duration::from_millis(100);

/// Write the renewed `cert_expires` and clear `renewal_nudge_sent`, retrying
/// transient Firestore failures. Each attempt re-reads the record so the
/// whole-record write does not clobber fields changed during ACME issuance.
async fn record_renewal(
    firestore: &dyn crate::firestore::FirestoreClient,
    subdomain: &str,
) -> Result<(), crate::firestore::FirestoreError> {
    let mut attempt = 1;
    loop {
        let result = async {
            let mut record = firestore.get_device(subdomain).await?;
            record.cert_expires = SystemTime::now() + Duration::from_secs(90 * 86400);
            record.renewal_nudge_sent = None;
            firestore.put_device(subdomain, &record).await
        }
        .await;
        match result {
            Ok(()) => return Ok(()),
            Err(e) if attempt < RECORD_RENEWAL_ATTEMPTS => {
                warn!(subdomain, attempt, error = %e, "Renewal record update failed; retrying");
                tokio::time::sleep(RECORD_RENEWAL_BACKOFF * 2u32.pow(attempt - 1)).await;
                attempt += 1;
            }
            Err(e) => return Err(e),
        }
    }
}

/// Verify an ECDSA P-256 signature over the CSR bytes.
fn verify_signature(
    stored_public_key_b64: &str,
    csr_der: &[u8],
    signature_b64: &str,
) -> Result<(), String> {
    let pub_key_bytes = BASE64
        .decode(stored_public_key_b64)
        .map_err(|e| format!("invalid stored public key: {e}"))?;

    let sig_bytes = BASE64
        .decode(signature_b64)
        .map_err(|e| format!("invalid signature encoding: {e}"))?;

    let verifying_key = VerifyingKey::from_public_key_der(&pub_key_bytes)
        .map_err(|e| format!("invalid public key: {e}"))?;

    let signature =
        Signature::from_der(&sig_bytes).map_err(|e| format!("invalid signature format: {e}"))?;

    verifying_key
        .verify(csr_der, &signature)
        .map_err(|e| format!("signature mismatch: {e}"))
}
