//! POST /register -- Device registration (round 1: assign subdomain).
//! POST /register/certs -- Certificate issuance (round 2: device sends CSR).

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use p256::ecdsa::signature::Verifier;
use p256::ecdsa::{Signature, VerifyingKey};
use p256::pkcs8::DecodePublicKey;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, SystemTime};

use crate::api::{ApiError, ApiErrorResponse, AppState, ClientIp};
use crate::firestore::{
    DeviceFieldUpdate, DeviceRecord, FirestoreError, KeyBinding, PushKind, DEVICE_WRITE_ATTEMPTS,
};
use crate::unifiedpush::validate_push_endpoint;
use crate::words::adjectives;

/// Round 1: Register a device and receive a subdomain assignment.
///
/// Two auth variants (issue #462):
/// - **Firebase** (`google` flavor): `firebase_token` is present and is the
///   sole authenticator; the UID becomes the Firestore foreign key.
/// - **Keypair** (`foss` flavor): `firebase_token` is absent and the request
///   instead carries `public_key` + a signed proof (`auth_timestamp`,
///   `auth_nonce`, `auth_signature`). The relay verifies the proof with the
///   supplied key and keys the device on the key thumbprint. See
///   [`crate::keypair_auth`].
#[derive(Debug, Deserialize)]
pub struct RegisterRequest {
    /// Firebase ID token (google flavor). Absent on the keypair path.
    #[serde(default)]
    pub firebase_token: Option<String>,
    /// FCM registration token (`google` flavor). Empty/absent for `foss`
    /// devices, which supply [`Self::push_endpoint`] instead.
    #[serde(default)]
    pub fcm_token: String,
    /// UnifiedPush endpoint URL (`foss` flavor). Accepted in lieu of
    /// `fcm_token`; foss devices have no FCM token (issues #463, #469, #470).
    #[serde(default)]
    pub push_endpoint: Option<String>,
    pub signature: Option<String>,
    #[serde(default)]
    pub force_new: bool,
    /// Integration IDs the device wants secrets generated for (e.g. `outreach`,
    /// `health`). The relay generates one `{adjective}-{integrationId}` secret
    /// per entry and returns the mapping in [`RegisterResponse::secrets`].
    #[serde(default)]
    pub integrations: Vec<String>,

    // ── Keypair-auth variant (foss flavor, issue #462) ──
    /// Base64-encoded DER SubjectPublicKeyInfo (ECDSA P-256) of the device key.
    #[serde(default)]
    pub public_key: Option<String>,
    /// Unix-seconds client timestamp the proof was signed at.
    #[serde(default)]
    pub auth_timestamp: Option<i64>,
    /// Opaque client nonce included in the signed proof.
    #[serde(default)]
    pub auth_nonce: Option<String>,
    /// Base64-encoded DER ECDSA signature over the canonical proof message
    /// (see [`crate::keypair_auth::canonical_message`]).
    #[serde(default)]
    pub auth_signature: Option<String>,
}

/// Round 1 response: subdomain assigned, device should now generate CSR.
#[derive(Debug, Serialize)]
pub struct RegisterResponse {
    pub subdomain: String,
    pub relay_host: String,
    /// Map of integration id → generated secret in the form
    /// `{adjective}-{integrationId}`. Empty when the request did not list any
    /// integrations.
    #[serde(default, skip_serializing_if = "HashMap::is_empty")]
    pub secrets: HashMap<String, String>,
}

/// Generate one `{adjective}-{integrationId}` secret per integration id.
///
/// The map is keyed by integration id; the values become the device's
/// `valid_secrets` entries in Firestore and the SNI cache. No minted value is
/// in `exclude` (see [`generate_one_secret`]); a re-registering device passes
/// its former secrets so re-registration cannot revive a disabled URL (#822).
pub(crate) fn generate_integration_secrets(
    integrations: &[String],
    exclude: &[&str],
) -> HashMap<String, String> {
    let mut rng = rand::thread_rng();
    integrations
        .iter()
        .map(|id| (id.clone(), generate_one_secret(id, &mut rng, exclude)))
        .collect()
}

/// Upper bound on random adjective redraws when honoring `exclude` in
/// [`generate_one_secret`]. A device excludes at most its stale list
/// ([`crate::firestore::STALE_SECRETS_MAX`]) plus one retired and one current
/// value per integration, against ~217 adjectives, so a draw almost always
/// lands on the first or second try. Past the cap the adjective list is
/// scanned in order instead, so the loop is bounded either way.
const MAX_SECRET_REDRAWS: usize = 64;

