//! Firestore client abstraction for device records and pending certs.
//!
//! Uses a trait so tests can substitute a mock implementation without
//! hitting the real Firestore REST API.

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::time::SystemTime;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum FirestoreError {
    #[error("document not found: {0}")]
    NotFound(String),
    #[error("http error: {0}")]
    Http(String),
    #[error("serialization error: {0}")]
    Serialization(String),
    /// A create-only write found the document already present. Returned by
    /// [`FirestoreClient::create_device`]; the existing document is untouched.
    #[error("document already exists: {0}")]
    AlreadyExists(String),
    /// [`FirestoreClient::update_device_fields`] was given no fields. Never
    /// sent: a PATCH with an empty update mask would replace the whole
    /// document with an empty one.
    #[error("no fields to update: {0}")]
    EmptyUpdate(String),
    /// A conditional write found the document changed since the
    /// [`UpdateTime`] it was based on (Firestore `FAILED_PRECONDITION`). The
    /// document is untouched; read it again before deciding what to write.
    #[error("document changed since it was read: {0}")]
    PreconditionFailed(String),
}

/// When a device document was last written: Firestore's `updateTime`.
///
/// Every write to a document moves it forward, so it orders the writes to one
/// document. Read with the record and passed back to a conditional write
/// (`put_device_if`, `update_device_fields_if`, `delete_device_if`), it makes
/// that write fail with [`FirestoreError::PreconditionFailed`] instead of
/// landing over a newer record (#945).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct UpdateTime(pub SystemTime);

impl UpdateTime {
    /// The update time of a write to a document last written at `previous`
    /// (`None` for a new document), for in-memory clients: the current time,
    /// but always later than `previous`, as Firestore guarantees.
    pub fn next(previous: Option<UpdateTime>) -> UpdateTime {
        let now = SystemTime::now();
        UpdateTime(match previous {
            Some(UpdateTime(prev)) if now <= prev => prev + std::time::Duration::from_micros(1),
            _ => now,
        })
    }
}

/// How many times a handler reads a device record and attempts its
/// conditional write before giving up because other writes keep landing in
/// between (#945).
pub const DEVICE_WRITE_ATTEMPTS: usize = 3;

/// Which push transport the relay uses to wake a device.
///
/// `google`-flavor devices use FCM (the wake target is
/// [`DeviceRecord::fcm_token`]); `foss`-flavor devices use UnifiedPush (the
/// target is [`DeviceRecord::push_endpoint`], an HTTP POST URL). Defaults to
/// [`PushKind::Fcm`] so Firestore documents written before this field existed
/// keep waking via FCM. See issue #463.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum PushKind {
    #[default]
    Fcm,
    UnifiedPush,
}

impl PushKind {
    /// Wire string used in Firestore documents and the inbound WS control
    /// message (`"fcm"` / `"unifiedpush"`).
    pub fn as_wire(&self) -> &'static str {
        match self {
            PushKind::Fcm => "fcm",
            PushKind::UnifiedPush => "unifiedpush",
        }
    }

    /// Parse the wire string. Returns `None` for unrecognised values.
    pub fn from_wire(s: &str) -> Option<PushKind> {
        match s {
            "fcm" => Some(PushKind::Fcm),
            "unifiedpush" => Some(PushKind::UnifiedPush),
            _ => None,
        }
    }
}

/// Whether a device record has had its public key bound yet.
///
/// Only a record created by round-1 `/register` for a brand-new device starts
/// as [`KeyBinding::AwaitingFirstKey`]; round-2 `/register/certs` moves it to
/// [`KeyBinding::Bound`] and nothing moves it back. While awaiting, the first
/// `/register/certs` may bind a key without a signature. Once bound, every
/// later issuance must be signed by the bound key (or go through `/renew`).
///
/// The state is explicit rather than inferred from an empty `public_key`, so
/// that no write that happens to leave `public_key` empty can make a bound
/// record accept an unsigned key again. Stored documents written before this
/// field existed are read as bound when they carry a key (see
/// [`KeyBinding::infer_legacy`]).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum KeyBinding {
    AwaitingFirstKey,
    Bound,
}

