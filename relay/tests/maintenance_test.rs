//! Tests for the daily maintenance job.
//!
//! Covers:
//! - Cert expiry nudge predicate logic
//! - Subdomain reclamation predicate logic
//! - Round-1-only records (no cert yet) are left to the stale sweep (#815)
//! - Maintenance loop respects shutdown

use rouse_relay::firestore::DeviceRecord;
use rouse_relay::firestore::KeyBinding;
use rouse_relay::maintenance::{is_reclaimable, is_stale_device, needs_renewal_nudge};
use std::time::{Duration, SystemTime};

fn make_device_record(cert_expires: SystemTime) -> DeviceRecord {
    DeviceRecord {
        fcm_token: "token".to_string(),
        firebase_uid: "uid".to_string(),
        key_thumbprint: None,
        public_key: "key".to_string(),
        key_binding: rouse_relay::firestore::KeyBinding::Bound,
        cert_expires,
        registered_at: SystemTime::now(),
        last_seen: None,
        last_rotation: None,
        renewal_nudge_sent: None,
        secret_prefix: None,
        push_kind: Default::default(),
        push_endpoint: String::new(),
        valid_secrets: Vec::new(),
        integration_secrets: std::collections::HashMap::new(),
        retired_secrets: std::collections::HashMap::new(),
        stale_secrets: Vec::new(),
    }
}

#[test]
fn nudge_needed_when_cert_expiring_soon() {
    let now = SystemTime::now();
    let expires_in_3_days = now + Duration::from_secs(3 * 86400);
    let record = make_device_record(expires_in_3_days);
    let threshold = Duration::from_secs(7 * 86400);

    assert!(needs_renewal_nudge(&record, now, threshold));
}

#[test]
fn no_nudge_when_cert_not_expiring_soon() {
    let now = SystemTime::now();
    let expires_in_30_days = now + Duration::from_secs(30 * 86400);
    let record = make_device_record(expires_in_30_days);
    let threshold = Duration::from_secs(7 * 86400);

    assert!(!needs_renewal_nudge(&record, now, threshold));
}

#[test]
fn no_nudge_when_already_nudged() {
    let now = SystemTime::now();
    let expires_in_3_days = now + Duration::from_secs(3 * 86400);
    let mut record = make_device_record(expires_in_3_days);
    record.renewal_nudge_sent = Some(now - Duration::from_secs(3600));
    let threshold = Duration::from_secs(7 * 86400);

    assert!(!needs_renewal_nudge(&record, now, threshold));
}

#[test]
fn no_nudge_when_cert_already_expired() {
    let now = SystemTime::now();
    let expired_yesterday = now - Duration::from_secs(86400);
    let record = make_device_record(expired_yesterday);
    let threshold = Duration::from_secs(7 * 86400);

    // Expired certs are handled by reclamation, not nudging
    assert!(!needs_renewal_nudge(&record, now, threshold));
}

#[test]
fn reclaimable_when_cert_expired_long_ago() {
    let now = SystemTime::now();
    let expired_200_days_ago = now - Duration::from_secs(200 * 86400);
    let record = make_device_record(expired_200_days_ago);
    let threshold = Duration::from_secs(180 * 86400);

    assert!(is_reclaimable(&record, now, threshold));
}

#[test]
fn not_reclaimable_when_recently_expired() {
    let now = SystemTime::now();
    let expired_10_days_ago = now - Duration::from_secs(10 * 86400);
    let record = make_device_record(expired_10_days_ago);
    let threshold = Duration::from_secs(180 * 86400);

    assert!(!is_reclaimable(&record, now, threshold));
}

#[test]
fn not_reclaimable_when_cert_still_valid() {
    let now = SystemTime::now();
    let expires_in_30_days = now + Duration::from_secs(30 * 86400);
    let record = make_device_record(expires_in_30_days);
    let threshold = Duration::from_secs(180 * 86400);

    assert!(!is_reclaimable(&record, now, threshold));
}

#[test]
fn nudge_at_exact_threshold_boundary() {
    let now = SystemTime::now();
    // Expires in exactly 7 days
    let expires_at_threshold = now + Duration::from_secs(7 * 86400);
    let record = make_device_record(expires_at_threshold);
    let threshold = Duration::from_secs(7 * 86400);

    // At exactly the boundary, remaining == threshold, so <= is true
    assert!(needs_renewal_nudge(&record, now, threshold));
}

#[test]
fn reclaim_at_exact_threshold_boundary() {
    let now = SystemTime::now();
    // Expired exactly 180 days ago
    let expired_at_threshold = now - Duration::from_secs(180 * 86400);
    let record = make_device_record(expired_at_threshold);
    let threshold = Duration::from_secs(180 * 86400);

    // At exactly the boundary, expired_for == threshold, so >= is true
    assert!(is_reclaimable(&record, now, threshold));
}

/// What round-1 `/register` writes for a brand-new identity: no key yet and
/// the `UNIX_EPOCH` placeholder expiry until `/register/certs` sets a real one.
fn round_one_record(registered_at: SystemTime) -> DeviceRecord {
    let mut record = make_device_record(SystemTime::UNIX_EPOCH);
    record.key_binding = KeyBinding::AwaitingFirstKey;
    record.public_key = String::new();
    record.registered_at = registered_at;
    record
}

const DAYS_180: Duration = Duration::from_secs(180 * 86400);

#[test]
fn round_one_record_is_not_reclaimable() {
    // #815: the epoch placeholder read as ~56 years expired, so a device whose
    // `/register/certs` failed was deleted at the next maintenance pass.
    let now = SystemTime::now();
    let record = round_one_record(now);

    assert!(!is_reclaimable(&record, now, DAYS_180));
}

#[test]
fn epoch_placeholder_expiry_is_not_reclaimable_even_if_bound() {
    let now = SystemTime::now();
    let record = make_device_record(SystemTime::UNIX_EPOCH);

    assert!(!is_reclaimable(&record, now, DAYS_180));
}

#[test]
fn round_one_record_is_not_nudged_for_renewal() {
    let now = SystemTime::now();
    let record = round_one_record(now);

    assert!(!needs_renewal_nudge(
        &record,
        now,
        Duration::from_secs(7 * 86400)
    ));
}

#[test]
fn abandoned_round_one_record_is_left_to_stale_sweep() {
    let now = SystemTime::now();
    let record = round_one_record(now - Duration::from_secs(200 * 86400));

    assert!(!is_reclaimable(&record, now, DAYS_180));
    assert!(is_stale_device(&record, now, DAYS_180));
}

#[test]
fn fresh_round_one_record_is_not_stale() {
    let now = SystemTime::now();
    let record = round_one_record(now - Duration::from_secs(86400));

    assert!(!is_stale_device(&record, now, DAYS_180));
}

#[test]
fn record_awaiting_first_key_is_not_reclaimable_even_with_expired_cert() {
    // Covers the `awaits_first_key()` half of the guard independently of the
    // epoch placeholder: no key bound means no cert of ours to reclaim on.
    let now = SystemTime::now();
    let mut record = round_one_record(now);
    record.cert_expires = now - Duration::from_secs(200 * 86400);

    assert!(!is_reclaimable(&record, now, DAYS_180));
}