/// Generate a single `{adjective}-{integrationId}` secret that is not in
/// `exclude`.
///
/// Callers pass every former secret the device has (its `stale_secrets`, the
/// values of `retired_secrets`, and the secrets it currently routes), so a
/// re-minted secret never equals any earlier one: a leaked-then-disabled URL
/// must stay dead (#519, #822). Values for other integrations never match and
/// are harmless. Draws at random up to [`MAX_SECRET_REDRAWS`] extra times,
/// then takes the first non-excluded adjective in list order. Only if every
/// adjective is excluded for this integration, which the bounds above make
/// unreachable, does it return an excluded value, and it logs a warning.
pub(crate) fn generate_one_secret(
    integration_id: &str,
    rng: &mut impl rand::Rng,
    exclude: &[&str],
) -> String {
    let make = |adjective: &str| format!("{adjective}-{integration_id}");
    let is_excluded = |secret: &str| exclude.contains(&secret);
    let mut secret = make(adjectives::pick_random(rng));
    let mut attempts = 0;
    while is_excluded(&secret) && attempts < MAX_SECRET_REDRAWS {
        secret = make(adjectives::pick_random(rng));
        attempts += 1;
    }
    if !is_excluded(&secret) {
        return secret;
    }
    if let Some(free) = adjectives::ADJECTIVES
        .iter()
        .map(|a| make(a))
        .find(|s| !is_excluded(s))
    {
        return free;
    }
    tracing::warn!(
        integration_id,
        excluded = exclude.len(),
        "every adjective is a former secret for this integration; reusing one"
    );
    secret
}

/// How many candidate names a new registration tries before giving up. Each
/// generated adjective-noun name is rejected only if it is already held, so
/// exhausting this bound means the pool is effectively full (or the store is
/// misbehaving); either way the registration fails rather than reusing a name.
const MAX_NEW_SUBDOMAIN_ATTEMPTS: usize = 16;

/// Which subdomain a `/register` call writes to.
enum SubdomainAssignment {
    /// The caller's identity already owns this subdomain; its own record is
    /// updated in place.
    Existing(String),
    /// The caller gets a subdomain no other device or active reservation
    /// holds. `preferred` (a reservation this caller just consumed) is tried
    /// first, then generated names.
    New { preferred: Option<String> },
}

/// Whether `candidate` may be given to a new registration: no device record
/// exists for it and no other account holds an active reservation on it.
/// `own_uid` is the registering Firebase UID, whose own reservation does not
/// count against it.
async fn subdomain_available(
    state: &AppState,
    candidate: &str,
    own_uid: Option<&str>,
) -> Result<bool, FirestoreError> {
    match state.firestore.get_device(candidate).await {
        Ok(_) => return Ok(false),
        Err(FirestoreError::NotFound(_)) => {}
        Err(e) => return Err(e),
    }
    match state.firestore.get_reservation(candidate).await {
        Ok(reservation) => Ok(reservation.expires_at <= SystemTime::now()
            || own_uid == Some(reservation.firebase_uid.as_str())),
        Err(FirestoreError::NotFound(_)) => Ok(true),
        Err(e) => Err(e),
    }
}

/// Store `record` under a subdomain that no other device holds and return
/// that subdomain.
///
/// Candidates already held are skipped, and the write itself is create-only
/// ([`crate::firestore::FirestoreClient::create_device`]), so even when two
/// registrations pick the same name concurrently only one of them gets it;
/// the other moves on to a fresh candidate. An existing record is never
/// replaced. Fails after [`MAX_NEW_SUBDOMAIN_ATTEMPTS`] candidates.
async fn claim_new_subdomain(
    state: &AppState,
    mut preferred: Option<String>,
    own_uid: Option<&str>,
    record: &DeviceRecord,
) -> Result<String, ApiErrorResponse> {
    for _ in 0..MAX_NEW_SUBDOMAIN_ATTEMPTS {
        let candidate = preferred
            .take()
            .unwrap_or_else(|| state.subdomain_generator.generate());
        match subdomain_available(state, &candidate, own_uid).await {
            Ok(true) => {}
            Ok(false) => continue,
            Err(e) => return Err(ApiError::internal(format!("Firestore lookup failed: {e}"))),
        }
        match state.firestore.create_device(&candidate, record).await {
            Ok(()) => return Ok(candidate),
            Err(FirestoreError::AlreadyExists(_)) => continue,
            Err(e) => return Err(ApiError::internal(format!("Firestore write failed: {e}"))),
        }
    }
    tracing::error!(
        attempts = MAX_NEW_SUBDOMAIN_ATTEMPTS,
        "No free subdomain found for new registration"
    );
    Err(ApiError::internal("No free subdomain available"))
}

/// Round 2: Submit CSR to receive certificates.
///
/// `firebase_token` is present for the `google` flavor (device looked up by
/// UID) and absent for the `foss` keypair flavor, where the device is looked up
/// by the thumbprint of the public key embedded in the CSR. See issue #462.
#[derive(Debug, Deserialize)]
pub struct CertRequest {
    #[serde(default)]
    pub firebase_token: Option<String>,
    /// Base64-encoded DER CSR with correct FQDN (subdomain.rousecontext.com).
    pub csr: String,
    /// Base64-encoded DER ECDSA signature over the raw CSR DER bytes, using
    /// the device's registered private key. Required when the device record
    /// already has a public key on file (re-registration / proof-of-possession
    /// path). Ignored on fresh registrations where `record.public_key` is
    /// empty. See issue #201.
    #[serde(default)]
    pub signature: Option<String>,
}