impl KeyBinding {
    /// Wire string used in Firestore documents.
    pub fn as_wire(&self) -> &'static str {
        match self {
            KeyBinding::AwaitingFirstKey => "awaiting_first_key",
            KeyBinding::Bound => "bound",
        }
    }

    /// Parse a stored value. A missing field is resolved by
    /// [`Self::infer_legacy`]; an unrecognised value reads as
    /// [`KeyBinding::Bound`] so it can only ever demand a signature.
    pub fn from_stored(value: Option<&str>, public_key: &str) -> KeyBinding {
        match value {
            Some("awaiting_first_key") => KeyBinding::AwaitingFirstKey,
            Some(_) => KeyBinding::Bound,
            None => Self::infer_legacy(public_key),
        }
    }

    /// State of a document written before this field existed: a stored key
    /// means bound; no key means the device never completed round 2.
    pub fn infer_legacy(public_key: &str) -> KeyBinding {
        if public_key.is_empty() {
            KeyBinding::AwaitingFirstKey
        } else {
            KeyBinding::Bound
        }
    }

    /// Serde default for the field: fail closed.
    fn serde_default() -> KeyBinding {
        KeyBinding::Bound
    }
}

/// A device record stored in `devices/{subdomain}`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceRecord {
    pub fcm_token: String,
    /// Firebase UID — the Firestore foreign key for `google`-flavor devices.
    /// Empty for keypair (`foss`-flavor) devices, which are keyed on
    /// [`Self::key_thumbprint`] instead. See issue #462.
    pub firebase_uid: String,
    /// Stable identity for keypair (`foss`-flavor) devices:
    /// `base64(SHA-256(public-key SPKI DER))`. `None` for legacy/`google`
    /// devices, which are keyed on [`Self::firebase_uid`]. See issue #462.
    #[serde(default)]
    pub key_thumbprint: Option<String>,
    /// Base64-encoded DER SubjectPublicKeyInfo (ECDSA P-256).
    pub public_key: String,
    /// Whether [`Self::public_key`] has been bound. Required on every
    /// construction so each writer states it explicitly.
    #[serde(default = "KeyBinding::serde_default")]
    pub key_binding: KeyBinding,
    pub cert_expires: SystemTime,
    pub registered_at: SystemTime,
    /// When the device last checked in (a `/ws` mux session or a `/renew`).
    /// Written only by [`FirestoreClient::set_device_last_seen`]. `None` for
    /// records that predate the field or have not checked in since; those
    /// fall back to [`Self::registered_at`] (see [`Self::last_active`]).
    #[serde(default)]
    pub last_seen: Option<SystemTime>,
    /// When the Firebase UID last rotated subdomains. None if never.
    pub last_rotation: Option<SystemTime>,
    /// Set when a renewal nudge FCM is sent. Cleared on successful renewal.
    pub renewal_nudge_sent: Option<SystemTime>,
    /// Two-word secret prefix for bot rejection (e.g. "brave-falcon").
    /// Clients must connect to `{secret_prefix}.{subdomain}.rousecontext.com`.
    /// Deprecated: use `valid_secrets` for new registrations.
    pub secret_prefix: Option<String>,
    /// Which push transport wakes this device (FCM vs UnifiedPush). Defaults to
    /// [`PushKind::Fcm`] for legacy/`google` records. See issue #463.
    #[serde(default)]
    pub push_kind: PushKind,
    /// UnifiedPush endpoint URL the relay POSTs wake/renew to (`foss` flavor).
    /// Empty for FCM devices, which use [`Self::fcm_token`]. See issue #463.
    #[serde(default)]
    pub push_endpoint: String,
    /// Flat list of secret strings used by the SNI fast path for membership
    /// checks. Each entry is a valid first-label for the SNI hostname
    /// (e.g. "brave-health"). Authoritative for SNI routing; derived from
    /// [`Self::integration_secrets`] on writes that populate both.
    #[serde(default)]
    pub valid_secrets: Vec<String>,
    /// Mapping of integration id → its generated secret. Lets the relay
    /// implement merge-missing semantics on rotate-secret so unrelated
    /// integrations keep their existing secrets (and their in-flight MCP
    /// sessions) when a new integration is added.
    ///
    /// Defaults to an empty map for legacy Firestore documents written before
    /// this field existed.
    #[serde(default)]
    pub integration_secrets: HashMap<String, String>,
    /// Last-known secret for each integration that has been DROPPED from
    /// [`Self::integration_secrets`] (e.g. disabled on-device). Replace-
    /// wholesale rotation removes the live secret, but the value is retained
    /// here so that when the integration is RE-ENABLED the relay can mint a
    /// fresh secret guaranteed not to collide with the one it had before. This
    /// closes #519: a leaked-then-disabled per-integration URL must stay dead,
    /// and ~1/N re-enables would otherwise redraw the identical secret.
    ///
    /// Keyed by integration id; only holds entries that are currently dropped.
    /// An entry is cleared once that integration is re-minted. Defaults to an
    /// empty map for legacy Firestore documents written before this field
    /// existed.
    #[serde(default)]
    pub retired_secrets: HashMap<String, String>,
    /// Former secrets of this device, oldest first, used ONLY so the
    /// wrong-secret throttle does not count a stale client config (#811).
    /// Every secret that stops being valid -- disabled, or replaced on
    /// re-enable / rotation / re-registration -- is appended; at most
    /// [`STALE_SECRETS_MAX`] are kept, oldest dropped. A label matching one is
    /// still rejected like any invalid secret. Independent of
    /// [`Self::retired_secrets`] and its #519 role. Defaults to empty for
    /// documents written before this field existed.
    #[serde(default)]
    pub stale_secrets: Vec<String>,
}

