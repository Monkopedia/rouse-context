use rouse_relay::rate_limit::{
    ConnectionRateLimiter, FcmWakeThrottle, RateLimitConfig, RateLimiter,
};
use std::net::IpAddr;
use std::time::{Duration, Instant};

#[test]
fn wake_throttle_allows_first_wake_immediately() {
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let now = Instant::now();
    assert!(
        throttle.should_wake_at("dev1", now),
        "First wake should be allowed immediately"
    );
}

#[test]
fn wake_throttle_blocks_second_wake_within_10s() {
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let now = Instant::now();

    assert!(throttle.should_wake_at("dev1", now));

    // 1 second later — should be blocked
    assert!(
        !throttle.should_wake_at("dev1", now + Duration::from_secs(1)),
        "Wake within 1s should be blocked"
    );

    // 5 seconds later — still blocked
    assert!(
        !throttle.should_wake_at("dev1", now + Duration::from_secs(5)),
        "Wake within 5s should be blocked"
    );

    // 9 seconds later — still blocked
    assert!(
        !throttle.should_wake_at("dev1", now + Duration::from_secs(9)),
        "Wake within 9s should be blocked"
    );
}

#[test]
fn wake_throttle_allows_wake_after_10s() {
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let now = Instant::now();

    assert!(throttle.should_wake_at("dev1", now));
    assert!(
        throttle.should_wake_at("dev1", now + Duration::from_secs(10)),
        "Wake at exactly 10s should be allowed"
    );
}

#[test]
fn wake_throttle_allows_wake_well_after_cooldown() {
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let now = Instant::now();

    assert!(throttle.should_wake_at("dev1", now));
    assert!(
        throttle.should_wake_at("dev1", now + Duration::from_secs(60)),
        "Wake at 60s should be allowed"
    );
}

#[test]
fn wake_throttle_multiple_subdomains_are_independent() {
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let now = Instant::now();

    // Wake both subdomains
    assert!(throttle.should_wake_at("dev1", now));
    assert!(throttle.should_wake_at("dev2", now));

    // Both should be throttled within the cooldown
    assert!(
        !throttle.should_wake_at("dev1", now + Duration::from_secs(5)),
        "dev1 should still be throttled"
    );
    assert!(
        !throttle.should_wake_at("dev2", now + Duration::from_secs(5)),
        "dev2 should still be throttled"
    );

    // dev1 cooldown expires, dev2 remains throttled (different timing)
    let dev1_expired = now + Duration::from_secs(10);
    assert!(
        throttle.should_wake_at("dev1", dev1_expired),
        "dev1 cooldown should have expired"
    );
    assert!(
        throttle.should_wake_at("dev2", dev1_expired),
        "dev2 cooldown should have expired at same time"
    );

    // Now dev1 was just woken at dev1_expired, dev2 also just woken
    // dev1 blocked again, dev2 blocked again
    assert!(
        !throttle.should_wake_at("dev1", dev1_expired + Duration::from_secs(5)),
        "dev1 should be throttled again after re-wake"
    );
    assert!(
        !throttle.should_wake_at("dev2", dev1_expired + Duration::from_secs(5)),
        "dev2 should be throttled again after re-wake"
    );
}

// ── Sweep / unbounded-growth regression tests (issue #203) ─────────────

#[test]
fn fcm_throttle_sweep_caps_unbounded_growth_from_varying_keys() {
    // Simulate the DoS: attacker walks through many subdomain labels.
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let t0 = Instant::now();
    for i in 0..1000 {
        throttle.should_wake_at(&format!("attacker-{i}"), t0);
    }
    assert_eq!(throttle.len(), 1000);

    // Advance past TTL (2 × cooldown = 20s) and sweep.
    throttle.sweep_expired_at(t0 + Duration::from_secs(21));
    assert_eq!(
        throttle.len(),
        0,
        "all stale throttle entries must be evicted"
    );
}

#[test]
fn conn_limiter_sweep_caps_unbounded_growth_from_varying_keys() {
    // Simulate the DoS: many (ip, subdomain) combinations from a scan.
    let limiter = ConnectionRateLimiter::new(5, Duration::from_secs(60));
    let t0 = Instant::now();
    for i in 0..500 {
        let ip: IpAddr = format!("10.0.{}.{}", (i / 256) % 256, i % 256)
            .parse()
            .unwrap();
        let sub = format!("scan-{i}");
        limiter.allow_at(ip, &sub, t0);
    }
    assert_eq!(limiter.len(), 500);

    // Advance past TTL (2 × window = 120s) and sweep.
    limiter.sweep_expired_at(t0 + Duration::from_secs(121));
    assert_eq!(
        limiter.len(),
        0,
        "all stale conn-limiter entries must be evicted"
    );
}

