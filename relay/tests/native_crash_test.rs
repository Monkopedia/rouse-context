//! What `/crash` makes of the native-crash reports the FOSS app sends (#516).
//!
//! The payloads are the files the app's `NativeCrashReportTest` asserts its
//! output against, byte for byte, so this runs the real sanitizer, fingerprint
//! and dedup on exactly what leaves a device.

use rouse_relay::crash::{
    build_sanitized_report, CrashDecision, CrashDedup, CrashLimitsConfig, SanitizedReport,
};
use serde_json::Value;
use std::time::{Duration, Instant};

const CRASH_A: &str = include_str!("../../app/src/test/resources/native-crash/crash_a.json");
const CRASH_A_OTHER_BUILD: &str =
    include_str!("../../app/src/test/resources/native-crash/crash_a_other_build.json");
const CRASH_B: &str = include_str!("../../app/src/test/resources/native-crash/crash_b.json");

fn payload(json: &str) -> Value {
    serde_json::from_str(json).expect("fixture is JSON")
}

fn report(json: &str) -> SanitizedReport {
    build_sanitized_report(&payload(json)).expect("the relay must accept the payload")
}

#[test]
fn native_report_reaches_the_issue_intact() {
    let sent = payload(CRASH_A)["STACK_TRACE"]
        .as_str()
        .unwrap()
        .to_owned();
    let report = report(CRASH_A);

    assert!(!report.body.contains("[redacted"), "{}", report.body);
    assert!(!report.body.contains("[truncated]"), "{}", report.body);
    assert!(report.body.contains(&sent), "{}", report.body);
    assert!(
        report.title.starts_with("[crash] SIGSEGV ("),
        "{}",
        report.title
    );
}

#[test]
fn same_native_crash_in_another_build_has_the_same_fingerprint() {
    assert_ne!(CRASH_A, CRASH_A_OTHER_BUILD);
    assert_eq!(
        report(CRASH_A).fingerprint,
        report(CRASH_A_OTHER_BUILD).fingerprint
    );
}

/// The two crashes differ only inside one long mangled symbol.
#[test]
fn different_native_crashes_have_different_fingerprints() {
    assert_ne!(report(CRASH_A).fingerprint, report(CRASH_B).fingerprint);
}

/// Control for the test above: without the app's `|` separators the relay
/// redacts both symbols to the same text and merges the two crashes.
#[test]
fn unsplit_symbols_would_merge_different_crashes() {
    let a = report(&CRASH_A.replace('|', ""));
    let b = report(&CRASH_B.replace('|', ""));
    assert!(a.body.contains("[redacted-token]"));
    assert_eq!(a.fingerprint, b.fingerprint);
}

#[test]
fn spike_cap_applies_to_native_reports() {
    let cfg = CrashLimitsConfig {
        recurrence_comment_interval: Duration::ZERO,
        ..CrashLimitsConfig::default()
    };
    let max = cfg.per_fingerprint_max_reports;
    let dedup = CrashDedup::new(cfg);
    let now = Instant::now();
    let fp = report(CRASH_A).fingerprint;

    assert_eq!(dedup.decide_at(&fp, now), CrashDecision::CreateIssue);
    dedup.record_issue_number(&fp, 7);
    for _ in 1..max {
        assert!(matches!(
            dedup.decide_at(&fp, now),
            CrashDecision::AppendToIssue { issue: 7, .. }
        ));
    }
    assert_eq!(dedup.decide_at(&fp, now), CrashDecision::DropSpikeCapped);
}
