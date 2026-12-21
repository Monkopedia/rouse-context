use rouse_relay::config::RelayConfig;
use std::io::Write;
use tempfile::NamedTempFile;

fn write_toml(content: &str) -> NamedTempFile {
    let mut f = NamedTempFile::new().unwrap();
    f.write_all(content.as_bytes()).unwrap();
    f
}

/// Build a VALID_TOML with a per-test `api_token_env` name.
///
/// Rust integration tests all share a single process, and `std::env` is
/// process-global. Two tests that toggle the same env var will race under
/// default parallel execution (cargo runs test fns on a thread pool). By
/// parameterising the env var name per test, each test owns an isolated
/// namespace, so `set_var` / `remove_var` from one test cannot affect
/// assertions in another. This is cheaper and less brittle than serialising
/// the whole test file behind a mutex.
fn valid_toml_with_cf_env(api_token_env: &str) -> String {
    format!(
        r#"
[server]
bind_addr = "0.0.0.0:8443"
relay_hostname = "relay.rousecontext.com"

[tls]
cert_path = "/etc/relay/cert.pem"
key_path = "/etc/relay/key.pem"

[firebase]
project_id = "rouse-context"
service_account_path = "/etc/relay/firebase-sa.json"

[cloudflare]
zone_id = "test-zone-id"
api_token_env = "{api_token_env}"

[limits]
max_streams_per_device = 16
wake_rate_limit = 6
"#
    )
}

const VALID_TOML: &str = r#"
[server]
bind_addr = "0.0.0.0:8443"
relay_hostname = "relay.rousecontext.com"

[tls]
cert_path = "/etc/relay/cert.pem"
key_path = "/etc/relay/key.pem"

[firebase]
project_id = "rouse-context"
service_account_path = "/etc/relay/firebase-sa.json"

[cloudflare]
zone_id = "test-zone-id"
api_token_env = "CF_API_TOKEN"

[limits]
max_streams_per_device = 16
wake_rate_limit = 6
"#;

#[test]
fn parse_valid_toml() {
    let f = write_toml(VALID_TOML);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    assert_eq!(cfg.server.bind_addr, "0.0.0.0:8443");
    assert_eq!(cfg.server.relay_hostname, "relay.rousecontext.com");
    assert_eq!(cfg.tls.cert_path, "/etc/relay/cert.pem");
    assert_eq!(cfg.tls.key_path, "/etc/relay/key.pem");
    assert_eq!(cfg.firebase.project_id, "rouse-context");
    assert_eq!(cfg.cloudflare.zone_id, "test-zone-id");
    assert_eq!(cfg.cloudflare.api_token_env, "CF_API_TOKEN");
    assert_eq!(cfg.limits.max_streams_per_device, 16);
    assert_eq!(cfg.limits.wake_rate_limit, 6);
}

#[test]
fn missing_file_uses_defaults() {
    let cfg = RelayConfig::default();
    assert_eq!(cfg.server.bind_addr, "0.0.0.0:443");
    assert_eq!(cfg.limits.max_streams_per_device, 32);
    assert_eq!(cfg.limits.wake_rate_limit, 6);
    assert_eq!(cfg.limits.conn_rate_limit_max, 200);
    assert_eq!(cfg.limits.conn_rate_limit_window_secs, 60);
}

#[test]
fn conn_rate_limit_defaults_when_omitted_from_toml() {
    // VALID_TOML does not set conn_rate_limit_*, so defaults should apply.
    let f = write_toml(VALID_TOML);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    assert_eq!(cfg.limits.conn_rate_limit_max, 200);
    assert_eq!(cfg.limits.conn_rate_limit_window_secs, 60);
}

#[test]
fn conn_rate_limit_overridable_via_toml() {
    let toml = r#"
[limits]
conn_rate_limit_max = 42
conn_rate_limit_window_secs = 15
"#;
    let f = write_toml(toml);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    assert_eq!(cfg.limits.conn_rate_limit_max, 42);
    assert_eq!(cfg.limits.conn_rate_limit_window_secs, 15);
    // Other limits should still carry their defaults.
    assert_eq!(cfg.limits.max_streams_per_device, 32);
    assert_eq!(cfg.limits.wake_rate_limit, 6);
}

#[test]
fn env_var_overrides_toml() {
    let f = write_toml(VALID_TOML);
    // Set env var that should override bind_addr
    std::env::set_var("RELAY_BIND_ADDR", "127.0.0.1:9443");
    let cfg = RelayConfig::from_file_with_env(f.path()).unwrap();
    assert_eq!(cfg.server.bind_addr, "127.0.0.1:9443");
    std::env::remove_var("RELAY_BIND_ADDR");
}

#[test]
fn env_var_overrides_relay_hostname() {
    let f = write_toml(VALID_TOML);
    std::env::set_var("RELAY_HOSTNAME", "test.example.com");
    let cfg = RelayConfig::from_file_with_env(f.path()).unwrap();
    assert_eq!(cfg.server.relay_hostname, "test.example.com");
    std::env::remove_var("RELAY_HOSTNAME");
}