/// Round 2 response: both certificates, no private key.
#[derive(Debug, Serialize)]
pub struct CertResponse {
    pub subdomain: String,
    /// PEM-encoded ACME server certificate (Let's Encrypt, serverAuth).
    pub server_cert: String,
    /// PEM-encoded relay CA client certificate (clientAuth).
    pub client_cert: String,
    /// PEM-encoded relay CA root certificate.
    pub relay_ca_cert: String,
    pub relay_host: String,
}

/// The authenticated identity behind a `/register` request, after auth has
/// been verified. Abstracts the two flavors so the rest of the handler is
/// auth-agnostic. See issue #462.
enum RegisterIdentity {
    /// `google` flavor: keyed on the Firebase UID. Carries the raw token so the
    /// re-registration proof (signature over the token bytes) can be checked.
    Firebase { uid: String, token: String },
    /// `foss` flavor: keyed on the public-key thumbprint. Possession of the key
    /// was already proven by the verified registration proof, so no separate
    /// re-registration signature is required.
    Keypair { thumbprint: String },
}

/// Resolve a device's push target from a `/register` request.
///
/// Accepts EITHER a non-empty `fcm_token` (→ [`PushKind::Fcm`]) OR a non-empty
/// UnifiedPush `push_endpoint` (→ [`PushKind::UnifiedPush`]); `fcm_token` wins
/// if both are present (preserving existing `google` behavior). Returns the
/// chosen `(push_kind, fcm_token, push_endpoint)` tuple, or an error message
/// when neither is supplied. Closes the #469/#470 gap where `foss` devices —
/// which have no FCM token — could not register.
fn resolve_register_push_target(
    fcm_token: &str,
    push_endpoint: Option<&str>,
) -> Result<(PushKind, String, String), &'static str> {
    if !fcm_token.is_empty() {
        return Ok((PushKind::Fcm, fcm_token.to_string(), String::new()));
    }
    if let Some(endpoint) = push_endpoint.filter(|e| !e.is_empty()) {
        validate_push_endpoint(endpoint)?;
        return Ok((PushKind::UnifiedPush, String::new(), endpoint.to_string()));
    }
    Err("Provide either a non-empty fcm_token or a non-empty push_endpoint")
}

/// Current Unix time in whole seconds (saturating at 0 before the epoch).
fn now_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Resolve and verify the caller's identity from the request. Returns the
/// verified [`RegisterIdentity`], or the `(status, body)` pair of the error the
/// caller should return.
///
/// The error type is [`ApiErrorResponse`] rather than a built [`Response`] so
/// that this `Result` stays narrow (`clippy::result_large_err`); the caller
/// renders it with the same `IntoResponse` impl the constructors' output has
/// always used, so status codes and bodies are unchanged.
async fn resolve_register_identity(
    state: &Arc<AppState>,
    req: &RegisterRequest,
) -> Result<RegisterIdentity, ApiErrorResponse> {
    // Firebase path takes precedence when a token is present.
    if let Some(token) = req.firebase_token.as_deref().filter(|t| !t.is_empty()) {
        let claims = state
            .firebase_auth
            .verify_id_token(token)
            .await
            .map_err(|e| ApiError::unauthorized(format!("Invalid Firebase ID token: {e}")))?;
        return Ok(RegisterIdentity::Firebase {
            uid: claims.uid,
            token: token.to_string(),
        });
    }

    // Keypair path (foss): public key + signed proof.
    let public_key_b64 = req
        .public_key
        .as_deref()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            ApiError::bad_request(
                "Missing auth: provide firebase_token, or public_key + auth proof",
            )
        })?;
    let public_key_der = BASE64
        .decode(public_key_b64)
        .map_err(|_| ApiError::bad_request("Invalid Base64 in public_key field"))?;
    let timestamp = req
        .auth_timestamp
        .ok_or_else(|| ApiError::bad_request("Missing required field: auth_timestamp"))?;
    let nonce = req
        .auth_nonce
        .as_deref()
        .ok_or_else(|| ApiError::bad_request("Missing required field: auth_nonce"))?;
    let signature = req
        .auth_signature
        .as_deref()
        .ok_or_else(|| ApiError::bad_request("Missing required field: auth_signature"))?;

    let thumbprint = crate::keypair_auth::verify_proof(
        &public_key_der,
        crate::keypair_auth::PURPOSE_REGISTER,
        timestamp,
        nonce,
        signature,
        now_unix_secs(),
    )
    .map_err(|e| ApiError::forbidden(format!("Keypair proof rejected: {e}")))?;

    Ok(RegisterIdentity::Keypair { thumbprint })
}