/// One field of a [`DeviceRecord`] with its new value, for
/// [`FirestoreClient::update_device_fields`].
///
/// A writer that changes only some fields names just those, so a field
/// another request changed since this writer read the record is left as
/// stored rather than reverted to the writer's snapshot (#943).
#[derive(Debug, Clone, PartialEq)]
pub enum DeviceFieldUpdate {
    FcmToken(String),
    PublicKey(String),
    KeyBinding(KeyBinding),
    CertExpires(SystemTime),
    RenewalNudgeSent(Option<SystemTime>),
    PushKind(PushKind),
    PushEndpoint(String),
    ValidSecrets(Vec<String>),
    IntegrationSecrets(HashMap<String, String>),
    RetiredSecrets(HashMap<String, String>),
    StaleSecrets(Vec<String>),
}

impl DeviceFieldUpdate {
    /// Set this field of `record` to the update's value.
    pub fn apply(&self, record: &mut DeviceRecord) {
        match self {
            Self::FcmToken(v) => record.fcm_token.clone_from(v),
            Self::PublicKey(v) => record.public_key.clone_from(v),
            Self::KeyBinding(v) => record.key_binding = *v,
            Self::CertExpires(v) => record.cert_expires = *v,
            Self::RenewalNudgeSent(v) => record.renewal_nudge_sent = *v,
            Self::PushKind(v) => record.push_kind = *v,
            Self::PushEndpoint(v) => record.push_endpoint.clone_from(v),
            Self::ValidSecrets(v) => record.valid_secrets.clone_from(v),
            Self::IntegrationSecrets(v) => record.integration_secrets.clone_from(v),
            Self::RetiredSecrets(v) => record.retired_secrets.clone_from(v),
            Self::StaleSecrets(v) => record.stale_secrets.clone_from(v),
        }
    }
}

/// Cap on [`DeviceRecord::stale_secrets`] per device. Secrets are short
/// (adjective + integration id, well under 64 bytes), so a full list is about
/// 1-2 KiB per device including `String` overhead; across the 10,000-entry
/// secrets cache that bounds the worst case at roughly 10-20 MiB, and real
/// devices hold a handful.
pub const STALE_SECRETS_MAX: usize = 16;

