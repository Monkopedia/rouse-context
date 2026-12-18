//! Shared mock implementations and helpers for API tests.

#[allow(unused_imports)]
use async_trait::async_trait;
#[allow(unused_imports)]
use rouse_relay::acme::{AcmeClient, AcmeError, CertificateBundle};
#[allow(unused_imports)]
use rouse_relay::dns::{DnsClient, DnsError};
#[allow(unused_imports)]
use rouse_relay::fcm::{FcmClient, FcmData, FcmError};
#[allow(unused_imports)]
use rouse_relay::firebase_auth::{FirebaseAuth, FirebaseAuthError, FirebaseClaims};
#[allow(unused_imports)]
use rouse_relay::firestore::{
    DeviceFieldUpdate, DeviceRecord, FirestoreClient, FirestoreError, PendingCert,
    SubdomainReservation, UpdateTime,
};
#[allow(unused_imports)]
use std::collections::HashMap;
#[allow(unused_imports)]
use std::sync::{Arc, Mutex};

/// Mock Firestore client backed by in-memory HashMaps.
#[allow(dead_code)]
pub struct MockFirestore {
    pub devices: Mutex<HashMap<String, DeviceRecord>>,
    /// Update time of each record in `devices`, moved forward by every write
    /// through the trait, and checked by its conditional writes as Firestore
    /// checks a `currentDocument.updateTime` precondition. Always locked
    /// after `devices`.
    pub update_times: Mutex<HashMap<String, UpdateTime>>,
    pub pending_certs: Mutex<HashMap<String, PendingCert>>,
    pub reservations: Mutex<HashMap<String, SubdomainReservation>>,
    /// Every `set_device_last_seen` call, in order, as (subdomain, time).
    pub last_seen_writes: Mutex<Vec<(String, std::time::SystemTime)>>,
    /// Number of upcoming device-record writes (`put_device` or
    /// `update_device_fields`) that fail with a simulated HTTP error before
    /// writes succeed again (`u32::MAX` = fail forever).
    pub device_write_failures: Mutex<u32>,
    /// Total device-record writes, failed ones included.
    pub device_write_attempts: Mutex<u32>,
    /// Total `get_device` calls.
    pub get_device_calls: Mutex<u32>,
    /// When set, `delete_pending_cert` fails with a simulated HTTP error.
    pub fail_delete_pending_cert: Mutex<bool>,
    /// When set, the next `get_device` call takes it: it reads the record,
    /// signals [`GetDeviceGate::read`], then waits on
    /// [`GetDeviceGate::release`] before returning that (now possibly
    /// outdated) record. Lets a test land a write inside a lookup (#818).
    pub get_device_gate: Mutex<Option<GetDeviceGate>>,
    /// When set, the next device-record write (`put_device` or
    /// `update_device_fields`) takes it: it signals [`GetDeviceGate::read`]
    /// and waits on [`GetDeviceGate::release`] before applying the write it
    /// was called with. Lets a test land a write between a handler's read and
    /// its write (#943).
    pub device_write_gate: Mutex<Option<GetDeviceGate>>,
    /// Like [`Self::device_write_gate`], but taken AFTER the write is
    /// applied: the write is visible to other requests while its caller is
    /// held, so a test can land another request between a handler's write
    /// and its in-memory cache update (#945).
    pub device_write_committed_gate: Mutex<Option<GetDeviceGate>>,
}

/// See [`MockFirestore::get_device_gate`].
#[allow(dead_code)]
pub struct GetDeviceGate {
    pub read: tokio::sync::oneshot::Sender<()>,
    pub release: tokio::sync::oneshot::Receiver<()>,
}

impl Default for MockFirestore {
    fn default() -> Self {
        Self::new()
    }
}

#[allow(dead_code)]
impl MockFirestore {
    pub fn new() -> Self {
        Self {
            devices: Mutex::new(HashMap::new()),
            update_times: Mutex::new(HashMap::new()),
            pending_certs: Mutex::new(HashMap::new()),
            reservations: Mutex::new(HashMap::new()),
            last_seen_writes: Mutex::new(Vec::new()),
            device_write_failures: Mutex::new(0),
            device_write_attempts: Mutex::new(0),
            get_device_calls: Mutex::new(0),
            fail_delete_pending_cert: Mutex::new(false),
            get_device_gate: Mutex::new(None),
            device_write_gate: Mutex::new(None),
            device_write_committed_gate: Mutex::new(None),
        }
    }