/// Round 1: POST /register
///
/// Device authenticates with either a Firebase ID token (`google`) or a keypair
/// proof (`foss`), plus an fcm_token. Relay assigns a subdomain and stores the
/// device record. The device then generates a keypair + CSR with the assigned
/// subdomain and calls POST /register/certs.
pub async fn handle_register(
    State(state): State<Arc<AppState>>,
    client_ip: Option<Extension<ClientIp>>,
    Json(req): Json<RegisterRequest>,
) -> Response {
    // 0. Per-client-IP admission before any auth or Firestore work. The
    //    connection handler always sets `ClientIp`; the in-process test
    //    router may not, in which case all requests share one bucket.
    let ip_key = client_ip
        .map(|Extension(ClientIp(ip))| ip.to_string())
        .unwrap_or_else(|| "unknown".to_string());
    if let Err(retry_after) = state.register_rate_limiter.try_acquire(&ip_key) {
        return ApiError::rate_limited("Too many registrations from this address", retry_after)
            .into_response();
    }

    // 1. Resolve the push target: accept EITHER an FCM token (`google`) OR a
    //    UnifiedPush endpoint (`foss`). At least one is required.
    let (push_kind, fcm_token, push_endpoint) =
        match resolve_register_push_target(&req.fcm_token, req.push_endpoint.as_deref()) {
            Ok(target) => target,
            Err(msg) => return ApiError::bad_request(msg).into_response(),
        };

    // 2. Resolve + verify the caller's identity (Firebase token or keypair proof).
    let identity = match resolve_register_identity(&state, &req).await {
        Ok(id) => id,
        Err(err) => return err.into_response(),
    };

    // 3. Check if this identity already has a subdomain.
    let existing = match &identity {
        RegisterIdentity::Firebase { uid, .. } => state.firestore.find_device_by_uid(uid).await,
        RegisterIdentity::Keypair { thumbprint } => {
            state.firestore.find_device_by_thumbprint(thumbprint).await
        }
    };
    let existing = match existing {
        Ok(existing) => existing,
        Err(e) => {
            return ApiError::internal(format!("Firestore lookup failed: {e}")).into_response()
        }
    };

    // The key already bound to this identity, if any. Carried into the new
    // record on `force_new` rotation, so re-registration never resets a bound
    // key to the awaiting-first-key state. (Re-registration in place keeps the
    // key of the record it rewrites.)
    let mut carried_key: Option<(String, KeyBinding, SystemTime)> = None;
    // The key that proved possession for a Firebase re-registration.
    let mut verified_key: Option<String> = None;

    let assignment = if let Some((existing_subdomain, existing_record)) = existing {
        // Re-registration or rotation. For Firebase, a signature over the token
        // bytes proves key possession (the token alone is bearer-only). For the
        // keypair path, the registration proof already proved possession.
        if let RegisterIdentity::Firebase { token, .. } = &identity {
            if let Err(err) = verify_reregistration(&existing_record.public_key, token, &req) {
                return err.into_response();
            }
            verified_key = Some(existing_record.public_key.clone());
        }

        carried_key = Some((
            existing_record.public_key.clone(),
            existing_record.key_binding,
            existing_record.cert_expires,
        ));

        if req.force_new {
            // Subdomain rotation: check 30-day cooldown
            let cooldown_days = state
                .config
                .limits
                .subdomain_rotation_cooldown_days
                .unwrap_or(30);
            let cooldown = Duration::from_secs(cooldown_days as u64 * 86400);
            if let Some(last_rotation) = existing_record.last_rotation {
                if let Ok(elapsed) = SystemTime::now().duration_since(last_rotation) {
                    if elapsed < cooldown {
                        let remaining = cooldown - elapsed;
                        return ApiError::cooldown(
                            "Subdomain rotation cooldown not expired",
                            remaining.as_secs(),
                        )
                        .into_response();
                    }
                }
            }

            // Delete old subdomain's DNS records (best-effort, log but don't block)
            if let Err(e) = state
                .dns
                .delete_subdomain_records(&existing_subdomain)
                .await
            {
                tracing::warn!(
                    old_subdomain = %existing_subdomain,
                    error = %e,
                    "Failed to delete old DNS records during rotation (non-fatal)"
                );
            }

            // Delete old Firestore device record
            if let Err(e) = state.firestore.delete_device(&existing_subdomain).await {
                return ApiError::internal(format!("Failed to delete old device record: {e}"))
                    .into_response();
            }

            // Move to a new subdomain
            SubdomainAssignment::New { preferred: None }
        } else {
            // Re-registration: reuse existing subdomain.
            SubdomainAssignment::Existing(existing_subdomain)
        }
    } else {
        // New registration. The reservation flow (POST /request-subdomain) is
        // Firebase-only: it keys reservations on the UID. Keypair (foss) devices
        // skip reservation and go straight to generation. Either way the name
        // is only used if no other device holds it (see `claim_new_subdomain`).
        //
        // If this UID holds an active (non-expired) reservation, consume it:
        // adopt the reserved subdomain and delete the reservation (single-use).
        // Otherwise, fall through to the generator path.
        //
        // Errors looking up or deleting reservations are non-fatal: we log
        // and fall back to generation so /register never fails just because
        // the reservation bookkeeping had a hiccup.
        let uid = match &identity {
            RegisterIdentity::Firebase { uid, .. } => Some(uid.as_str()),
            RegisterIdentity::Keypair { .. } => None,
        };
        let preferred = match uid {
            None => None,
            Some(uid) => match state.firestore.find_reservation_by_uid(uid).await {
                Ok(Some((reserved_subdomain, reservation)))
                    if reservation.expires_at > SystemTime::now() =>
                {
                    if let Err(e) = state
                        .firestore
                        .delete_reservation(&reserved_subdomain)
                        .await
                    {
                        tracing::warn!(
                            subdomain = %reserved_subdomain,
                            error = %e,
                            "Failed to delete consumed reservation (non-fatal)"
                        );
                    }
                    Some(reserved_subdomain)
                }
                Ok(Some((expired_subdomain, _))) => {
                    // Expired reservation: best-effort cleanup, then generate.
                    if let Err(e) = state.firestore.delete_reservation(&expired_subdomain).await {
                        tracing::warn!(
                            subdomain = %expired_subdomain,
                            error = %e,
                            "Failed to delete expired reservation (non-fatal)"
                        );
                    }
                    None
                }
                Ok(None) => None,
                Err(e) => {
                    tracing::warn!(
                        error = %e,
                        "Reservation lookup failed; falling back to generator"
                    );
                    None
                }
            },
        };
        SubdomainAssignment::New { preferred }
    };

    // 4. Store the device record. A brand-new identity awaits its first key,
    //    which round 2 binds (for the keypair path the round-2 CSR's public
    //    key is matched to this record by its thumbprint). An existing
    //    identity keeps the key, binding state and cert expiry it already has.
    //    A new subdomain is claimed with a create-only write; only the
    //    caller's own existing record is ever updated in place.
    let token = match &identity {
        RegisterIdentity::Firebase { token, .. } => Some(token.clone()),
        RegisterIdentity::Keypair { .. } => None,
    };
    let (firebase_uid, key_thumbprint) = match identity {
        RegisterIdentity::Firebase { uid, .. } => (uid, None),
        RegisterIdentity::Keypair { thumbprint } => (String::new(), Some(thumbprint)),
    };
    // The record for `secrets` (one per requested integration id; the relay
    // is the sole source of truth for the adjective list and generated
    // values), with `stale` former secrets and `key` carried over. Persists
    // both the integration-keyed map (authoritative for merge-missing
    // rotation) and the flat list used by the SNI fast path.
    let build_record =
        |secrets: &HashMap<String, String>,
         stale: Vec<String>,
         (public_key, key_binding, cert_expires): (String, KeyBinding, SystemTime)| {
            DeviceRecord {
                fcm_token: fcm_token.clone(),
                firebase_uid: firebase_uid.clone(),
                key_thumbprint: key_thumbprint.clone(),
                public_key,
                key_binding,
                cert_expires,
                registered_at: SystemTime::now(),
                last_seen: None,
                last_rotation: if req.force_new {
                    Some(SystemTime::now())
                } else {
                    None
                },
                renewal_nudge_sent: None,
                secret_prefix: None,
                push_kind,
                push_endpoint: push_endpoint.clone(),
                valid_secrets: secrets.values().cloned().collect(),
                integration_secrets: secrets.clone(),
                retired_secrets: HashMap::new(),
                stale_secrets: stale,
            }
        };

    let (subdomain, secrets_map) = match assignment {
        SubdomainAssignment::Existing(subdomain) => {
            // Rewrite the record only if nothing wrote it since it was read,
            // so a renewal landing in between keeps its expiry (#945).
            let mut attempt = 0;
            loop {
                attempt += 1;
                let writes_before = state.relay_state.secrets_cache_writes();
                let (current, read_at) =
                    match state.firestore.get_device_versioned(&subdomain).await {
                        Ok(r) => r,
                        Err(e) => {
                            return ApiError::internal(format!("Firestore lookup failed: {e}"))
                                .into_response()
                        }
                    };
                // The precondition only covers writes after this read: the
                // record must still be the caller's, and if its key changed
                // since the signature was checked, the new key must sign too.
                let owned = if key_thumbprint.is_some() {
                    current.key_thumbprint == key_thumbprint
                } else {
                    current.firebase_uid == firebase_uid
                };
                if !owned {
                    return ApiError::internal("Device record changed during registration")
                        .into_response();
                }
                if let Some(token) = &token {
                    if verified_key.as_ref() != Some(&current.public_key) {
                        if let Err(err) = verify_reregistration(&current.public_key, token, &req) {
                            return err.into_response();
                        }
                        verified_key = Some(current.public_key.clone());
                    }
                }
                let (secrets, stale) = reregistration_secrets(&current, &req.integrations);
                let key = (
                    current.public_key.clone(),
                    current.key_binding,
                    current.cert_expires,
                );
                let record = build_record(&secrets, stale, key);
                match state
                    .firestore
                    .put_device_if(&subdomain, &record, read_at)
                    .await
                {
                    Ok(written_at) => {
                        // Seed the in-memory valid_secrets cache so SNI
                        // routing picks up the new secrets without waiting for
                        // Firestore eventual consistency.
                        state.relay_state.set_written_secrets_cache(
                            &subdomain,
                            record.valid_secrets.clone(),
                            record.throttle_exempt_secrets(),
                            written_at,
                            writes_before,
                        );
                        break (subdomain, secrets);
                    }
                    Err(FirestoreError::PreconditionFailed(_))
                        if attempt < DEVICE_WRITE_ATTEMPTS => {}
                    Err(e) => {
                        return ApiError::internal(format!("Firestore write failed: {e}"))
                            .into_response()
                    }
                }
            }
        }
        SubdomainAssignment::New { preferred } => {
            let secrets = generate_integration_secrets(&req.integrations, &[]);
            let key = carried_key.unwrap_or((
                String::new(),
                KeyBinding::AwaitingFirstKey,
                SystemTime::UNIX_EPOCH,
            ));
            let record = build_record(&secrets, Vec::new(), key);
            let own_uid = Some(record.firebase_uid.as_str()).filter(|u| !u.is_empty());
            let subdomain = match claim_new_subdomain(&state, preferred, own_uid, &record).await {
                Ok(subdomain) => subdomain,
                Err(err) => return err.into_response(),
            };
            // Seed the in-memory valid_secrets cache so SNI routing picks up
            // freshly registered secrets without waiting for Firestore
            // eventual consistency.
            state.relay_state.set_secrets_cache(
                &subdomain,
                record.valid_secrets.clone(),
                record.throttle_exempt_secrets(),
            );
            (subdomain, secrets)
        }
    };

    // 5. Return subdomain, relay host, and the generated secrets map
    (
        StatusCode::OK,
        Json(RegisterResponse {
            subdomain,
            relay_host: state.config.server.relay_hostname.clone(),
            secrets: secrets_map,
        }),
    )
        .into_response()
}