/// Append secrets that stopped being valid to `stale`, keeping it ordered
/// oldest first, without duplicates, without anything in `still_valid`, and
/// at most [`STALE_SECRETS_MAX`] long.
pub fn push_stale_secrets<'a>(
    stale: &mut Vec<String>,
    no_longer_valid: impl IntoIterator<Item = &'a String>,
    still_valid: &[String],
) {
    for s in no_longer_valid {
        stale.retain(|x| x != s);
        stale.push(s.clone());
    }
    stale.retain(|x| !still_valid.contains(x));
    if stale.len() > STALE_SECRETS_MAX {
        let excess = stale.len() - STALE_SECRETS_MAX;
        stale.drain(..excess);
    }
}

impl DeviceRecord {
    /// Former secrets exempt from the wrong-secret throttle (#811):
    /// `stale_secrets` plus the values of `retired_secrets`. Reading
    /// `retired_secrets` here keeps integrations disabled before
    /// `stale_secrets` existed exempt with no migration; its #519 role is
    /// unchanged. Callers check valid secrets first.
    pub fn throttle_exempt_secrets(&self) -> Vec<String> {
        let mut out = self.stale_secrets.clone();
        for s in self.retired_secrets.values() {
            if !out.contains(s) {
                out.push(s.clone());
            }
        }
        out
    }

    /// True only for a record that has never had a key bound. Both the
    /// explicit state and the absence of a stored key must agree, so neither
    /// a stray `AwaitingFirstKey` nor a blanked `public_key` alone is enough
    /// to skip proof of possession.
    pub fn awaits_first_key(&self) -> bool {
        self.key_binding == KeyBinding::AwaitingFirstKey && self.public_key.is_empty()
    }

    /// The most recent sign of life: the later of [`Self::registered_at`] and
    /// [`Self::last_seen`].
    pub fn last_active(&self) -> SystemTime {
        self.last_seen
            .map_or(self.registered_at, |seen| seen.max(self.registered_at))
    }
}

/// A pending certificate record stored in `pending_certs/{subdomain}`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PendingCert {
    pub fcm_token: String,
    pub csr: String,
    pub blocked_at: SystemTime,
    pub retry_after: SystemTime,
}

/// A short-lived subdomain reservation stored in `subdomain_reservations/{subdomain}`.
///
/// Created by `POST /request-subdomain` and consumed by the subsequent
/// `POST /register` + `POST /register/certs` flow. Expired reservations are
/// swept by the maintenance loop.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SubdomainReservation {
    /// The FQDN this reservation covers (base domain included).
    pub fqdn: String,
    /// Firebase UID that reserved the name.
    pub firebase_uid: String,
    /// Absolute expiry time after which the name returns to the pool.
    pub expires_at: SystemTime,
    /// Base domain under which the FQDN sits — used for the release valve.
    pub base_domain: String,
    /// When the reservation was created.
    pub created_at: SystemTime,
}

#[async_trait]
pub trait FirestoreClient: Send + Sync {
    /// Get a device record by subdomain.
    async fn get_device(&self, subdomain: &str) -> Result<DeviceRecord, FirestoreError>;

    /// Get a device record by subdomain, with when it was last written. Pass
    /// the [`UpdateTime`] to a conditional write based on this read.
    async fn get_device_versioned(
        &self,
        subdomain: &str,
    ) -> Result<(DeviceRecord, UpdateTime), FirestoreError>;

    /// Find the subdomain registered to a Firebase UID (if any).
    async fn find_device_by_uid(
        &self,
        firebase_uid: &str,
    ) -> Result<Option<(String, DeviceRecord)>, FirestoreError>;

    /// Find the subdomain registered to a public-key thumbprint (if any).
    /// The keypair-auth (`foss`) analogue of [`Self::find_device_by_uid`].
    /// See issue #462.
    async fn find_device_by_thumbprint(
        &self,
        key_thumbprint: &str,
    ) -> Result<Option<(String, DeviceRecord)>, FirestoreError>;

    /// Create a device record only if no record exists for `subdomain`.
    ///
    /// The existence check and the write are a single atomic operation in the
    /// backing store, so of several concurrent creates for the same subdomain
    /// exactly one succeeds. All others get [`FirestoreError::AlreadyExists`]
    /// and the stored record is left unchanged.
    async fn create_device(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
    ) -> Result<(), FirestoreError>;

    /// Create or update a device record.
    async fn put_device(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
    ) -> Result<(), FirestoreError>;

