//! POST /rotate-secret -- Replace-wholesale rotation of per-integration
//! secrets.
//!
//! Authenticated via mTLS (the subdomain is extracted from the client cert).
//!
//! Behavior (see #285):
//! * The `integrations` list in the request body is the AUTHORITATIVE set
//!   of integrations the device wants live on the relay.
//! * For each integration id in the request that already has a secret in
//!   `DeviceRecord::integration_secrets`, the existing secret is preserved
//!   (so repeated rotates-with-same-set are idempotent and don't invalidate
//!   live client URLs).
//! * For each integration id in the request not yet in the stored map, a
//!   fresh `{adjective}-{integrationId}` secret is generated.
//! * For each integration id in the stored map but NOT in the request, the
//!   entry is REMOVED. This is the fix for #285: disabling an integration
//!   on-device must be able to invalidate its secret on the relay.
//! * `valid_secrets` is rebuilt from the resulting map so the SNI fast path
//!   stays in sync. An empty request list legitimately produces an empty
//!   valid-secrets map and evicts the cache entry (device stays onboarded —
//!   subdomain, account, cert, etc. are untouched).
//! * The response returns the FULL integration→secret mapping; the client
//!   treats its local store as a server-delivered mirror and replaces it
//!   wholesale.
//!
//! * `rotate_all: true` (optional, default false) forces a FRESH secret for
//!   every requested integration instead of preserving existing ones. This
//!   backs the app's "Generate new address" action: every previous URL
//!   stops working. Replaced secrets go to `stale_secrets` (rejected
//!   silently, no wake, throttle-exempt) and the fresh mints exclude every
//!   former secret (#822). Absent (older clients) keeps the preserve
//!   behaviour above.
//!
//! Transitional behavior: a legacy device registered before the
//! `integration_secrets` field existed will hit this handler with an empty
//! map. Every integration in the request will look "missing" and get a new
//! secret — equivalent to the pre-#148 wholesale rotation, one time. After
//! this call the map matches the request exactly.
//!
//! Security note: replace-wholesale means this endpoint can invalidate
//! every active client URL for a device in one call. The mTLS identity
//! requirement (#202) ensures only the device itself can trigger this.

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Extension;
use axum::Json;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::Arc;
use tracing::info;

use crate::api::register::generate_one_secret;
use crate::api::ws::DeviceIdentity;
use crate::api::{ApiError, AppState};
use crate::firestore::{DeviceFieldUpdate, DeviceRecord, FirestoreError, DEVICE_WRITE_ATTEMPTS};

#[derive(Debug, Deserialize)]
pub struct RotateSecretRequest {
    /// Integration IDs the client wants to have secrets for. This is the
    /// AUTHORITATIVE set (#285): the relay preserves existing secrets for
    /// IDs that remain in this list, mints fresh secrets for new IDs, and
    /// DROPS any previously stored secret whose id is not in this list.
    /// An empty list is valid and invalidates every active per-integration
    /// URL for this device.
    pub integrations: Vec<String>,
    /// Forced rotation: mint a fresh secret for EVERY requested integration,
    /// even ones that already have a secret. Defaults to false so clients
    /// that do not send it keep the preserve behaviour.
    #[serde(default)]
    pub rotate_all: bool,
}

#[derive(Debug, Serialize)]
pub struct RotateSecretResponse {
    pub success: bool,
    /// Full integration id → secret mapping after replace-wholesale.
    /// Exactly matches the request's integration set. The client mirrors
    /// this wholesale into its local store.
    pub secrets: HashMap<String, String>,
}

pub async fn handle_rotate_secret(
    State(state): State<Arc<AppState>>,
    device_identity: Option<Extension<DeviceIdentity>>,
    Json(req): Json<RotateSecretRequest>,
) -> Response {
    // Subdomain is ALWAYS taken from the mTLS client cert identity.
    // There is no body fallback: rotating a device's secrets is a privileged
    // operation, and accepting a subdomain from an unauthenticated request
    // body turns this endpoint into a one-shot DoS of every registered
    // integration. See issue #202.
    let subdomain = match device_identity {
        Some(Extension(identity)) => identity.subdomain,
        None => {
            return ApiError::unauthorized("Valid client certificate required").into_response();
        }
    };

    if subdomain.is_empty() {
        return ApiError::unauthorized("Client certificate missing subdomain").into_response();
    }

    // Read, rotate, and write only if no other write landed in between
    // (#945): two rotates for one device would otherwise both build on the
    // same read, and the later write would drop what the earlier one minted.
    let mut attempt = 0;
    let (record, rotation) = loop {
        attempt += 1;
        let writes_before = state.relay_state.secrets_cache_writes();
        let (mut record, read_at) = match state.firestore.get_device_versioned(&subdomain).await {
            Ok(r) => r,
            Err(FirestoreError::NotFound(_)) => {
                return ApiError::not_found("Device not found").into_response()
            }
            Err(e) => {
                return ApiError::internal(format!("Firestore lookup failed: {e}")).into_response()
            }
        };
        let rotation = rotate_record(&mut record, &req);

        // Update Firestore. Only the secret fields: a whole-record write would
        // revert anything changed since the read above, such as a concurrent
        // renewal's expiry (#943).
        let updates = [
            DeviceFieldUpdate::ValidSecrets(record.valid_secrets.clone()),
            DeviceFieldUpdate::IntegrationSecrets(record.integration_secrets.clone()),
            DeviceFieldUpdate::RetiredSecrets(record.retired_secrets.clone()),
            DeviceFieldUpdate::StaleSecrets(record.stale_secrets.clone()),
        ];
        match state
            .firestore
            .update_device_fields_if(&subdomain, &updates, read_at)
            .await
        {
            Ok(written_at) => {
                // Update the in-memory valid_secrets cache so the next SNI
                // connection for this device does not have to wait for
                // Firestore eventual consistency. A wholesale-to-empty rotate
                // caches the empty set, which the passthrough path treats as
                // "nothing is valid": every previously live URL (and any
                // guessed label) is rejected immediately, without a wake
                // (#810). Former secrets travel with it so a stale client
                // retrying a replaced URL is not counted by the wrong-secret
                // throttle (#811).
                state.relay_state.set_written_secrets_cache(
                    &subdomain,
                    record.valid_secrets.clone(),
                    record.throttle_exempt_secrets(),
                    written_at,
                    writes_before,
                );
                break (record, rotation);
            }
            Err(FirestoreError::PreconditionFailed(_)) if attempt < DEVICE_WRITE_ATTEMPTS => {}
            Err(FirestoreError::NotFound(_)) => {
                return ApiError::not_found("Device not found").into_response()
            }
            Err(e) => {
                return ApiError::internal(format!("Firestore write failed: {e}")).into_response()
            }
        }
    };

    info!(
        subdomain = %subdomain,
        requested = ?req.integrations,
        rotate_all = req.rotate_all,
        newly_generated = ?rotation.newly_generated,
        removed = ?rotation.removed,
        "Secrets replaced (replace-wholesale, #285)"
    );

    (
        StatusCode::OK,
        Json(RotateSecretResponse {
            success: true,
            secrets: record.integration_secrets,
        }),
    )
        .into_response()
}