/// Check the signature over the Firebase `token` that a re-registration must
/// carry, against the device's bound `public_key`.
fn verify_reregistration(
    public_key: &str,
    token: &str,
    req: &RegisterRequest,
) -> Result<(), ApiErrorResponse> {
    let sig_b64 = match &req.signature {
        Some(s) if !s.is_empty() => s,
        _ => {
            return Err(ApiError::forbidden(
                "Signature required for re-registration",
            ))
        }
    };
    verify_signature(public_key, token.as_bytes(), sig_b64)
        .map_err(|e| ApiError::forbidden(format!("Signature verification failed: {e}")))
}

/// Fresh secrets for `integrations` on a device re-registering in place over
/// `existing`, and its resulting stale list. Every secret is re-minted, so
/// the old ones become stale (#811); the record is rewritten with no
/// retired_secrets, so those values (older than the current secrets) join the
/// stale list too.
fn reregistration_secrets(
    existing: &DeviceRecord,
    integrations: &[String],
) -> (HashMap<String, String>, Vec<String>) {
    let old: Vec<String> = existing
        .valid_secrets
        .iter()
        .chain(existing.secret_prefix.iter())
        .cloned()
        .collect();
    // Exclude every secret the record held, read before any mutation: the
    // push below trims the stale list to the cap and would drop its oldest
    // entries (#822).
    let former: Vec<&str> = existing
        .stale_secrets
        .iter()
        .chain(existing.retired_secrets.values())
        .chain(&old)
        .map(String::as_str)
        .collect();
    let secrets = generate_integration_secrets(integrations, &former);
    let mut stale = existing.stale_secrets.clone();
    crate::firestore::push_stale_secrets(
        &mut stale,
        existing.retired_secrets.values().chain(&old),
        &[],
    );
    // A fresh draw could repeat an old value; valid wins, so drop overlaps.
    let valid: Vec<String> = secrets.values().cloned().collect();
    crate::firestore::push_stale_secrets(&mut stale, &[], &valid);
    (secrets, stale)
}