    /// Arm [`Self::device_write_gate`]. Returns the receiver that fires when
    /// the gated write is reached, and the sender that lets it proceed.
    pub fn arm_device_write_gate(
        &self,
    ) -> (
        tokio::sync::oneshot::Receiver<()>,
        tokio::sync::oneshot::Sender<()>,
    ) {
        let (read_tx, read_rx) = tokio::sync::oneshot::channel();
        let (release_tx, release_rx) = tokio::sync::oneshot::channel();
        *self.device_write_gate.lock().unwrap() = Some(GetDeviceGate {
            read: read_tx,
            release: release_rx,
        });
        (read_rx, release_tx)
    }

    /// Arm [`Self::device_write_committed_gate`]. Returns the receiver that
    /// fires once the gated write is applied, and the sender that lets its
    /// caller continue.
    pub fn arm_device_write_committed_gate(
        &self,
    ) -> (
        tokio::sync::oneshot::Receiver<()>,
        tokio::sync::oneshot::Sender<()>,
    ) {
        let (read_tx, read_rx) = tokio::sync::oneshot::channel();
        let (release_tx, release_rx) = tokio::sync::oneshot::channel();
        *self.device_write_committed_gate.lock().unwrap() = Some(GetDeviceGate {
            read: read_tx,
            release: release_rx,
        });
        (read_rx, release_tx)
    }

    /// Wait at [`Self::device_write_committed_gate`] if it is armed.
    async fn pass_device_write_committed_gate(&self) {
        let gate = self.device_write_committed_gate.lock().unwrap().take();
        if let Some(gate) = gate {
            let _ = gate.read.send(());
            let _ = gate.release.await;
        }
    }

    /// Count a device-record write, failing it if failures are injected.
    fn count_device_write(&self) -> Result<(), FirestoreError> {
        *self.device_write_attempts.lock().unwrap() += 1;
        let mut failures = self.device_write_failures.lock().unwrap();
        if *failures > 0 {
            if *failures != u32::MAX {
                *failures -= 1;
            }
            return Err(FirestoreError::Http("simulated 503".to_string()));
        }
        Ok(())
    }

    /// Wait at [`Self::device_write_gate`] if it is armed.
    async fn pass_device_write_gate(&self) {
        let gate = self.device_write_gate.lock().unwrap().take();
        if let Some(gate) = gate {
            let _ = gate.read.send(());
            let _ = gate.release.await;
        }
    }

    /// Make the next `n` device-record writes fail (`u32::MAX` = always fail).
    pub fn with_device_write_failures(self, n: u32) -> Self {
        *self.device_write_failures.lock().unwrap() = n;
        self
    }

    /// Make every `delete_pending_cert` call fail.
    pub fn with_failing_delete_pending_cert(self) -> Self {
        *self.fail_delete_pending_cert.lock().unwrap() = true;
        self
    }

    pub fn with_device(self, subdomain: &str, record: DeviceRecord) -> Self {
        self.devices
            .lock()
            .unwrap()
            .insert(subdomain.to_string(), record);
        self.touch(subdomain);
        self
    }

    /// Record a write to `subdomain`'s device record; returns its new update
    /// time. Call with `devices` locked, so the write and its time are one
    /// atomic step.
    fn touch(&self, subdomain: &str) -> UpdateTime {
        let mut times = self.update_times.lock().unwrap();
        let at = UpdateTime::next(times.get(subdomain).copied());
        times.insert(subdomain.to_string(), at);
        at
    }

    /// The update time of `subdomain`'s record. A record put in `devices`
    /// directly, without a write through the trait, reads as written at the
    /// epoch.
    fn update_time(&self, subdomain: &str) -> UpdateTime {
        self.update_times
            .lock()
            .unwrap()
            .get(subdomain)
            .copied()
            .unwrap_or(UpdateTime(std::time::SystemTime::UNIX_EPOCH))
    }

    /// Fail unless `subdomain`'s record exists and was last written at
    /// `read_at`. Call with `devices` locked.
    fn check_precondition(
        &self,
        devices: &HashMap<String, DeviceRecord>,
        subdomain: &str,
        read_at: UpdateTime,
    ) -> Result<(), FirestoreError> {
        if !devices.contains_key(subdomain) {
            return Err(FirestoreError::NotFound(subdomain.to_string()));
        }
        if self.update_time(subdomain) != read_at {
            return Err(FirestoreError::PreconditionFailed(subdomain.to_string()));
        }
        Ok(())
    }

