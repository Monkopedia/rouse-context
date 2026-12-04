//! Issue #841: `/register` retries must complete when the ACME server
//! hands back an authorization from an earlier, interrupted attempt.
//!
//! GTS reuses an account's existing authorization for the same identifier
//! on a new order. If the first attempt already answered the challenge
//! (and was then cancelled, see #829), the reused challenge is no longer
//! `pending`, and POSTing to it again fails with
//! `"Only \"pending\" challenges may be validated"`. These tests drive
//! `RealAcmeClient` against a small stateful mock ACME server that models
//! that reuse and assert the client reads authorization/challenge status
//! before acting on it.

mod mock_acme;

use mock_acme::*;
use rouse_relay::acme::AcmeClient;
use std::sync::Arc;

/// Baseline: a fresh pending authz still takes the normal path.
#[tokio::test]
async fn pending_challenge_is_answered_and_cert_issued() {
    let mock = spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns.clone())
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count("chall/"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("newOrder"), 1);
}

/// The retry's order reuses an authz the first attempt already got
/// validated. No challenge POST may be sent; finalize directly.
#[tokio::test]
async fn reused_valid_authz_skips_challenge_and_issues_cert() {
    let mock = spawn(vec![1], vec![(1, Authz::new("valid", "valid"))]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns.clone())
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed with a reused valid authz");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(
        mock.count("chall/"),
        0,
        "no challenge POST expected, calls: {:?}",
        mock.calls()
    );
    assert_eq!(mock.count("finalize/"), 1);
    assert!(
        dns.calls.lock().unwrap().is_empty(),
        "no TXT record needed for a valid authz"
    );
}

/// The reused authz's challenge is still being validated: poll it rather
/// than POSTing to the challenge again.
#[tokio::test]
async fn reused_processing_authz_is_polled_until_valid() {
    let mut a = Authz::new("pending", "processing");
    a.processing_polls_left = 2;
    let mock = spawn(vec![1], vec![(1, a)]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed once the processing authz is valid");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(
        mock.count("chall/"),
        0,
        "no challenge POST expected, calls: {:?}",
        mock.calls()
    );
    assert!(
        mock.count("authz/1") >= 3,
        "expected repeated polls, calls: {:?}",
        mock.calls()
    );
}

/// The reused authz failed validation: start a fresh order, which gets a
/// fresh pending authz, and complete that.
#[tokio::test]
async fn reused_invalid_authz_starts_fresh_order() {
    let mock = spawn(vec![1, 2], vec![(1, Authz::new("invalid", "invalid"))]).await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed on a fresh order");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count("newOrder"), 2, "calls: {:?}", mock.calls());
    assert_eq!(mock.count_exact("chall/1"), 0, "calls: {:?}", mock.calls());
    assert_eq!(mock.count_exact("chall/2"), 1, "calls: {:?}", mock.calls());
}

/// The server keeps handing back the same invalid authz: deactivate it
/// (RFC 8555 §7.5.2) and then make a new order.
#[tokio::test]
async fn repeatedly_reused_invalid_authz_is_deactivated() {
    let mock = spawn(
        vec![1, 1, 1, 1],
        vec![(1, Authz::new("invalid", "invalid"))],
    )
    .await;
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed after deactivating the stale authz");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(
        mock.count_exact("deactivate/1"),
        1,
        "calls: {:?}",
        mock.calls()
    );
    assert_eq!(mock.count_exact("chall/1"), 0, "calls: {:?}", mock.calls());
}

/// The order itself comes back already `valid` (finalized by the earlier
/// attempt with the same CSR key): download its certificate.
#[tokio::test]
async fn already_valid_order_with_matching_key_downloads_cert() {
    let key = rcgen::KeyPair::generate().unwrap();
    let leaf = self_signed(&key);
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    let csr = params.serialize_request(&key).unwrap().der().to_vec();

    let mock = spawn(vec![1], vec![(1, Authz::new("valid", "valid"))]).await;
    mock.inner.lock().unwrap().preexisting_order = Some(("valid", leaf.clone()));
    let dns = Arc::new(StubDns::default());
    let bundle = client(&mock, dns)
        .issue_certificate("sub", Some(&csr))
        .await
        .expect("issuance should return the already-issued cert");
    assert_eq!(bundle.cert_pem, leaf);
    assert_eq!(mock.count("chall/"), 0, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("finalize/"), 0, "calls: {:?}", mock.calls());
}

fn device_csr(key: &rcgen::KeyPair) -> Vec<u8> {
    let mut params = rcgen::CertificateParams::new(vec!["*.sub.example.com".to_string()]).unwrap();
    params.distinguished_name = rcgen::DistinguishedName::new();
    params.serialize_request(key).unwrap().der().to_vec()
}