#[test]
fn rate_limiter_sweep_caps_unbounded_growth_from_varying_keys() {
    // /request-subdomain style: attacker drives many distinct keys.
    let limiter = RateLimiter::new(RateLimitConfig {
        max_tokens: 3,
        refill_interval: Duration::from_secs(10),
    });
    let t0 = Instant::now();
    for i in 0..500 {
        limiter.try_acquire_at(&format!("key-{i}"), t0).unwrap();
    }
    assert_eq!(limiter.len(), 500);

    // TTL is 2 × max_tokens × refill_interval = 60s.
    limiter.sweep_expired_at(t0 + Duration::from_secs(61));
    assert_eq!(limiter.len(), 0, "all stale buckets must be evicted");
}

#[test]
fn sweep_preserves_hot_path_decisions() {
    // Semantic invariant: sweeping never changes what the limiter allows.
    // An entry that has aged past its window is equivalent (from the
    // limiter's perspective) to a never-seen entry.
    let limiter = ConnectionRateLimiter::new(2, Duration::from_secs(60));
    let ip: IpAddr = "1.2.3.4".parse().unwrap();
    let t0 = Instant::now();

    // Saturate the limit, then advance past the window and sweep.
    assert!(limiter.allow_at(ip, "dev1", t0));
    assert!(limiter.allow_at(ip, "dev1", t0));
    assert!(!limiter.allow_at(ip, "dev1", t0));

    let later = t0 + Duration::from_secs(200);
    limiter.sweep_expired_at(later);
    assert_eq!(limiter.len(), 0);

    // Post-sweep behaviour matches a fresh limiter.
    assert!(limiter.allow_at(ip, "dev1", later));
    assert!(limiter.allow_at(ip, "dev1", later));
    assert!(!limiter.allow_at(ip, "dev1", later));
}

#[test]
fn wake_throttle_successive_wakes_reset_cooldown() {
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let now = Instant::now();

    // First wake at t=0
    assert!(throttle.should_wake_at("dev1", now));

    // Second wake at t=10 (cooldown just expired)
    assert!(throttle.should_wake_at("dev1", now + Duration::from_secs(10)));

    // Blocked at t=15 (only 5s after second wake)
    assert!(
        !throttle.should_wake_at("dev1", now + Duration::from_secs(15)),
        "Should be blocked because cooldown restarted at t=10"
    );

    // Allowed at t=20 (10s after second wake)
    assert!(
        throttle.should_wake_at("dev1", now + Duration::from_secs(20)),
        "Should be allowed 10s after second wake"
    );
}

// ---------------------------------------------------------------------------
// Failed-wake cooldown (#774): repeated wakes that never bring the device
// online put the subdomain in a cooldown during which no wake is sent.
// ---------------------------------------------------------------------------

use rouse_relay::rate_limit::WakeFailurePolicy;

fn policy() -> WakeFailurePolicy {
    WakeFailurePolicy {
        strikes_to_trip: 3,
        strike_window: Duration::from_secs(600),
        base_cooldown: Duration::from_secs(60),
        max_cooldown: Duration::from_secs(900),
    }
}

fn throttle_with_policy() -> FcmWakeThrottle {
    FcmWakeThrottle::with_failure_policy(Duration::from_secs(10), Some(policy()))
}

#[test]
fn wake_cooldown_not_active_without_failures() {
    let throttle = throttle_with_policy();
    assert_eq!(throttle.cooldown_remaining_at("dev1", Instant::now()), None);
}

#[test]
fn wake_cooldown_trips_after_strikes_to_trip_failures() {
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    assert_eq!(throttle.record_wake_failed_at("dev1", t0), None);
    assert_eq!(
        throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(20)),
        None
    );
    assert_eq!(
        throttle.cooldown_remaining_at("dev1", t0 + Duration::from_secs(20)),
        None,
        "two failures must not trip a three-strike policy"
    );
    let tripped = throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(40));
    assert_eq!(tripped, Some(Duration::from_secs(60)));
    assert_eq!(
        throttle.cooldown_remaining_at("dev1", t0 + Duration::from_secs(70)),
        Some(Duration::from_secs(30))
    );
    assert_eq!(
        throttle.cooldown_remaining_at("dev1", t0 + Duration::from_secs(100)),
        None,
        "cooldown ends after base_cooldown"
    );
}

#[test]
fn wake_cooldown_is_per_subdomain() {
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    for i in 0..3 {
        throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(i));
    }
    assert!(throttle
        .cooldown_remaining_at("dev1", t0 + Duration::from_secs(3))
        .is_some());
    assert_eq!(
        throttle.cooldown_remaining_at("dev2", t0 + Duration::from_secs(3)),
        None
    );
}