    pub fn with_reservation(self, subdomain: &str, reservation: SubdomainReservation) -> Self {
        self.reservations
            .lock()
            .unwrap()
            .insert(subdomain.to_string(), reservation);
        self
    }
}

#[async_trait]
impl FirestoreClient for MockFirestore {
    async fn get_device(&self, subdomain: &str) -> Result<DeviceRecord, FirestoreError> {
        Ok(self.get_device_versioned(subdomain).await?.0)
    }

    async fn get_device_versioned(
        &self,
        subdomain: &str,
    ) -> Result<(DeviceRecord, UpdateTime), FirestoreError> {
        *self.get_device_calls.lock().unwrap() += 1;
        let record = {
            let devices = self.devices.lock().unwrap();
            devices
                .get(subdomain)
                .map(|r| (r.clone(), self.update_time(subdomain)))
                .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))
        };
        let gate = self.get_device_gate.lock().unwrap().take();
        if let Some(gate) = gate {
            let _ = gate.read.send(());
            let _ = gate.release.await;
        }
        record
    }

    async fn find_device_by_uid(
        &self,
        firebase_uid: &str,
    ) -> Result<Option<(String, DeviceRecord)>, FirestoreError> {
        let devices = self.devices.lock().unwrap();
        for (sub, rec) in devices.iter() {
            if rec.firebase_uid == firebase_uid {
                return Ok(Some((sub.clone(), rec.clone())));
            }
        }
        Ok(None)
    }

    async fn find_device_by_thumbprint(
        &self,
        key_thumbprint: &str,
    ) -> Result<Option<(String, DeviceRecord)>, FirestoreError> {
        let devices = self.devices.lock().unwrap();
        for (sub, rec) in devices.iter() {
            if rec.key_thumbprint.as_deref() == Some(key_thumbprint) {
                return Ok(Some((sub.clone(), rec.clone())));
            }
        }
        Ok(None)
    }

    async fn create_device(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
    ) -> Result<(), FirestoreError> {
        // Check and insert under one lock: atomic like Firestore's
        // createDocument.
        let mut devices = self.devices.lock().unwrap();
        if devices.contains_key(subdomain) {
            return Err(FirestoreError::AlreadyExists(subdomain.to_string()));
        }
        devices.insert(subdomain.to_string(), record.clone());
        self.touch(subdomain);
        Ok(())
    }

    async fn put_device(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
    ) -> Result<(), FirestoreError> {
        self.count_device_write()?;
        self.pass_device_write_gate().await;
        // Like the real client, a whole-record write leaves `last_seen` as stored.
        let mut devices = self.devices.lock().unwrap();
        let mut record = record.clone();
        record.last_seen = devices.get(subdomain).and_then(|r| r.last_seen);
        devices.insert(subdomain.to_string(), record);
        self.touch(subdomain);
        Ok(())
    }

    async fn put_device_if(
        &self,
        subdomain: &str,
        record: &DeviceRecord,
        read_at: UpdateTime,
    ) -> Result<UpdateTime, FirestoreError> {
        self.count_device_write()?;
        self.pass_device_write_gate().await;
        let written_at = {
            let mut devices = self.devices.lock().unwrap();
            self.check_precondition(&devices, subdomain, read_at)?;
            let mut record = record.clone();
            record.last_seen = devices[subdomain].last_seen;
            devices.insert(subdomain.to_string(), record);
            self.touch(subdomain)
        };
        self.pass_device_write_committed_gate().await;
        Ok(written_at)
    }

    async fn update_device_fields(
        &self,
        subdomain: &str,
        updates: &[DeviceFieldUpdate],
    ) -> Result<(), FirestoreError> {
        if updates.is_empty() {
            return Err(FirestoreError::EmptyUpdate(subdomain.to_string()));
        }
        self.count_device_write()?;
        self.pass_device_write_gate().await;
        {
            let mut devices = self.devices.lock().unwrap();
            let record = devices
                .get_mut(subdomain)
                .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))?;
            for update in updates {
                update.apply(record);
            }
            self.touch(subdomain);
        }
        self.pass_device_write_committed_gate().await;
        Ok(())
    }

    async fn update_device_fields_if(
        &self,
        subdomain: &str,
        updates: &[DeviceFieldUpdate],
        read_at: UpdateTime,
    ) -> Result<UpdateTime, FirestoreError> {
        if updates.is_empty() {
            return Err(FirestoreError::EmptyUpdate(subdomain.to_string()));
        }
        self.count_device_write()?;
        self.pass_device_write_gate().await;
        let written_at = {
            let mut devices = self.devices.lock().unwrap();
            self.check_precondition(&devices, subdomain, read_at)?;
            let record = devices.get_mut(subdomain).unwrap();
            for update in updates {
                update.apply(record);
            }
            self.touch(subdomain)
        };
        self.pass_device_write_committed_gate().await;
        Ok(written_at)
    }

    async fn set_device_last_seen(
        &self,
        subdomain: &str,
        last_seen: std::time::SystemTime,
    ) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap();
        let record = devices
            .get_mut(subdomain)
            .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))?;
        record.last_seen = Some(last_seen);
        self.touch(subdomain);
        self.last_seen_writes
            .lock()
            .unwrap()
            .push((subdomain.to_string(), last_seen));
        Ok(())
    }

    async fn delete_device(&self, subdomain: &str) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap();
        devices.remove(subdomain);
        self.update_times.lock().unwrap().remove(subdomain);
        Ok(())
    }

    async fn delete_device_if(
        &self,
        subdomain: &str,
        read_at: UpdateTime,
    ) -> Result<(), FirestoreError> {
        let mut devices = self.devices.lock().unwrap();
        self.check_precondition(&devices, subdomain, read_at)?;
        devices.remove(subdomain);
        self.update_times.lock().unwrap().remove(subdomain);
        Ok(())
    }

    async fn put_pending_cert(
        &self,
        subdomain: &str,
        pending: &PendingCert,
    ) -> Result<(), FirestoreError> {
        self.pending_certs
            .lock()
            .unwrap()
            .insert(subdomain.to_string(), pending.clone());
        Ok(())
    }

    async fn get_pending_cert(&self, subdomain: &str) -> Result<PendingCert, FirestoreError> {
        self.pending_certs
            .lock()
            .unwrap()
            .get(subdomain)
            .cloned()
            .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))
    }

    async fn delete_pending_cert(&self, subdomain: &str) -> Result<(), FirestoreError> {
        if *self.fail_delete_pending_cert.lock().unwrap() {
            return Err(FirestoreError::Http("simulated 503".to_string()));
        }
        self.pending_certs.lock().unwrap().remove(subdomain);
        Ok(())
    }

    async fn list_devices(
        &self,
    ) -> Result<Vec<(String, DeviceRecord, UpdateTime)>, FirestoreError> {
        let devices = self.devices.lock().unwrap();
        Ok(devices
            .iter()
            .map(|(k, v)| (k.clone(), v.clone(), self.update_time(k)))
            .collect())
    }

    async fn list_pending_certs(&self) -> Result<Vec<(String, PendingCert)>, FirestoreError> {
        let certs = self.pending_certs.lock().unwrap();
        Ok(certs.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
    }

    async fn put_reservation(
        &self,
        subdomain: &str,
        reservation: &SubdomainReservation,
    ) -> Result<(), FirestoreError> {
        self.reservations
            .lock()
            .unwrap()
            .insert(subdomain.to_string(), reservation.clone());
        Ok(())
    }

    async fn get_reservation(
        &self,
        subdomain: &str,
    ) -> Result<SubdomainReservation, FirestoreError> {
        self.reservations
            .lock()
            .unwrap()
            .get(subdomain)
            .cloned()
            .ok_or_else(|| FirestoreError::NotFound(subdomain.to_string()))
    }

    async fn find_reservation_by_uid(
        &self,
        firebase_uid: &str,
    ) -> Result<Option<(String, SubdomainReservation)>, FirestoreError> {
        let map = self.reservations.lock().unwrap();
        Ok(map
            .iter()
            .find(|(_, r)| r.firebase_uid == firebase_uid)
            .map(|(k, v)| (k.clone(), v.clone())))
    }

    async fn delete_reservation(&self, subdomain: &str) -> Result<(), FirestoreError> {
        self.reservations.lock().unwrap().remove(subdomain);
        Ok(())
    }

    async fn list_reservations(
        &self,
    ) -> Result<Vec<(String, SubdomainReservation)>, FirestoreError> {
        let map = self.reservations.lock().unwrap();
        Ok(map.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
    }
}

/// Mock FCM client that records sent messages.
#[allow(dead_code)]
pub struct MockFcm {
    pub sent: Mutex<Vec<(String, FcmData, bool)>>,
    pub should_fail: Mutex<bool>,
}

impl Default for MockFcm {
    fn default() -> Self {
        Self::new()
    }
}

#[allow(dead_code)]
impl MockFcm {
    pub fn new() -> Self {
        Self {
            sent: Mutex::new(Vec::new()),
            should_fail: Mutex::new(false),
        }
    }

    pub fn failing() -> Self {
        Self {
            sent: Mutex::new(Vec::new()),
            should_fail: Mutex::new(true),
        }
    }
}

#[async_trait]
impl FcmClient for MockFcm {
    async fn send_data_message(
        &self,
        fcm_token: &str,
        data: &FcmData,
        high_priority: bool,
    ) -> Result<(), FcmError> {
        if *self.should_fail.lock().unwrap() {
            return Err(FcmError::Http("mock failure".to_string()));
        }
        self.sent
            .lock()
            .unwrap()
            .push((fcm_token.to_string(), data.clone(), high_priority));
        Ok(())
    }
}

/// Mock UnifiedPush client that records (endpoint, payload) for each send.
#[allow(dead_code)]
pub struct MockUnifiedPush {
    pub sent: Mutex<Vec<(String, FcmData)>>,
    pub should_fail: Mutex<bool>,
}

impl Default for MockUnifiedPush {
    fn default() -> Self {
        Self::new()
    }
}

#[allow(dead_code)]
impl MockUnifiedPush {
    pub fn new() -> Self {
        Self {
            sent: Mutex::new(Vec::new()),
            should_fail: Mutex::new(false),
        }
    }
}

#[async_trait]
impl rouse_relay::unifiedpush::UnifiedPushClient for MockUnifiedPush {
    async fn send_data_message(
        &self,
        endpoint: &str,
        data: &FcmData,
    ) -> Result<(), rouse_relay::unifiedpush::UnifiedPushError> {
        if *self.should_fail.lock().unwrap() {
            return Err(rouse_relay::unifiedpush::UnifiedPushError::Http(
                "mock failure".to_string(),
            ));
        }
        self.sent
            .lock()
            .unwrap()
            .push((endpoint.to_string(), data.clone()));
        Ok(())
    }
}

/// Mock ACME client that returns a fixed cert.
#[allow(dead_code)]
pub struct MockAcme {
    pub cert: Mutex<String>,
    pub should_fail: Mutex<Option<AcmeError>>,
}

#[allow(dead_code)]
impl MockAcme {
    pub fn new(cert: &str) -> Self {
        Self {
            cert: Mutex::new(cert.to_string()),
            should_fail: Mutex::new(None),
        }
    }

    pub fn rate_limited() -> Self {
        Self {
            cert: Mutex::new(String::new()),
            should_fail: Mutex::new(Some(AcmeError::RateLimited {
                retry_after_secs: 604800,
            })),
        }
    }
}

#[async_trait]
impl AcmeClient for MockAcme {
    async fn issue_certificate(
        &self,
        _subdomain: &str,
        _csr_der: Option<&[u8]>,
    ) -> Result<CertificateBundle, AcmeError> {
        let fail = {
            let guard = self.should_fail.lock().unwrap();
            guard.as_ref().map(|err| match err {
                AcmeError::RateLimited { retry_after_secs } => AcmeError::RateLimited {
                    retry_after_secs: *retry_after_secs,
                },
                AcmeError::ChallengeFailed(s) => AcmeError::ChallengeFailed(s.clone()),
                AcmeError::Http(s) => AcmeError::Http(s.clone()),
            })
        };
        if let Some(err) = fail {
            return Err(err);
        }
        Ok(CertificateBundle {
            cert_pem: self.cert.lock().unwrap().clone(),
            private_key_pem: None,
        })
    }
}

/// Mock DNS client that records deletion calls.
#[allow(dead_code)]
pub struct MockDns {
    pub deleted_subdomains: Mutex<Vec<String>>,
    pub should_fail: Mutex<bool>,
    /// When set, the next `delete_subdomain_records` call takes it: it
    /// signals [`GetDeviceGate::read`] and waits on [`GetDeviceGate::release`]
    /// before deleting. Lets a test land a device write inside a maintenance
    /// deletion (#945).
    pub delete_gate: Mutex<Option<GetDeviceGate>>,
}

impl Default for MockDns {
    fn default() -> Self {
        Self::new()
    }
}

#[allow(dead_code)]
impl MockDns {
    pub fn new() -> Self {
        Self {
            deleted_subdomains: Mutex::new(Vec::new()),
            should_fail: Mutex::new(false),
            delete_gate: Mutex::new(None),
        }
    }

    pub fn failing() -> Self {
        Self {
            deleted_subdomains: Mutex::new(Vec::new()),
            should_fail: Mutex::new(true),
            delete_gate: Mutex::new(None),
        }
    }

    /// Arm [`Self::delete_gate`]. Returns the receiver that fires when the
    /// gated deletion is reached, and the sender that lets it proceed.
    pub fn arm_delete_gate(
        &self,
    ) -> (
        tokio::sync::oneshot::Receiver<()>,
        tokio::sync::oneshot::Sender<()>,
    ) {
        let (read_tx, read_rx) = tokio::sync::oneshot::channel();
        let (release_tx, release_rx) = tokio::sync::oneshot::channel();
        *self.delete_gate.lock().unwrap() = Some(GetDeviceGate {
            read: read_tx,
            release: release_rx,
        });
        (read_rx, release_tx)
    }
}

#[async_trait]
impl DnsClient for MockDns {
    async fn delete_subdomain_records(&self, subdomain: &str) -> Result<(), DnsError> {
        let gate = self.delete_gate.lock().unwrap().take();
        if let Some(gate) = gate {
            let _ = gate.read.send(());
            let _ = gate.release.await;
        }
        if *self.should_fail.lock().unwrap() {
            return Err(DnsError::Http("mock DNS failure".to_string()));
        }
        self.deleted_subdomains
            .lock()
            .unwrap()
            .push(subdomain.to_string());
        Ok(())
    }
}

/// Mock Firebase auth that accepts specific tokens.
#[allow(dead_code)]
pub struct MockFirebaseAuth {
    /// Map from token string to UID.
    pub valid_tokens: Mutex<HashMap<String, String>>,
}

impl Default for MockFirebaseAuth {
    fn default() -> Self {
        Self::new()
    }
}

#[allow(dead_code)]
impl MockFirebaseAuth {
    pub fn new() -> Self {
        Self {
            valid_tokens: Mutex::new(HashMap::new()),
        }
    }

    pub fn with_token(self, token: &str, uid: &str) -> Self {
        self.valid_tokens
            .lock()
            .unwrap()
            .insert(token.to_string(), uid.to_string());
        self
    }
}

#[async_trait]
impl FirebaseAuth for MockFirebaseAuth {
    async fn verify_id_token(&self, token: &str) -> Result<FirebaseClaims, FirebaseAuthError> {
        self.valid_tokens
            .lock()
            .unwrap()
            .get(token)
            .map(|uid| FirebaseClaims { uid: uid.clone() })
            .ok_or_else(|| FirebaseAuthError::InvalidToken("unknown token".to_string()))
    }
}

/// Build test AppState with the given mocks.
#[allow(dead_code)]
pub fn build_test_state(
    firestore: Arc<dyn FirestoreClient>,
    fcm: Arc<dyn FcmClient>,
    acme: Arc<dyn AcmeClient>,
    firebase_auth: Arc<dyn FirebaseAuth>,
) -> Arc<rouse_relay::api::AppState> {
    build_test_state_with_dns(
        firestore,
        fcm,
        acme,
        firebase_auth,
        Arc::new(MockDns::new()),
    )
}

/// Build test AppState with the given mocks, including a custom DNS client.
#[allow(dead_code)]
pub fn build_test_state_with_dns(
    firestore: Arc<dyn FirestoreClient>,
    fcm: Arc<dyn FcmClient>,
    acme: Arc<dyn AcmeClient>,
    firebase_auth: Arc<dyn FirebaseAuth>,
    dns: Arc<dyn DnsClient>,
) -> Arc<rouse_relay::api::AppState> {
    Arc::new(rouse_relay::api::AppState {
        relay_state: Arc::new(rouse_relay::state::RelayState::new()),
        session_registry: Arc::new(rouse_relay::passthrough::SessionRegistry::new()),
        firestore,
        fcm,
        acme,
        dns,
        firebase_auth,
        subdomain_generator: rouse_relay::subdomain::SubdomainGenerator::new(),
        rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::default(),
        ),
        register_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::register_per_ip(),
        ),
        request_subdomain_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig {
                max_tokens: 3,
                refill_interval: std::time::Duration::from_secs(20),
            },
        ),
        fcm_wake_throttle: Arc::new(rouse_relay::rate_limit::FcmWakeThrottle::new(
            std::time::Duration::from_secs(10),
        )),
        crash: Arc::new(rouse_relay::crash::CrashService::disabled()),
        config: rouse_relay::config::RelayConfig::default(),
        device_ca: None,
        #[cfg(feature = "test-mode")]
        test_metrics: None,
    })
}