/// What a rotate changed, for logging.
struct Rotation {
    newly_generated: Vec<String>,
    removed: Vec<String>,
}

/// Apply `req` to the secret fields of `record` (see the module docs).
fn rotate_record(record: &mut DeviceRecord, req: &RotateSecretRequest) -> Rotation {
    // Replace-wholesale (#285): the request's integration list is the
    // authoritative set. Preserve secrets for integrations carried over
    // from the previous map (idempotent for unchanged IDs), mint fresh
    // secrets for new IDs, and DROP any previously stored secret whose
    // integration id is not in the request.
    let previous = record.integration_secrets.clone();
    // Everything that routes before this rotate, for the stale list (#811).
    let previous_valid: Vec<String> = record
        .valid_secrets
        .iter()
        .chain(record.secret_prefix.iter())
        .cloned()
        .collect();
    // Last-known secret per dropped integration. On re-enable (#519) the newly
    // minted secret must differ from this value so a leaked-then-disabled URL
    // stays dead — without it, ~1/N re-enables redraw the identical secret.
    let mut retired = record.retired_secrets.clone();
    // Every former secret the device has: a fresh mint must differ from all of
    // them, not just the last retired value, so no earlier leaked-then-disabled
    // URL comes back (#519, #822). Current secrets are included too.
    let former: Vec<String> = record
        .stale_secrets
        .iter()
        .chain(record.retired_secrets.values())
        .chain(previous.values())
        .chain(previous_valid.iter())
        .cloned()
        .collect();
    let exclude: Vec<&str> = former.iter().map(String::as_str).collect();
    let mut replaced: HashMap<String, String> = HashMap::with_capacity(req.integrations.len());
    let mut newly_generated: Vec<String> = Vec::new();
    let mut rng = rand::thread_rng();
    for integration_id in &req.integrations {
        let existing = previous.get(integration_id).filter(|_| !req.rotate_all);
        if let Some(existing) = existing {
            replaced.insert(integration_id.clone(), existing.clone());
        } else {
            // Fresh mint. Exclude every former secret so the re-mint can
            // never resurrect an old (possibly leaked) URL (#519, #822).
            let secret = generate_one_secret(integration_id, &mut rng, &exclude);
            replaced.insert(integration_id.clone(), secret);
            newly_generated.push(integration_id.clone());
        }
        // Re-minting or preserving an integration means it is live again;
        // it no longer needs a retired-value memory.
        retired.remove(integration_id);
    }
    let removed: Vec<String> = previous
        .keys()
        .filter(|id| !replaced.contains_key(id.as_str()))
        .cloned()
        .collect();

    // Park the just-dropped integrations' secrets as memory (#519): they join
    // the `former` exclusion set on a later re-enable and stay throttle-exempt.
    // Overwrites any stale prior value for the same id.
    for id in &removed {
        if let Some(secret) = previous.get(id) {
            retired.insert(id.clone(), secret.clone());
        }
    }

    // Persist all shapes: the mapping is authoritative; valid_secrets is
    // derived so the SNI fast path keeps a flat membership list; retired_secrets
    // carries the dropped-secret memory across the disable→re-enable round trip.
    let valid_secrets: Vec<String> = replaced.values().cloned().collect();
    record.integration_secrets = replaced;
    record.valid_secrets = valid_secrets.clone();
    record.retired_secrets = retired;
    // Every secret that stops being valid (disabled, or replaced on
    // re-enable) is remembered as stale so a client still using it is not
    // counted by the wrong-secret throttle (#811). Separate from
    // retired_secrets, whose #519 role is unchanged.
    let no_longer_valid: Vec<String> = previous
        .values()
        .chain(previous_valid.iter())
        .filter(|s| !valid_secrets.contains(s))
        .cloned()
        .collect();
    crate::firestore::push_stale_secrets(
        &mut record.stale_secrets,
        &no_longer_valid,
        &valid_secrets,
    );

    Rotation {
        newly_generated,
        removed,
    }
}