    /// Write only the given fields of an existing device record, leaving
    /// every other field as stored. Never creates a record: a missing device
    /// yields [`FirestoreError::NotFound`]. An empty `updates` writes nothing
    /// and yields [`FirestoreError::EmptyUpdate`].
    ///
    /// Use this, not [`Self::put_device`], to change some fields of a record
    /// read earlier: a whole-record write would revert any field another
    /// request changed in between, such as a concurrent secret rotate (#943).
    async fn update_device_fields(
        &self,
        subdomain: &str,
        updates: &[DeviceFieldUpdate],
    ) -> Result<(), FirestoreError>;

    /// [`Self::put_device`], but only if the record was last written at
    /// `read_at`. Returns the record's new [`UpdateTime`]. A record changed
    /// since yields [`FirestoreError::PreconditionFailed`] and a missing one
    /// [`FirestoreError::NotFound`]; neither writes anything.
    async fn put_device_if(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
        read_at: UpdateTime,
    ) -> Result<UpdateTime, FirestoreError>;

    /// [`Self::update_device_fields`], but only if the record was last
    /// written at `read_at`, for a write whose values derive from that read.
    /// Returns the record's new [`UpdateTime`]. A record changed since yields
    /// [`FirestoreError::PreconditionFailed`] and a missing one
    /// [`FirestoreError::NotFound`]; neither writes anything.
    async fn update_device_fields_if(
        &self,
        subdomain: &str,
        updates: &[DeviceFieldUpdate],
        read_at: UpdateTime,
    ) -> Result<UpdateTime, FirestoreError>;

    /// Set only the `last_seen` field of an existing device record, leaving
    /// every other field as stored. Never creates a record: a missing device
    /// yields [`FirestoreError::NotFound`].
    async fn set_device_last_seen(
        &self,
        subdomain: &str,
        last_seen: SystemTime,
    ) -> Result<(), FirestoreError>;

    /// Delete a device record.
    async fn delete_device(&self, subdomain: &str) -> Result<(), FirestoreError>;

    /// Delete a device record only if it was last written at `read_at`, for
    /// a deletion decided from that read. A record changed since yields
    /// [`FirestoreError::PreconditionFailed`] and a missing one
    /// [`FirestoreError::NotFound`]; neither deletes anything.
    async fn delete_device_if(
        &self,
        subdomain: &str,
        read_at: UpdateTime,
    ) -> Result<(), FirestoreError>;

    /// Store a pending cert record.
    async fn put_pending_cert(
        &self,
        subdomain: &str,
        pending: &PendingCert,
    ) -> Result<(), FirestoreError>;

    /// Get a pending cert record.
    async fn get_pending_cert(&self, subdomain: &str) -> Result<PendingCert, FirestoreError>;

    /// Delete a pending cert record.
    async fn delete_pending_cert(&self, subdomain: &str) -> Result<(), FirestoreError>;

    /// List all device records, each with when it was last written.
    async fn list_devices(&self)
        -> Result<Vec<(String, DeviceRecord, UpdateTime)>, FirestoreError>;

    /// List all pending cert records. Returns (subdomain, pending_cert) pairs.
    async fn list_pending_certs(&self) -> Result<Vec<(String, PendingCert)>, FirestoreError>;

    /// Create or update a subdomain reservation.
    async fn put_reservation(
        &self,
        subdomain: &str,
        reservation: &SubdomainReservation,
    ) -> Result<(), FirestoreError>;

    /// Get a subdomain reservation by subdomain.
    async fn get_reservation(
        &self,
        subdomain: &str,
    ) -> Result<SubdomainReservation, FirestoreError>;

    /// Find a (non-expired) reservation for the given Firebase UID, if any.
    async fn find_reservation_by_uid(
        &self,
        firebase_uid: &str,
    ) -> Result<Option<(String, SubdomainReservation)>, FirestoreError>;

    /// Delete a subdomain reservation.
    async fn delete_reservation(&self, subdomain: &str) -> Result<(), FirestoreError>;

    /// List all subdomain reservations.
    async fn list_reservations(
        &self,
    ) -> Result<Vec<(String, SubdomainReservation)>, FirestoreError>;
}