#[test]
fn missing_required_cloudflare_token_env_var_fails() {
    // Use a test-unique env var name so a concurrent test can't accidentally
    // set "CF_API_TOKEN" and flip this assertion. See `valid_toml_with_cf_env`.
    let var_name = "CF_API_TOKEN_MISSING_TEST";
    let toml = valid_toml_with_cf_env(var_name);
    let f = write_toml(&toml);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    // Ensure the var is unset before resolving (defensive — no other test
    // should ever touch this name, but we guard against a polluted caller env).
    std::env::remove_var(var_name);
    let result = cfg.cloudflare.resolve_api_token();
    assert!(result.is_err());
    let err_msg = result.unwrap_err().to_string();
    assert!(
        err_msg.contains(var_name),
        "Error should mention the missing env var name, got: {err_msg}"
    );
}

#[test]
fn resolve_cloudflare_token_succeeds_when_set() {
    // Use a test-unique env var name — see sibling test for rationale.
    let var_name = "CF_API_TOKEN_SUCCESS_TEST";
    let toml = valid_toml_with_cf_env(var_name);
    let f = write_toml(&toml);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    std::env::set_var(var_name, "test-token-value");
    let token = cfg.cloudflare.resolve_api_token().unwrap();
    assert_eq!(token, "test-token-value");
    std::env::remove_var(var_name);
}

#[test]
fn partial_toml_fills_defaults() {
    let partial = r#"
[server]
relay_hostname = "custom.example.com"
"#;
    let f = write_toml(partial);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    // relay_hostname from file
    assert_eq!(cfg.server.relay_hostname, "custom.example.com");
    // bind_addr should be default
    assert_eq!(cfg.server.bind_addr, "0.0.0.0:443");
    // limits should be defaults
    assert_eq!(cfg.limits.max_streams_per_device, 32);
    assert_eq!(cfg.limits.wake_rate_limit, 6);
}

#[test]
fn wrong_secret_throttle_defaults() {
    // #811: 5 invalid-secret attempts per (IP, subdomain) per hour.
    let cfg = RelayConfig::default();
    assert_eq!(cfg.limits.wrong_secret_max_failures, 5);
    assert_eq!(cfg.limits.wrong_secret_window_secs, 3600);
    assert!(cfg.limits.wrong_secret_max_entries > 0);

    let f = write_toml(VALID_TOML);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    assert_eq!(cfg.limits.wrong_secret_max_failures, 5);
    assert_eq!(cfg.limits.wrong_secret_window_secs, 3600);
}

#[test]
fn wrong_secret_throttle_overridable_via_toml() {
    let toml = r#"
[limits]
wrong_secret_max_failures = 3
wrong_secret_window_secs = 120
wrong_secret_max_entries = 77
"#;
    let f = write_toml(toml);
    let cfg = RelayConfig::from_file(f.path()).unwrap();
    assert_eq!(cfg.limits.wrong_secret_max_failures, 3);
    assert_eq!(cfg.limits.wrong_secret_window_secs, 120);
    assert_eq!(cfg.limits.wrong_secret_max_entries, 77);
    assert_eq!(cfg.limits.conn_rate_limit_max, 200);
}

/// `RELAY_CF_ZONE_ID` (rendered into /etc/rouse-relay/env by relay-deploy.yml
/// from the `CLOUDFLARE_ZONE_ID` GitHub secret) is the source of truth for the
/// Cloudflare zone id: it overrides `[cloudflare].zone_id` in relay.toml. An
/// empty value is treated as unset, so a missing secret rendered as
/// `RELAY_CF_ZONE_ID=` cannot blank the zone id and silently drop the relay to
/// the stub ACME/DNS clients (#952).
///
/// All four cases (set, empty, whitespace-only, unset) live in one test fn
/// because they share the process-global `RELAY_CF_ZONE_ID` and would race if
/// split across parallel tests.
#[test]
fn cf_zone_id_env_overrides_toml_and_empty_is_ignored() {
    let f = write_toml(VALID_TOML);

    std::env::set_var("RELAY_CF_ZONE_ID", "env-zone-id");
    let cfg = RelayConfig::from_file_with_env(f.path()).unwrap();
    assert_eq!(cfg.cloudflare.zone_id, "env-zone-id");

    std::env::set_var("RELAY_CF_ZONE_ID", "");
    let cfg = RelayConfig::from_file_with_env(f.path()).unwrap();
    assert_eq!(cfg.cloudflare.zone_id, "test-zone-id");

    std::env::set_var("RELAY_CF_ZONE_ID", "   ");
    let cfg = RelayConfig::from_file_with_env(f.path()).unwrap();
    assert_eq!(cfg.cloudflare.zone_id, "test-zone-id");

    std::env::remove_var("RELAY_CF_ZONE_ID");
    let cfg = RelayConfig::from_file_with_env(f.path()).unwrap();
    assert_eq!(cfg.cloudflare.zone_id, "test-zone-id");
}