#[test]
fn wake_cooldown_strikes_outside_window_do_not_accumulate() {
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    throttle.record_wake_failed_at("dev1", t0);
    throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(700));
    assert_eq!(
        throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(1400)),
        None,
        "failures spread wider than strike_window apart must not trip"
    );
}

#[test]
fn wake_cooldown_doubles_on_failed_probe_and_caps() {
    let throttle = throttle_with_policy();
    let mut now = Instant::now();
    for _ in 0..3 {
        throttle.record_wake_failed_at("dev1", now);
    }
    // Each probe after a cooldown that fails again re-trips at once, with
    // the cooldown doubled: 120, 240, 480, then capped at 900.
    let mut expected = 60;
    for _ in 0..5 {
        now += Duration::from_secs(expected);
        expected = (expected * 2).min(900);
        assert_eq!(
            throttle.record_wake_failed_at("dev1", now),
            Some(Duration::from_secs(expected))
        );
    }
    assert_eq!(expected, 900);
}

#[test]
fn wake_cooldown_escalation_resets_after_quiet_period() {
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    for _ in 0..3 {
        throttle.record_wake_failed_at("dev1", t0);
    }
    // Cooldown ends at t0+60; nothing happens for a full strike_window after.
    let later = t0 + Duration::from_secs(60 + 601);
    assert_eq!(
        throttle.record_wake_failed_at("dev1", later),
        None,
        "a failure after a quiet period starts counting from scratch"
    );
}

#[test]
fn wake_cooldown_cleared_by_clear() {
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    for _ in 0..3 {
        throttle.record_wake_failed_at("dev1", t0);
    }
    assert!(throttle.cooldown_remaining_at("dev1", t0).is_some());
    // The device registered a session: it is demonstrably reachable.
    throttle.clear("dev1");
    assert_eq!(throttle.cooldown_remaining_at("dev1", t0), None);
    assert_eq!(
        throttle.record_wake_failed_at("dev1", t0),
        None,
        "clear() also forgets accumulated strikes"
    );
}

#[test]
fn wake_cooldown_disabled_policy_never_trips() {
    let throttle = FcmWakeThrottle::with_failure_policy(Duration::from_secs(10), None);
    let t0 = Instant::now();
    for i in 0..20 {
        assert_eq!(
            throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(i)),
            None
        );
    }
    assert_eq!(throttle.cooldown_remaining_at("dev1", t0), None);
}

#[test]
fn wake_cooldown_default_policy_is_enabled() {
    // FcmWakeThrottle::new is what production uses; it must carry the
    // failed-wake cooldown, not silently opt out of it.
    let throttle = FcmWakeThrottle::new(Duration::from_secs(10));
    let t0 = Instant::now();
    let d = WakeFailurePolicy::default();
    let mut tripped = None;
    for _ in 0..d.strikes_to_trip {
        tripped = throttle.record_wake_failed_at("dev1", t0);
    }
    assert_eq!(tripped, Some(d.base_cooldown));
}

#[test]
fn wake_cooldown_sweep_keeps_active_and_drops_expired() {
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    for _ in 0..3 {
        throttle.record_wake_failed_at("dev1", t0);
    }
    throttle.record_wake_failed_at("dev2", t0);
    throttle.sweep_expired_at(t0 + Duration::from_secs(30));
    assert!(throttle
        .cooldown_remaining_at("dev1", t0 + Duration::from_secs(30))
        .is_some());
    // Long after everything lapsed, both are gone: dev2's lone strike no
    // longer counts toward a trip.
    let late = t0 + Duration::from_secs(5000);
    throttle.sweep_expired_at(late);
    assert!(throttle.is_empty());
}

#[test]
fn wake_cooldown_ignores_failures_landing_during_cooldown() {
    // Pushes sent just before the trip fail while the cooldown runs. They are
    // not probes: they must neither count nor extend or double the cooldown.
    let throttle = throttle_with_policy();
    let t0 = Instant::now();
    for _ in 0..3 {
        throttle.record_wake_failed_at("dev1", t0);
    }
    assert_eq!(
        throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(10)),
        None
    );
    assert_eq!(
        throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(20)),
        None
    );
    assert_eq!(
        throttle.cooldown_remaining_at("dev1", t0 + Duration::from_secs(20)),
        Some(Duration::from_secs(40)),
        "the cooldown still ends at base_cooldown after the trip"
    );
    // The real probe after it ends doubles once: 1 -> 2 minutes.
    assert_eq!(
        throttle.record_wake_failed_at("dev1", t0 + Duration::from_secs(60)),
        Some(Duration::from_secs(120))
    );
}