/// Build test AppState with a DeviceCa included.
#[allow(dead_code)]
pub fn build_test_state_with_ca(
    firestore: Arc<dyn FirestoreClient>,
    fcm: Arc<dyn FcmClient>,
    acme: Arc<dyn AcmeClient>,
    firebase_auth: Arc<dyn FirebaseAuth>,
) -> Arc<rouse_relay::api::AppState> {
    build_test_state_with_ca_and_generator(
        firestore,
        fcm,
        acme,
        firebase_auth,
        rouse_relay::subdomain::SubdomainGenerator::new(),
    )
}

/// Build test AppState with a DeviceCa and a caller-supplied subdomain
/// generator (e.g. [`rouse_relay::subdomain::SubdomainGenerator::scripted`]).
#[allow(dead_code)]
pub fn build_test_state_with_ca_and_generator(
    firestore: Arc<dyn FirestoreClient>,
    fcm: Arc<dyn FcmClient>,
    acme: Arc<dyn AcmeClient>,
    firebase_auth: Arc<dyn FirebaseAuth>,
    subdomain_generator: rouse_relay::subdomain::SubdomainGenerator,
) -> Arc<rouse_relay::api::AppState> {
    let tmp = tempfile::tempdir().expect("create tempdir for test CA");
    let ca = rouse_relay::device_ca::DeviceCa::load_or_create(
        &tmp.path().join("ca_key.pem"),
        &tmp.path().join("ca_cert.pem"),
    )
    .expect("create test device CA");
    // Leak the tempdir so it lives for the test duration
    std::mem::forget(tmp);

    Arc::new(rouse_relay::api::AppState {
        relay_state: Arc::new(rouse_relay::state::RelayState::new()),
        session_registry: Arc::new(rouse_relay::passthrough::SessionRegistry::new()),
        firestore,
        fcm,
        acme,
        dns: Arc::new(MockDns::new()),
        firebase_auth,
        subdomain_generator,
        rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::default(),
        ),
        register_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig::register_per_ip(),
        ),
        request_subdomain_rate_limiter: rouse_relay::rate_limit::RateLimiter::new(
            rouse_relay::rate_limit::RateLimitConfig {
                max_tokens: 3,
                refill_interval: std::time::Duration::from_secs(20),
            },
        ),
        fcm_wake_throttle: Arc::new(rouse_relay::rate_limit::FcmWakeThrottle::new(
            std::time::Duration::from_secs(10),
        )),
        crash: Arc::new(rouse_relay::crash::CrashService::disabled()),
        config: rouse_relay::config::RelayConfig::default(),
        device_ca: Some(ca),
        #[cfg(feature = "test-mode")]
        test_metrics: None,
    })
}

/// The `Retry-After` header of a 429 response, parsed as delay-seconds.
///
/// Panics if the header is absent or not a non-negative integer, so a test
/// that calls this asserts the header's presence and shape in one step
/// (#785: the relay used to send the delay only in the JSON body).
#[allow(dead_code)]
pub fn retry_after_header_secs(headers: &axum::http::HeaderMap) -> u64 {
    let value = headers
        .get(axum::http::header::RETRY_AFTER)
        .expect("429 response must carry a Retry-After header");
    value
        .to_str()
        .expect("Retry-After must be ASCII")
        .parse::<u64>()
        .expect("Retry-After must be integer delay-seconds")
}