/// An order an earlier attempt finalized: `status` as returned by
/// `newOrder`, serving a cert for `cert_key`.
async fn spawn_preexisting(status: &'static str, cert_key: &rcgen::KeyPair) -> Mock {
    let mock = spawn(vec![1], vec![(1, Authz::new("valid", "valid"))]).await;
    mock.inner.lock().unwrap().preexisting_order = Some((status, self_signed(cert_key)));
    mock
}

/// Never hand a device a cert that is not for its key: an already-`valid`
/// order finalized with a different key is an error.
#[tokio::test]
async fn already_valid_order_with_other_key_is_rejected() {
    let device_key = rcgen::KeyPair::generate().unwrap();
    let other_key = rcgen::KeyPair::generate().unwrap();
    let mock = spawn_preexisting("valid", &other_key).await;
    let result = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", Some(&device_csr(&device_key)))
        .await;
    assert!(result.is_err(), "mismatched cert must not be returned");
    assert_eq!(mock.count("finalize/"), 0, "calls: {:?}", mock.calls());
}

/// The order is still `processing` (finalized by an earlier attempt):
/// poll it and return its cert when it is for this key.
#[tokio::test]
async fn processing_order_with_matching_key_returns_cert() {
    let device_key = rcgen::KeyPair::generate().unwrap();
    let mock = spawn_preexisting("processing", &device_key).await;
    let bundle = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", Some(&device_csr(&device_key)))
        .await
        .expect("cert for this key should be returned");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count("finalize/"), 0, "calls: {:?}", mock.calls());
    assert!(mock.count("order/1") >= 1, "calls: {:?}", mock.calls());
}

/// ... and is an error when that earlier attempt used a different key.
#[tokio::test]
async fn processing_order_with_other_key_is_rejected() {
    let device_key = rcgen::KeyPair::generate().unwrap();
    let other_key = rcgen::KeyPair::generate().unwrap();
    let mock = spawn_preexisting("processing", &other_key).await;
    let result = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", Some(&device_csr(&device_key)))
        .await;
    assert!(result.is_err(), "mismatched cert must not be returned");
}

/// Relay-generated key (no device CSR): a pre-existing order's cert can
/// never be for the fresh key, so it is rejected rather than returned
/// alongside a private key it does not match.
#[tokio::test]
async fn preexisting_order_without_device_csr_is_rejected() {
    for status in ["valid", "processing"] {
        let other_key = rcgen::KeyPair::generate().unwrap();
        let mock = spawn_preexisting(status, &other_key).await;
        let result = client(&mock, Arc::new(StubDns::default()))
            .issue_certificate("sub", None)
            .await;
        assert!(
            result.is_err(),
            "{status}: mismatched cert must not be returned"
        );
    }
}

/// The authz read `pending`, but the challenge POST gets the "Only
/// pending" 400 because the validation is already under way: poll instead
/// of failing.
#[tokio::test]
async fn challenge_post_race_falls_through_to_polling() {
    let mock = spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await;
    mock.inner.lock().unwrap().chall_race = true;
    let bundle = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", None)
        .await
        .expect("issuance should succeed after the race");
    assert!(bundle.cert_pem.contains("BEGIN CERTIFICATE"));
    assert_eq!(mock.count_exact("chall/1"), 1, "calls: {:?}", mock.calls());
    assert_eq!(mock.count("newOrder"), 1);
}

/// A validation we started ourselves that fails is a real failure (e.g.
/// DNS): no fresh order, no extra quota.
#[tokio::test]
async fn own_failed_validation_makes_no_new_order() {
    let mock = spawn(vec![1], vec![(1, Authz::new("pending", "pending"))]).await;
    mock.inner.lock().unwrap().chall_fails = true;
    let err = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", None)
        .await
        .expect_err("failed validation must fail issuance");
    assert!(err.to_string().contains("invalid"), "{err}");
    assert_eq!(mock.count("newOrder"), 1, "calls: {:?}", mock.calls());
}

/// A server that keeps reusing an unusable authz even after deactivation
/// costs at most 4 orders before giving up.
#[tokio::test]
async fn stale_authz_retries_are_capped_at_four_orders() {
    let mock = spawn(vec![1; 10], vec![(1, Authz::new("invalid", "invalid"))]).await;
    mock.inner.lock().unwrap().ignore_deactivate = true;
    let err = client(&mock, Arc::new(StubDns::default()))
        .issue_certificate("sub", None)
        .await
        .expect_err("must give up");
    assert!(err.to_string().contains("after 4 orders"), "{err}");
    assert_eq!(mock.count("newOrder"), 4, "calls: {:?}", mock.calls());
    assert_eq!(mock.count_exact("chall/1"), 0, "calls: {:?}", mock.calls());
}