/// Round 2: POST /register/certs
///
/// Device sends its CSR (containing its public key with the correct FQDN).
/// Relay issues an ACME server cert and a relay CA client cert, both using
/// the device's public key.
pub async fn handle_register_certs(
    State(state): State<Arc<AppState>>,
    Json(req): Json<CertRequest>,
) -> Response {
    // 1. Validate required fields
    if req.csr.is_empty() {
        return ApiError::bad_request("Missing required field: csr").into_response();
    }

    // 2. Decode CSR
    let csr_der = match BASE64.decode(&req.csr) {
        Ok(bytes) => bytes,
        Err(_) => return ApiError::bad_request("Invalid Base64 in csr field").into_response(),
    };

    // 3. Resolve the device + subdomain by identity.
    //
    // Firebase (google): verify the token and look up by UID. Keypair (foss):
    // no token; the device is identified by the thumbprint of the public key in
    // the CSR. The thumbprint match against the round-1 record establishes
    // identity, and the CSR self-signature (verified below) proves possession.
    let (subdomain, record) = if let Some(token) =
        req.firebase_token.as_deref().filter(|t| !t.is_empty())
    {
        let claims = match state.firebase_auth.verify_id_token(token).await {
            Ok(c) => c,
            Err(e) => {
                return ApiError::unauthorized(format!("Invalid Firebase ID token: {e}"))
                    .into_response()
            }
        };
        match state.firestore.find_device_by_uid(&claims.uid).await {
            Ok(Some(pair)) => pair,
            Ok(None) => {
                return ApiError::not_found(
                    "No device registered for this UID. Call POST /register first.",
                )
                .into_response()
            }
            Err(e) => {
                return ApiError::internal(format!("Firestore lookup failed: {e}")).into_response()
            }
        }
    } else {
        // Keypair path needs the CSR's public key to derive the identity.
        let public_key_der = match crate::device_ca::extract_public_key_from_csr_der(&csr_der) {
            Ok(spki) => spki,
            Err(e) => {
                return ApiError::bad_request(format!("Failed to parse CSR: {e}")).into_response()
            }
        };
        let thumbprint = crate::keypair_auth::thumbprint(&public_key_der);
        match state.firestore.find_device_by_thumbprint(&thumbprint).await {
            Ok(Some(pair)) => pair,
            Ok(None) => {
                return ApiError::not_found(
                    "No device registered for this key. Call POST /register first.",
                )
                .into_response()
            }
            Err(e) => {
                return ApiError::internal(format!("Firestore lookup failed: {e}")).into_response()
            }
        }
    };

    // 4. Extract the CSR public key (also verifies the CSR self-signature). For
    //    the Firebase path this is where a malformed CSR is rejected — after the
    //    device lookup, preserving the prior ordering.
    let public_key_der = match crate::device_ca::extract_public_key_from_csr_der(&csr_der) {
        Ok(spki) => spki,
        Err(e) => {
            return ApiError::bad_request(format!("Failed to parse CSR: {e}")).into_response()
        }
    };
    let public_key_b64 = BASE64.encode(&public_key_der);

    // 4a. Proof-of-possession check (issue #201).
    //
    // Unless the record is still awaiting its first key — i.e. no prior
    // /register/certs round 2 has bound one — require the caller to sign the
    // raw CSR DER bytes with the registered private key. This prevents an
    // attacker who only holds a valid Firebase ID token from re-issuing a
    // relay-CA client cert with an attacker-controlled key. (On the keypair
    // path the CSR thumbprint already had to match the registered identity, so
    // this is belt-and-suspenders, but it stays uniform across both flavors.)
    //
    // Fresh registrations (`awaits_first_key`) still work without a
    // signature: round 2 is the step that binds the key for the first time.
    // Any other record — including a bound one with no stored key — needs the
    // signature, and fails verification if there is no key to check it with.
    if !record.awaits_first_key() {
        let sig_b64 = match req.signature.as_deref() {
            Some(s) if !s.is_empty() => s,
            _ => {
                return ApiError::forbidden(
                    "Signature required: device already has a registered key. \
                     Sign the CSR DER with the registered private key, or use /renew.",
                )
                .into_response()
            }
        };
        if let Err(e) = verify_signature(&record.public_key, &csr_der, sig_b64) {
            return ApiError::forbidden(format!("Signature verification failed: {e}"))
                .into_response();
        }
    }

    // 6. Issue ACME server cert using the device's CSR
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

    // 7. Issue relay CA client cert using the device's public key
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

    // 8. Update device record with public key and cert expiry. Only these
    //    fields: the record was read before ACME issuance, and writing it back
    //    whole would revert a rotate that landed meanwhile (#943).
    let updates = [
        DeviceFieldUpdate::PublicKey(public_key_b64),
        DeviceFieldUpdate::KeyBinding(KeyBinding::Bound),
        DeviceFieldUpdate::CertExpires(SystemTime::now() + Duration::from_secs(90 * 86400)),
    ];
    if let Err(e) = state
        .firestore
        .update_device_fields(&subdomain, &updates)
        .await
    {
        return ApiError::internal(format!("Firestore write failed: {e}")).into_response();
    }

    // 9. Return both certs
    (
        StatusCode::OK,
        Json(CertResponse {
            subdomain,
            server_cert: acme_bundle.cert_pem,
            client_cert: client_bundle.cert_pem,
            relay_ca_cert: device_ca.ca_cert_pem().to_string(),
            relay_host: state.config.server.relay_hostname.clone(),
        }),
    )
        .into_response()
}

/// Verify an ECDSA P-256 signature over the given data.
fn verify_signature(
    stored_public_key_b64: &str,
    data: &[u8],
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
        .verify(data, &signature)
        .map_err(|e| format!("signature mismatch: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generate_one_secret_has_expected_shape_without_exclusion() {
        let mut rng = rand::thread_rng();
        for _ in 0..100 {
            let secret = generate_one_secret("outreach", &mut rng, &[]);
            assert!(
                secret.ends_with("-outreach"),
                "secret {secret:?} should end with -outreach"
            );
            let adjective = secret.strip_suffix("-outreach").unwrap();
            assert!(
                adjectives::ADJECTIVES.contains(&adjective),
                "adjective {adjective:?} not in list"
            );
        }
    }

    #[test]
    fn generate_one_secret_never_returns_excluded_value() {
        // #519: re-minting an integration's secret must never collide with the
        // prior value. Draw many times against a real adjective so the ~1/N
        // collision would surface without the exclusion loop.
        let mut rng = rand::thread_rng();
        let prior = "brave-outreach";
        for _ in 0..10_000 {
            let secret = generate_one_secret("outreach", &mut rng, &[prior]);
            assert_ne!(
                secret, prior,
                "re-minted secret must differ from the excluded prior value"
            );
            assert!(secret.ends_with("-outreach"));
        }
    }

    #[test]
    fn generate_one_secret_exclude_unrelated_value_is_noop() {
        // Excluding a value that this integration could never produce (wrong
        // suffix) leaves the normal draw untouched.
        let mut rng = rand::thread_rng();
        let secret = generate_one_secret("outreach", &mut rng, &["brave-health"]);
        assert!(secret.ends_with("-outreach"));
    }

    /// Every adjective's `-outreach` secret except those in `keep`.
    fn all_outreach_secrets_except(keep: &[&str]) -> Vec<String> {
        adjectives::ADJECTIVES
            .iter()
            .filter(|a| !keep.contains(a))
            .map(|a| format!("{a}-outreach"))
            .collect()
    }

    #[test]
    fn generate_one_secret_never_returns_any_former_value() {
        // #822: every former value is excluded, not just the previous one.
        // With all but three adjectives excluded, a seeded RNG collides on
        // nearly every draw, so this exercises both the redraw loop and the
        // in-order scan fallback, deterministically.
        use rand::SeedableRng;
        let keep = ["brave", "calm", "zesty"];
        let former = all_outreach_secrets_except(&keep);
        let exclude: Vec<&str> = former.iter().map(String::as_str).collect();
        for seed in 0..500 {
            let mut rng = rand::rngs::StdRng::seed_from_u64(seed);
            let secret = generate_one_secret("outreach", &mut rng, &exclude);
            let adjective = secret.strip_suffix("-outreach").unwrap();
            assert!(
                keep.contains(&adjective),
                "seed {seed}: minted former secret {secret:?}"
            );
        }
    }

    #[test]
    fn generate_one_secret_falls_back_to_the_only_free_adjective() {
        // A degenerate RNG that always draws the first adjective: the bounded
        // redraws all collide and the scan must find the single free value.
        let former = all_outreach_secrets_except(&["zesty"]);
        let exclude: Vec<&str> = former.iter().map(String::as_str).collect();
        let mut rng = rand::rngs::mock::StepRng::new(0, 0);
        assert_eq!(
            generate_one_secret("outreach", &mut rng, &exclude),
            "zesty-outreach"
        );
    }

    #[test]
    fn generate_one_secret_terminates_when_everything_is_excluded() {
        // Unreachable in practice; must still return rather than spin.
        let former = all_outreach_secrets_except(&[]);
        let exclude: Vec<&str> = former.iter().map(String::as_str).collect();
        let mut rng = rand::rngs::mock::StepRng::new(0, 0);
        let secret = generate_one_secret("outreach", &mut rng, &exclude);
        assert!(secret.ends_with("-outreach"));
    }

    #[test]
    fn push_target_prefers_fcm_token() {
        let (kind, fcm, ep) =
            resolve_register_push_target("fcm-tok", Some("https://ntfy.sh/x")).unwrap();
        assert_eq!(kind, PushKind::Fcm);
        assert_eq!(fcm, "fcm-tok");
        assert!(ep.is_empty());
    }

    #[test]
    fn push_target_accepts_endpoint_without_fcm_token() {
        let (kind, fcm, ep) =
            resolve_register_push_target("", Some("https://ntfy.sh/up123")).unwrap();
        assert_eq!(kind, PushKind::UnifiedPush);
        assert!(fcm.is_empty());
        assert_eq!(ep, "https://ntfy.sh/up123");
    }

    #[test]
    fn push_target_rejects_when_neither_present() {
        assert!(resolve_register_push_target("", None).is_err());
        assert!(resolve_register_push_target("", Some("")).is_err());
    }

    #[test]
    fn push_target_rejects_ssrf_endpoints() {
        // SSRF guard: the relay POSTs to device-supplied URLs; internal/metadata
        // targets must be rejected at registration time.
        let bad = [
            "http://ntfy.sh/x",                   // non-https
            "https://127.0.0.1/x",                // loopback
            "https://169.254.169.254/meta",       // GCP/AWS metadata
            "https://10.0.0.1/x",                 // RFC1918
            "https://192.168.1.1/x",              // RFC1918
            "https://172.16.0.1/x",               // RFC1918
            "https://localhost/x",                // loopback hostname
            "https://metadata.google.internal/x", // internal DNS name
        ];
        for endpoint in &bad {
            assert!(
                resolve_register_push_target("", Some(endpoint)).is_err(),
                "expected rejection for: {endpoint}"
            );
        }
    }
}
