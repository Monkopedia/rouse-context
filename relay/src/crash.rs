//! Crash-report ingestion for `foss`-flavor devices (issue #464).
//!
//! `foss` builds report crashes via ACRA's `HttpSender`, which POSTs a JSON
//! object keyed by ACRA `ReportField` names to `POST /crash`. Crashlytics has
//! no server-side ingestion API, so both flavors converge on GitHub issues:
//! the relay turns an ACRA report into a sanitized, deduped issue labeled
//! `crash`, mirroring the existing Crashlytics→issue automation.
//!
//! Pipeline (see [`CrashService::process`]):
//!   1. **sanitize** — allowlist a handful of non-identifying fields and redact
//!      emails / IPs / on-device paths / long tokens from the stack trace.
//!   2. **dedup** — fingerprint the stack trace; the same fingerprint appends a
//!      comment to its existing issue instead of opening a new one.
//!   3. **spike-cap** — cap reports-per-fingerprint per time window so one
//!      crash loop can't append forever; a global cap bounds *new* issues per
//!      window so fingerprint-varying abuse can't open unlimited issues.
//!   4. **file** — create/append a GitHub issue, if a token is configured.
//!
//! ## Security / abuse surface
//!
//! `/crash` accepts unauthenticated external POSTs and (indirectly) files
//! GitHub issues, so it is an abuse vector (cf. the #472 SSRF lesson). It is
//! protected WITHOUT requiring device auth — ACRA's `HttpSender` cannot present
//! the device mTLS client cert, and crashes must be reportable before a device
//! is even provisioned. Instead the endpoint layers:
//!   * a **per-IP token-bucket rate limit** (rejects raw flooding from one
//!     source with 429),
//!   * the **per-fingerprint spike-cap** (one crash loop ⇒ at most N
//!     touches/window), and
//!   * a **global new-issue cap** (the real backstop: even an attacker rotating
//!     source IPs and fingerprints cannot create more than N issues/window).
//!
//! All three are in-memory and reset on restart; the global cap means the
//! worst case after a restart is a bounded re-burst, not unbounded filing.

use crate::rate_limit::{RateLimitConfig, RateLimiter};
use async_trait::async_trait;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};
use thiserror::Error;
use tracing::{info, warn};

/// ACRA `ReportField` names retained in the issue. Dropping everything else is
/// the core of sanitization: identifying fields (`INSTALLATION_ID`,
/// `DEVICE_ID`, `USER_EMAIL`, `USER_IP`, `LOGCAT`, `SHARED_PREFERENCES`, …) are
/// never echoed into a public GitHub issue.
const ALLOWLISTED_FIELDS: &[(&str, &str)] = &[
    ("APP_VERSION_NAME", "App version"),
    ("APP_VERSION_CODE", "App version code"),
    ("ANDROID_VERSION", "Android version"),
    ("PHONE_MODEL", "Device model"),
    ("BRAND", "Device brand"),
    ("PACKAGE_NAME", "Package"),
];

/// Maximum stack-trace characters embedded in an issue body. Bounds memory and
/// issue size if a device sends a pathologically long trace.
const MAX_STACK_TRACE_CHARS: usize = 16_000;

/// Label the relay puts on every crash issue it files. Dedup search only trusts
/// issues carrying it: the repo is public, so anyone can open an issue quoting
/// a fingerprint marker, but only triage-level accounts can apply labels.
const CRASH_LABEL: &str = "crash";

/// Bound on the open-issue search done on a dedup miss. It runs on the `/crash`
/// request path, and on timeout we just open a new issue as before.
const SEARCH_TIMEOUT: Duration = Duration::from_secs(5);

// ---------------------------------------------------------------------------
// Sanitization
// ---------------------------------------------------------------------------

fn email_re() -> &'static regex::Regex {
    static RE: OnceLock<regex::Regex> = OnceLock::new();
    RE.get_or_init(|| {
        regex::Regex::new(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}").unwrap()
    })
}

fn ipv4_re() -> &'static regex::Regex {
    static RE: OnceLock<regex::Regex> = OnceLock::new();
    RE.get_or_init(|| regex::Regex::new(r"\b\d{1,3}(?:\.\d{1,3}){3}\b").unwrap())
}

/// On-device storage paths whose later components can embed a user/profile
/// identifier. We keep the well-known prefix (useful signal) and redact the
/// trailing path so an account name in e.g. `/storage/emulated/0/Android/...`
/// never lands in a public issue.
fn user_path_re() -> &'static regex::Regex {
    static RE: OnceLock<regex::Regex> = OnceLock::new();
    RE.get_or_init(|| {
        regex::Regex::new(
            r"(/data/user/\d+|/data/data|/storage/emulated/\d+|/sdcard|/home/[^/\s]+|/Users/[^/\s]+)(/\S*)?",
        )
        .unwrap()
    })
}

/// Long opaque runs (>= 32 chars of token-ish characters with no separators)
/// look like bearer tokens / keys rather than code identifiers (which contain
/// dots). Redact them defensively.
fn long_token_re() -> &'static regex::Regex {
    static RE: OnceLock<regex::Regex> = OnceLock::new();
    RE.get_or_init(|| regex::Regex::new(r"[A-Za-z0-9_\-]{32,}").unwrap())
}

/// The one long token [long_token_re] lets through (#755): R8's mapping id in
/// the source-file slot of a stack frame, `\tat <method>(r8-map-id-<hex>:<line>)`.
/// A release build rewrites every frame's `SourceFile` to this; it identifies
/// the build (it is the `pg_map_id` in that build's `mapping.txt`), not the
/// user, and is what ties a trace to its mapping. Anchored to a whole frame
/// line so the same token anywhere else, e.g. in an exception message, is
/// still redacted. Group 1 is exactly the exempt span.
fn r8_frame_file_re() -> &'static regex::Regex {
    static RE: OnceLock<regex::Regex> = OnceLock::new();
    RE.get_or_init(|| {
        regex::Regex::new(r"(?m)^\t+at [^\s()]+\((r8-map-id-[0-9a-f]{64}):\d+\)\r?$").unwrap()
    })
}

/// Redact anything resembling private user data from free text (stack traces).
/// The field allowlist already drops identifying ACRA fields; this scrubs the
/// one free-form field we DO keep.
pub fn sanitize_text(input: &str) -> String {
    let s = email_re().replace_all(input, "[redacted-email]");
    let s = ipv4_re().replace_all(&s, "[redacted-ip]");
    let s = user_path_re().replace_all(&s, "$1/[redacted-path]");
    let exempt: Vec<_> = r8_frame_file_re()
        .captures_iter(&s)
        .filter_map(|c| c.get(1).map(|m| m.range()))
        .collect();
    let s = long_token_re().replace_all(&s, |c: &regex::Captures| {
        let m = c.get(0).unwrap();
        if exempt.contains(&m.range()) {
            m.as_str().to_owned()
        } else {
            "[redacted-token]".to_owned()
        }
    });
    // Defang GitHub markup: the sanitized text is interpolated into a public
    // GitHub issue title/body (the allowlisted fields render outside the fenced
    // code block). A crafted crash report could otherwise inject `@mentions`
    // (notification-email spam) or `#123` issue refs (cross-reference spam) to
    // arbitrary users/issues, bounded only by the 20/hr global cap. A zero-width
    // space after `@`/`#` breaks GitHub's parser without changing the displayed
    // text.
    s.replace('@', "@\u{200B}").replace('#', "#\u{200B}")
}

// ---------------------------------------------------------------------------
// Fingerprinting
// ---------------------------------------------------------------------------

/// Compute a stable fingerprint for a stack trace.
///
/// Stability across app versions matters: we key on the exception class plus
/// the top frames with their *line numbers stripped* (`Foo.kt:42` → `Foo.kt`),
/// and drop the exception message (it often embeds variable data). Two reports
/// of the same logical crash fingerprint identically so they dedup onto one
/// issue.
pub fn fingerprint(stack_trace: &str) -> String {
    let mut normalized = String::new();
    let mut frames = 0usize;
    for (i, raw_line) in stack_trace.lines().enumerate() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if i == 0 {
            // Header: keep the exception class, drop the message after ':'.
            let class = line.split(':').next().unwrap_or(line).trim();
            normalized.push_str(class);
            normalized.push('\n');
            continue;
        }
        if let Some(frame) = line.strip_prefix("at ") {
            // Strip the "(File.kt:NN)" location so line-number churn doesn't
            // change the fingerprint; keep the qualified method.
            let method = frame.split('(').next().unwrap_or(frame).trim();
            normalized.push_str(method);
            normalized.push('\n');
            frames += 1;
            if frames >= 8 {
                break;
            }
        }
    }
    if normalized.is_empty() {
        normalized.push_str(stack_trace.trim());
    }
    let digest = Sha256::digest(normalized.as_bytes());
    hex_lower(&digest[..8])
}

fn hex_lower(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

// ---------------------------------------------------------------------------
// Report → sanitized issue
// ---------------------------------------------------------------------------

/// A sanitized crash report ready to become a GitHub issue.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SanitizedReport {
    pub fingerprint: String,
    pub title: String,
    pub body: String,
}

fn json_str(raw: &Value, key: &str) -> Option<String> {
    match raw.get(key) {
        Some(Value::String(s)) if !s.is_empty() => Some(s.clone()),
        Some(Value::Number(n)) => Some(n.to_string()),
        _ => None,
    }
}

/// Build a sanitized report from an ACRA JSON payload, or `None` if it carries
/// no usable stack trace (an empty/garbage POST we refuse to file).
pub fn build_sanitized_report(raw: &Value) -> Option<SanitizedReport> {
    let stack_raw = json_str(raw, "STACK_TRACE")?;
    let mut stack = sanitize_text(stack_raw.trim());
    if stack.is_empty() {
        return None;
    }
    if stack.chars().count() > MAX_STACK_TRACE_CHARS {
        let truncated: String = stack.chars().take(MAX_STACK_TRACE_CHARS).collect();
        stack = format!("{truncated}\n… [truncated]");
    }

    let fp = fingerprint(&stack);
    let title = build_title(&stack, &fp);

    let mut body = String::new();
    body.push_str("Automated crash report from a `foss`-flavor build (ACRA → relay `/crash`).\n\n");
    for (field, label) in ALLOWLISTED_FIELDS {
        if let Some(val) = json_str(raw, field) {
            // Allowlisted fields are non-identifying, but sanitize defensively.
            body.push_str(&format!("- **{label}:** {}\n", sanitize_text(&val)));
        }
    }
    body.push_str("\n```\n");
    body.push_str(&stack);
    body.push_str("\n```\n\n");
    // Machine-readable marker: on an in-memory miss, dedup searches open issues
    // for it so a restart or evicted entry doesn't open a duplicate (#914).
    body.push_str(&fingerprint_marker(&fp));
    body.push('\n');

    Some(SanitizedReport {
        fingerprint: fp,
        title,
        body,
    })
}

fn fingerprint_marker(fp: &str) -> String {
    format!("<!-- crash-fingerprint: {fp} -->")
}

fn build_title(stack: &str, fp: &str) -> String {
    let first = stack.lines().next().unwrap_or("").trim();
    let class = first.split(':').next().unwrap_or(first).trim();
    // Short, leading-package-stripped exception name for readability.
    let short = class.rsplit('.').next().unwrap_or(class);
    let short = if short.is_empty() { "Crash" } else { short };
    format!("[crash] {short} ({fp})")
}

// ---------------------------------------------------------------------------
// Dedup + spike-cap + global cap
// ---------------------------------------------------------------------------

/// Tunables for the dedup / capping logic.
#[derive(Debug, Clone)]
pub struct CrashLimitsConfig {
    /// Sliding window for the per-fingerprint spike-cap.
    pub per_fingerprint_window: Duration,
    /// Max reports (create + appends) accepted per fingerprint per window.
    pub per_fingerprint_max_reports: u32,
    /// Sliding window for the global new-issue cap.
    pub global_window: Duration,
    /// Max NEW issues created across all fingerprints per global window.
    pub global_max_new_issues: u32,
    /// Minimum gap between GitHub posts (the create, or a recurrence comment)
    /// for one fingerprint. Reports inside the gap are counted and the count
    /// goes into the next comment (#948).
    pub recurrence_comment_interval: Duration,
    /// Upper bound on tracked fingerprints. `/crash` is unauthenticated, so
    /// distinct fingerprints must not grow the map without limit.
    pub max_tracked_fingerprints: usize,
}

impl Default for CrashLimitsConfig {
    fn default() -> Self {
        Self {
            per_fingerprint_window: Duration::from_secs(3600),
            per_fingerprint_max_reports: 5,
            global_window: Duration::from_secs(3600),
            global_max_new_issues: 20,
            recurrence_comment_interval: Duration::from_secs(600),
            max_tracked_fingerprints: 1024,
        }
    }
}

/// What to do with a freshly-fingerprinted report.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CrashDecision {
    /// First sighting (this window) — open a new issue.
    CreateIssue,
    /// Known fingerprint — append to its existing issue. `suppressed` is the
    /// number of reports throttled or spike-capped since the last post.
    AppendToIssue { issue: u64, suppressed: u32 },
    /// Posted for this fingerprint less than `recurrence_comment_interval`
    /// ago (or a post is in flight): counted for the next comment.
    Throttled,
    /// Spike-capped: too many reports for this fingerprint this window.
    DropSpikeCapped,
    /// Global cap reached: refuse to open another new issue this window.
    DropGlobalCapped,
}

struct FingerprintState {
    issue_number: Option<u64>,
    window_start: Instant,
    reports_in_window: u32,
    last_seen: Instant,
    /// When we last created the issue or commented on it (or started to).
    last_post: Option<Instant>,
    /// Reports since `last_post` that were not posted.
    suppressed: u32,
}

struct DedupInner {
    fingerprints: HashMap<String, FingerprintState>,
    global_window_start: Instant,
    global_new_issues: u32,
}

/// In-memory dedup / spike-cap / global-cap registry. Thread-safe; resets on
/// relay restart. Time is injectable (`*_at`) for deterministic tests.
pub struct CrashDedup {
    cfg: CrashLimitsConfig,
    inner: Mutex<DedupInner>,
}

impl CrashDedup {
    pub fn new(cfg: CrashLimitsConfig) -> Self {
        Self {
            cfg,
            inner: Mutex::new(DedupInner {
                fingerprints: HashMap::new(),
                global_window_start: Instant::now(),
                global_new_issues: 0,
            }),
        }
    }

    pub fn decide(&self, fp: &str) -> CrashDecision {
        self.decide_at(fp, Instant::now())
    }

    pub fn decide_at(&self, fp: &str, now: Instant) -> CrashDecision {
        let mut inner = self.inner.lock().unwrap();

        // Roll the global window.
        if now.duration_since(inner.global_window_start) >= self.cfg.global_window {
            inner.global_window_start = now;
            inner.global_new_issues = 0;
        }

        if !inner.fingerprints.contains_key(fp) {
            self.make_room(&mut inner, now);
        }
        let entry = inner
            .fingerprints
            .entry(fp.to_string())
            .or_insert_with(|| FingerprintState {
                issue_number: None,
                window_start: now,
                reports_in_window: 0,
                last_seen: now,
                last_post: None,
                suppressed: 0,
            });
        entry.last_seen = now;

        // Recurrence throttle (#948): one crash often arrives as several
        // reports within seconds. Inside the interval since the last post (or
        // while the first report's search/create is still in flight) just
        // count it. Checked before the spike cap so a burst doesn't use up the
        // cap and starve the comment that carries its count.
        if let Some(last) = entry.last_post {
            if now.duration_since(last) < self.cfg.recurrence_comment_interval {
                entry.suppressed = entry.suppressed.saturating_add(1);
                return CrashDecision::Throttled;
            }
        }

        // Roll the per-fingerprint window (keep the known issue number so a
        // recurring crash keeps appending to the same issue across windows).
        if now.duration_since(entry.window_start) >= self.cfg.per_fingerprint_window {
            entry.window_start = now;
            entry.reports_in_window = 0;
        }

        entry.reports_in_window += 1;
        if entry.reports_in_window > self.cfg.per_fingerprint_max_reports {
            entry.suppressed = entry.suppressed.saturating_add(1);
            return CrashDecision::DropSpikeCapped;
        }

        if let Some(number) = entry.issue_number {
            entry.last_post = Some(now);
            return CrashDecision::AppendToIssue {
                issue: number,
                suppressed: std::mem::take(&mut entry.suppressed),
            };
        }

        // Needs a new issue — check the global backstop.
        if inner.global_new_issues >= self.cfg.global_max_new_issues {
            return CrashDecision::DropGlobalCapped;
        }
        inner.global_new_issues += 1;
        // Mark the post now, not when it completes, so the rest of a burst is
        // throttled while this report searches/creates.
        if let Some(entry) = inner.fingerprints.get_mut(fp) {
            entry.last_post = Some(now);
        }
        CrashDecision::CreateIssue
    }

    /// Record the issue number after a successful create, so subsequent reports
    /// for this fingerprint append instead of opening duplicates.
    pub fn record_issue_number(&self, fp: &str, number: u64) {
        let mut inner = self.inner.lock().unwrap();
        if let Some(entry) = inner.fingerprints.get_mut(fp) {
            entry.issue_number = Some(number);
        }
    }

    /// Evict fingerprint entries not seen within 2× the per-fingerprint window
    /// so the map stays small between floods; `max_tracked_fingerprints` is the
    /// hard bound. Dropping an idle entry only loses
    /// dedup for a crash that hasn't recurred in a long time (it would open a
    /// fresh issue next time, which is fine).
    pub fn sweep_expired(&self) {
        self.sweep_expired_at(Instant::now());
    }

    /// A create or comment failed: lift the throttle so the next report can
    /// retry, and put `unposted` reports back into the suppressed count.
    pub fn post_failed(&self, fp: &str, unposted: u32) {
        let mut inner = self.inner.lock().unwrap();
        if let Some(entry) = inner.fingerprints.get_mut(fp) {
            entry.last_post = None;
            entry.suppressed = entry.suppressed.saturating_add(unposted);
        }
    }

    /// How long an idle entry is kept (see [`Self::sweep_expired`]).
    fn entry_ttl(&self) -> Duration {
        self.cfg.per_fingerprint_window.saturating_mul(2)
    }

    /// Before inserting a new fingerprint at the cap, drop expired entries and
    /// then, if still full, the least recently seen ones. A flood of distinct
    /// fingerprints can evict a real one; that costs at most one extra comment
    /// (its issue is found again by search), never unbounded memory.
    fn make_room(&self, inner: &mut DedupInner, now: Instant) {
        let cap = self.cfg.max_tracked_fingerprints.max(1);
        if inner.fingerprints.len() < cap {
            return;
        }
        let ttl = self.entry_ttl();
        inner
            .fingerprints
            .retain(|_, st| now.duration_since(st.last_seen) < ttl);
        while inner.fingerprints.len() >= cap {
            let Some(oldest) = inner
                .fingerprints
                .iter()
                .min_by_key(|(_, st)| st.last_seen)
                .map(|(k, _)| k.clone())
            else {
                break;
            };
            inner.fingerprints.remove(&oldest);
        }
    }

    pub fn sweep_expired_at(&self, now: Instant) {
        let ttl = self.entry_ttl();
        let mut inner = self.inner.lock().unwrap();
        inner
            .fingerprints
            .retain(|_, st| now.duration_since(st.last_seen) < ttl);
    }

    pub fn tracked_fingerprints(&self) -> usize {
        self.inner.lock().unwrap().fingerprints.len()
    }
}

// ---------------------------------------------------------------------------
// GitHub issue filing
// ---------------------------------------------------------------------------

#[derive(Debug, Error)]
pub enum GitHubError {
    #[error("http error: {0}")]
    Http(String),
    #[error("github api error: status {0}: {1}")]
    Api(u16, String),
}

/// Files / appends GitHub issues. Behind a trait so tests substitute a fake
/// and the relay never needs network access to exercise the pipeline.
#[async_trait]
pub trait GitHubIssueFiler: Send + Sync {
    async fn create_issue(
        &self,
        title: &str,
        body: &str,
        labels: &[&str],
    ) -> Result<u64, GitHubError>;
    async fn comment_issue(&self, number: u64, body: &str) -> Result<(), GitHubError>;
    /// The oldest OPEN issue whose body carries this fingerprint's marker, if
    /// any. Lets dedup survive a relay restart or an evicted map entry (#914).
    async fn find_open_issue(&self, fingerprint: &str) -> Result<Option<u64>, GitHubError>;
}

/// Real filer talking to the GitHub REST API.
pub struct RealGitHubIssueFiler {
    http: reqwest::Client,
    api_base: String,
    repo: String,
    token: String,
    search_timeout: Duration,
}

impl RealGitHubIssueFiler {
    pub fn new(api_base: String, repo: String, token: String) -> Self {
        Self {
            http: crate::http_client::client(),
            api_base: api_base.trim_end_matches('/').to_string(),
            repo,
            token,
            search_timeout: SEARCH_TIMEOUT,
        }
    }

    /// Override the open-issue search timeout (tests use a short one).
    pub fn with_search_timeout(mut self, timeout: Duration) -> Self {
        self.search_timeout = timeout;
        self
    }
}

#[async_trait]
impl GitHubIssueFiler for RealGitHubIssueFiler {
    async fn create_issue(
        &self,
        title: &str,
        body: &str,
        labels: &[&str],
    ) -> Result<u64, GitHubError> {
        let url = format!("{}/repos/{}/issues", self.api_base, self.repo);
        let payload = serde_json::json!({
            "title": title,
            "body": body,
            "labels": labels,
        });
        let resp = self
            .http
            .post(&url)
            .header("Authorization", format!("Bearer {}", self.token))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "rouse-relay")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .json(&payload)
            .send()
            .await
            .map_err(|e| GitHubError::Http(e.to_string()))?;
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        if !status.is_success() {
            return Err(GitHubError::Api(status.as_u16(), text));
        }
        let parsed: Value =
            serde_json::from_str(&text).map_err(|e| GitHubError::Http(e.to_string()))?;
        parsed
            .get("number")
            .and_then(|n| n.as_u64())
            .ok_or_else(|| GitHubError::Api(status.as_u16(), "missing issue number".to_string()))
    }

    async fn comment_issue(&self, number: u64, body: &str) -> Result<(), GitHubError> {
        let url = format!(
            "{}/repos/{}/issues/{}/comments",
            self.api_base, self.repo, number
        );
        let payload = serde_json::json!({ "body": body });
        let resp = self
            .http
            .post(&url)
            .header("Authorization", format!("Bearer {}", self.token))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "rouse-relay")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .json(&payload)
            .send()
            .await
            .map_err(|e| GitHubError::Http(e.to_string()))?;
        let status = resp.status();
        if !status.is_success() {
            let text = resp.text().await.unwrap_or_default();
            return Err(GitHubError::Api(status.as_u16(), text));
        }
        Ok(())
    }

    async fn find_open_issue(&self, fingerprint: &str) -> Result<Option<u64>, GitHubError> {
        let marker = fingerprint_marker(fingerprint);
        let query = format!(
            "repo:{} is:issue is:open label:{CRASH_LABEL} \"crash-fingerprint: {fingerprint}\" in:body",
            self.repo
        );
        let resp = self
            .http
            .get(format!("{}/search/issues", self.api_base))
            .query(&[("q", query.as_str()), ("sort", "created"), ("order", "asc")])
            .header("Authorization", format!("Bearer {}", self.token))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "rouse-relay")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .timeout(self.search_timeout)
            .send()
            .await
            .map_err(|e| GitHubError::Http(e.to_string()))?;
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        if !status.is_success() {
            return Err(GitHubError::Api(status.as_u16(), text));
        }
        let parsed: Value =
            serde_json::from_str(&text).map_err(|e| GitHubError::Http(e.to_string()))?;
        // Search matches the phrase loosely and also returns PRs; only an issue
        // carrying the exact marker and the crash label counts. The label is
        // re-checked here as well as in `q` (defence in depth).
        Ok(parsed
            .get("items")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .filter(|item| item.get("pull_request").is_none())
            .filter(|item| {
                item.get("labels")
                    .and_then(Value::as_array)
                    .is_some_and(|labels| {
                        labels
                            .iter()
                            .any(|l| l.get("name").and_then(Value::as_str) == Some(CRASH_LABEL))
                    })
            })
            .filter(|item| {
                item.get("body")
                    .and_then(Value::as_str)
                    .is_some_and(|body| body.contains(&marker))
            })
            .find_map(|item| item.get("number").and_then(Value::as_u64)))
    }
}

// ---------------------------------------------------------------------------
// CrashService — ties the pipeline together
// ---------------------------------------------------------------------------

/// Outcome of ingesting one crash report (returned for logging/tests).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CrashIngestOutcome {
    /// New GitHub issue opened.
    Filed(u64),
    /// Appended a comment to an existing issue.
    Appended(u64),
    /// Spike-capped duplicate (same fingerprint, over the per-window cap).
    DroppedDuplicate,
    /// Within the recurrence-comment interval: counted, not posted (#948).
    Throttled,
    /// Global new-issue cap reached this window.
    DroppedCapped,
    /// GitHub token not configured: sanitized + logged, nothing filed.
    NoSink,
    /// Report carried no usable stack trace.
    InvalidReport,
    /// GitHub API call failed (logged; the device is not told).
    FilingFailed,
}

/// Per-IP rate-limit defaults for `/crash`: ~10 accepted POSTs/min per source
/// IP, burst 20. A crash loop on one device is further bounded by the
/// spike-cap; this just stops raw flooding before any work is done.
fn default_ip_rate_config() -> RateLimitConfig {
    RateLimitConfig {
        max_tokens: 20,
        refill_interval: Duration::from_secs(6),
    }
}

/// Time source for [`CrashService`]; injectable so tests need no sleeps.
pub type Clock = Arc<dyn Fn() -> Instant + Send + Sync>;

/// Owns the crash pipeline: per-IP limiter, dedup/cap registry, and the
/// (optional) GitHub filer. Lives in [`crate::api::AppState`].
pub struct CrashService {
    filer: Option<Arc<dyn GitHubIssueFiler>>,
    ip_limiter: RateLimiter,
    dedup: CrashDedup,
    clock: Clock,
}

impl CrashService {
    pub fn new(
        filer: Option<Arc<dyn GitHubIssueFiler>>,
        ip_rate: RateLimitConfig,
        limits: CrashLimitsConfig,
    ) -> Self {
        Self {
            filer,
            ip_limiter: RateLimiter::new(ip_rate),
            dedup: CrashDedup::new(limits),
            clock: Arc::new(Instant::now),
        }
    }

    /// Replace the time source (tests).
    pub fn with_clock(mut self, clock: Clock) -> Self {
        self.clock = clock;
        self
    }

    /// A service with no GitHub sink and default limits — used by tests and as
    /// the production default when no token/repo is configured.
    pub fn disabled() -> Self {
        Self::new(None, default_ip_rate_config(), CrashLimitsConfig::default())
    }

    /// Convenience constructor mirroring the production wiring.
    pub fn with_filer(filer: Option<Arc<dyn GitHubIssueFiler>>) -> Self {
        Self::new(
            filer,
            default_ip_rate_config(),
            CrashLimitsConfig::default(),
        )
    }

    /// Per-IP admission check. `Ok(())` if allowed, `Err(retry_after_secs)` if
    /// rate-limited. Call before doing any parsing work.
    pub fn allow_ip(&self, ip: &str) -> Result<(), u64> {
        self.ip_limiter.try_acquire(ip)
    }

    /// Whether GitHub filing is configured.
    pub fn has_sink(&self) -> bool {
        self.filer.is_some()
    }

    pub fn dedup(&self) -> &CrashDedup {
        &self.dedup
    }

    /// Evict expired per-IP limiter buckets and idle fingerprint entries so the
    /// in-memory maps can't grow without bound. Called from the shared
    /// rate-limit sweep loop.
    pub fn sweep_expired(&self) {
        self.ip_limiter.sweep_expired();
        self.dedup.sweep_expired();
    }

    /// Sanitize → dedup/cap → file. Returns the outcome for logging.
    pub async fn process(&self, raw: &Value) -> CrashIngestOutcome {
        let report = match build_sanitized_report(raw) {
            Some(r) => r,
            None => return CrashIngestOutcome::InvalidReport,
        };

        match self.dedup.decide_at(&report.fingerprint, (self.clock)()) {
            CrashDecision::DropSpikeCapped => {
                info!(fingerprint = %report.fingerprint, "crash report spike-capped");
                CrashIngestOutcome::DroppedDuplicate
            }
            CrashDecision::DropGlobalCapped => {
                warn!(fingerprint = %report.fingerprint, "crash global new-issue cap reached");
                CrashIngestOutcome::DroppedCapped
            }
            // Search only here, behind both caps: that bounds searches to
            // `global_max_new_issues` per window however `/crash` is flooded.
            CrashDecision::CreateIssue => match self.find_open_issue(&report).await {
                Some(number) => {
                    self.dedup.record_issue_number(&report.fingerprint, number);
                    self.append(&report, number, 0).await
                }
                None => self.create(&report).await,
            },
            CrashDecision::Throttled => {
                // Logged with or without a GitHub sink, so repeats stay
                // visible in no-sink mode too.
                info!(
                    fingerprint = %report.fingerprint,
                    sink = self.has_sink(),
                    "crash recurrence throttled"
                );
                CrashIngestOutcome::Throttled
            }
            CrashDecision::AppendToIssue { issue, suppressed } => {
                self.append(&report, issue, suppressed).await
            }
        }
    }

    /// On an in-memory miss, look for an open issue already filed for this
    /// fingerprint (before a restart, or after its entry was swept). Any
    /// search failure falls back to opening a new issue. A just-filed issue may
    /// not be indexed yet; the in-memory map covers that window.
    ///
    /// Concurrent same-fingerprint reports don't race here while
    /// `recurrence_comment_interval > 0`: the first `CreateIssue` marks the
    /// post inside `decide_at`'s critical section, before this search runs, so
    /// the others get `Throttled` (#948). With the interval at zero, up to the
    /// spike cap may still search and create in parallel; the caps bound it.
    async fn find_open_issue(&self, report: &SanitizedReport) -> Option<u64> {
        let filer = self.filer.as_ref()?;
        match filer.find_open_issue(&report.fingerprint).await {
            Ok(found) => found,
            Err(e) => {
                warn!(fingerprint = %report.fingerprint, error = %e, "crash issue search failed; opening a new issue");
                None
            }
        }
    }

    async fn create(&self, report: &SanitizedReport) -> CrashIngestOutcome {
        let Some(filer) = &self.filer else {
            info!(
                fingerprint = %report.fingerprint,
                title = %report.title,
                "crash report sanitized but GitHub filing not configured (no-op)"
            );
            return CrashIngestOutcome::NoSink;
        };
        match filer
            .create_issue(&report.title, &report.body, &[CRASH_LABEL])
            .await
        {
            Ok(number) => {
                self.dedup.record_issue_number(&report.fingerprint, number);
                info!(fingerprint = %report.fingerprint, issue = number, "filed crash issue");
                CrashIngestOutcome::Filed(number)
            }
            Err(e) => {
                warn!(fingerprint = %report.fingerprint, error = %e, "failed to file crash issue");
                // Count the failed report itself, as a failed append does.
                self.dedup.post_failed(&report.fingerprint, 1);
                CrashIngestOutcome::FilingFailed
            }
        }
    }

    async fn append(
        &self,
        report: &SanitizedReport,
        number: u64,
        suppressed: u32,
    ) -> CrashIngestOutcome {
        let Some(filer) = &self.filer else {
            return CrashIngestOutcome::NoSink;
        };
        let folded = match suppressed {
            0 => String::new(),
            1 => " 1 more report of it arrived since the last comment and was not posted separately.".to_string(),
            n => format!(" {n} more reports of it arrived since the last comment and were not posted separately."),
        };
        let comment = format!(
            "Recurrence of this crash.{folded}\n\n```\n{}\n```\n",
            report.body
        );
        match filer.comment_issue(number, &comment).await {
            Ok(()) => {
                info!(fingerprint = %report.fingerprint, issue = number, "appended crash recurrence");
                CrashIngestOutcome::Appended(number)
            }
            Err(e) => {
                warn!(fingerprint = %report.fingerprint, error = %e, "failed to append crash recurrence");
                // Fold this report and the ones it carried into the next try.
                self.dedup
                    .post_failed(&report.fingerprint, suppressed.saturating_add(1));
                CrashIngestOutcome::FilingFailed
            }
        }
    }
}

/// Build the production GitHub filer from config, or `None` when filing is not
/// configured (no `crash_repo` or the token env var is unset/empty). When
/// `None`, the endpoint still sanitizes + dedups + logs and returns 202.
pub fn build_filer_from_config(
    cfg: &crate::config::GitHubConfig,
) -> Option<Arc<dyn GitHubIssueFiler>> {
    if cfg.crash_repo.is_empty() {
        info!("[github] crash_repo not configured; /crash will sanitize+log only");
        return None;
    }
    match cfg.resolve_token() {
        Some(token) => {
            info!(repo = %cfg.crash_repo, "[github] crash issue filing enabled");
            Some(Arc::new(RealGitHubIssueFiler::new(
                cfg.api_base_url.clone(),
                cfg.crash_repo.clone(),
                token,
            )))
        }
        None => {
            warn!(
                env = %cfg.token_env,
                repo = %cfg.crash_repo,
                "[github] crash_repo set but token env var unset; /crash will sanitize+log only"
            );
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE_STACK: &str = "java.lang.IllegalStateException: widget 42 not ready\n\tat com.rousecontext.app.Foo.bar(Foo.kt:42)\n\tat com.rousecontext.app.Baz.qux(Baz.kt:13)";

    #[test]
    fn sanitize_redacts_email_ip_path_token() {
        let input =
            "user alice@example.com from 192.168.1.7 at /storage/emulated/0/Android/data/secret \
             token ABCDEFGHIJKLMNOPQRSTUVWXYZ012345678";
        let out = sanitize_text(input);
        assert!(out.contains("[redacted-email]"), "{out}");
        assert!(out.contains("[redacted-ip]"), "{out}");
        assert!(out.contains("/storage/emulated/0/[redacted-path]"), "{out}");
        assert!(out.contains("[redacted-token]"), "{out}");
        assert!(!out.contains("alice@example.com"));
        assert!(!out.contains("192.168.1.7"));
        assert!(!out.contains("secret"));
    }

    #[test]
    fn sanitize_keeps_normal_stack_frames() {
        let out = sanitize_text(SAMPLE_STACK);
        assert!(out.contains("com.rousecontext.app.Foo.bar"));
        assert!(out.contains("IllegalStateException"));
    }

    /// The R8 mapping id of a real release build (`# pg_map_id:` in its
    /// `mapping.txt`): 64 lowercase hex digits, a SHA-256 of the mapping.
    const MAP_ID: &str = "fda67da19d8879d5b82acb8b75953c641498349a4e5ac3107020e3f1efcef519";

    /// A trace in the shape a minified release build actually ships (#755):
    /// R8 class/method names, and every frame's `SourceFile` rewritten to
    /// `r8-map-id-<MAP_ID>`. Framework frames keep their real file names.
    fn r8_stack() -> String {
        format!(
            "ha.c5: Failed to connect: Job was cancelled\n\
             \tat ha.b5.d(r8-map-id-{MAP_ID}:315)\n\
             \tat vg.j1.r0(r8-map-id-{MAP_ID}:49)\n\
             \tat android.os.Handler.handleCallback(Handler.java:1095)\n\
             Caused by: vg.d1: Job was cancelled; job=r1{{Cancelling}}@ae199b1"
        )
    }

    #[test]
    fn sanitize_keeps_r8_map_id_in_frame_file_slot() {
        let out = sanitize_text(&r8_stack());
        assert!(
            out.contains(&format!("\tat ha.b5.d(r8-map-id-{MAP_ID}:315)")),
            "{out}"
        );
        assert!(
            out.contains(&format!("\tat vg.j1.r0(r8-map-id-{MAP_ID}:49)")),
            "{out}"
        );
        assert!(out.contains("(Handler.java:1095)"), "{out}");
        assert!(!out.contains("[redacted-token]"), "{out}");
    }

    #[test]
    fn sanitize_redacts_other_long_token_in_frame_file_slot() {
        let token = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        let out = sanitize_text(&format!("E: x\n\tat a.b.c({token}:12)"));
        assert!(out.contains("\tat a.b.c([redacted-token]:12)"), "{out}");
        assert!(!out.contains(token), "{out}");
    }

    #[test]
    fn sanitize_redacts_r8_map_id_outside_frame_file_slot() {
        let id = format!("r8-map-id-{MAP_ID}");
        let cases = [
            // In the exception message (the header line).
            format!("java.lang.IllegalStateException: bad {id}\n\tat a.b.c(Foo.kt:1)"),
            // In a `Caused by:` message.
            format!("E: x\n\tat a.b.c(Foo.kt:1)\nCaused by: E: ({id}:3)"),
            // On a frame line, but in the method position, not the file slot.
            format!("E: x\n\tat a.{id}.c(Foo.kt:1)"),
            // A frame-shaped string not at the start of a line.
            format!("E: see at a.b.c({id}:3)"),
        ];
        for input in cases {
            let out = sanitize_text(&input);
            assert!(!out.contains(MAP_ID), "{input:?} -> {out}");
            assert!(out.contains("[redacted-token]"), "{input:?} -> {out}");
        }
    }

    #[test]
    fn sanitize_redacts_r8_map_id_look_alikes_in_frame_file_slot() {
        let look_alikes = [
            // Trailing suffix after the hex.
            format!("r8-map-id-{MAP_ID}-x"),
            format!("r8-map-id-{MAP_ID}0"),
            // Non-hex / uppercase hex.
            format!("r8-map-id-{}", "g".repeat(64)),
            format!("r8-map-id-{}", MAP_ID.to_uppercase()),
            // Too short.
            format!("r8-map-id-{}", &MAP_ID[..40]),
            // Wrong prefix.
            format!("r9-map-id-{MAP_ID}"),
            format!("xr8-map-id-{MAP_ID}"),
        ];
        for file in look_alikes {
            let out = sanitize_text(&format!("E: x\n\tat a.b.c({file}:7)"));
            assert!(
                out.contains("\tat a.b.c([redacted-token]:7)"),
                "{file} -> {out}"
            );
        }
        // A frame missing its `:line` is not the shape R8 emits either.
        let out = sanitize_text(&format!("E: x\n\tat a.b.c(r8-map-id-{MAP_ID})"));
        assert!(!out.contains(MAP_ID), "{out}");
    }

    #[test]
    fn sanitize_neutralizes_github_mentions_and_refs() {
        let out = sanitize_text("crash near @evil and ref #1337 in 1.0.3");
        // @mention notification spam and #issue cross-ref spam are defanged
        // with a zero-width space; the visible text is unchanged.
        assert!(!out.contains("@evil"), "{out}");
        assert!(out.contains("@\u{200B}evil"), "{out}");
        assert!(!out.contains("#1337"), "{out}");
        assert!(out.contains("#\u{200B}1337"), "{out}");
    }

    #[test]
    fn fingerprint_is_stable_across_messages_and_line_numbers() {
        let a =
            "java.lang.IllegalStateException: widget 42 not ready\n\tat com.x.Foo.bar(Foo.kt:42)";
        let b =
            "java.lang.IllegalStateException: widget 99 not ready\n\tat com.x.Foo.bar(Foo.kt:77)";
        assert_eq!(fingerprint(a), fingerprint(b));
    }

    #[test]
    fn fingerprint_differs_for_different_crashes() {
        let a = "java.lang.IllegalStateException: x\n\tat com.x.Foo.bar(Foo.kt:42)";
        let b = "java.lang.NullPointerException: y\n\tat com.x.Other.baz(Other.kt:1)";
        assert_ne!(fingerprint(a), fingerprint(b));
    }

    #[test]
    fn build_sanitized_report_requires_stack_trace() {
        let raw = serde_json::json!({ "APP_VERSION_NAME": "1.0.3" });
        assert!(build_sanitized_report(&raw).is_none());
    }

    #[test]
    fn build_sanitized_report_drops_identifying_fields() {
        let raw = serde_json::json!({
            "STACK_TRACE": SAMPLE_STACK,
            "APP_VERSION_NAME": "1.0.3",
            "ANDROID_VERSION": "14",
            "INSTALLATION_ID": "11111111-2222-3333-4444-555555555555",
            "USER_EMAIL": "alice@example.com",
            "LOGCAT": "private logs here",
        });
        let report = build_sanitized_report(&raw).unwrap();
        assert!(report.body.contains("1.0.3"));
        assert!(report.body.contains("Android version"));
        assert!(!report.body.contains("11111111-2222"));
        assert!(!report.body.contains("alice@example.com"));
        assert!(!report.body.contains("private logs here"));
        assert!(report.title.starts_with("[crash] IllegalStateException ("));
    }

    /// Limits with the #948 recurrence throttle off, for tests of the other caps.
    fn no_throttle() -> CrashLimitsConfig {
        CrashLimitsConfig {
            recurrence_comment_interval: Duration::ZERO,
            ..CrashLimitsConfig::default()
        }
    }

    fn append(issue: u64) -> CrashDecision {
        CrashDecision::AppendToIssue {
            issue,
            suppressed: 0,
        }
    }

    #[test]
    fn dedup_first_creates_then_appends() {
        let dedup = CrashDedup::new(no_throttle());
        let now = Instant::now();
        assert_eq!(dedup.decide_at("fp1", now), CrashDecision::CreateIssue);
        // Before the issue number is recorded, a second report still wants the
        // issue created (idempotent create intent) — but once recorded it
        // appends.
        dedup.record_issue_number("fp1", 7);
        assert_eq!(dedup.decide_at("fp1", now), append(7));
    }

    #[test]
    fn dedup_spike_caps_per_fingerprint() {
        let cfg = CrashLimitsConfig {
            per_fingerprint_max_reports: 3,
            ..no_throttle()
        };
        let dedup = CrashDedup::new(cfg);
        let now = Instant::now();
        assert_eq!(dedup.decide_at("fp", now), CrashDecision::CreateIssue);
        dedup.record_issue_number("fp", 1);
        assert_eq!(dedup.decide_at("fp", now), append(1));
        assert_eq!(dedup.decide_at("fp", now), append(1));
        // 4th report in the window is spike-capped.
        assert_eq!(dedup.decide_at("fp", now), CrashDecision::DropSpikeCapped);
    }

    #[test]
    fn dedup_resets_after_window() {
        let cfg = CrashLimitsConfig {
            per_fingerprint_max_reports: 1,
            per_fingerprint_window: Duration::from_secs(60),
            ..no_throttle()
        };
        let dedup = CrashDedup::new(cfg);
        let now = Instant::now();
        assert_eq!(dedup.decide_at("fp", now), CrashDecision::CreateIssue);
        dedup.record_issue_number("fp", 5);
        assert_eq!(dedup.decide_at("fp", now), CrashDecision::DropSpikeCapped);
        // After the window, counting resets; the known issue number is kept so
        // it appends rather than opening a duplicate.
        let later = now + Duration::from_secs(61);
        assert_eq!(
            dedup.decide_at("fp", later),
            CrashDecision::AppendToIssue {
                issue: 5,
                suppressed: 1
            }
        );
    }

    #[test]
    fn dedup_global_cap_blocks_new_issues_across_fingerprints() {
        let cfg = CrashLimitsConfig {
            global_max_new_issues: 2,
            per_fingerprint_max_reports: 10,
            ..CrashLimitsConfig::default()
        };
        let dedup = CrashDedup::new(cfg);
        let now = Instant::now();
        assert_eq!(dedup.decide_at("a", now), CrashDecision::CreateIssue);
        assert_eq!(dedup.decide_at("b", now), CrashDecision::CreateIssue);
        // Third distinct fingerprint can't open a new issue this window.
        assert_eq!(dedup.decide_at("c", now), CrashDecision::DropGlobalCapped);
    }

    #[test]
    fn dedup_sweep_evicts_idle_fingerprints() {
        let cfg = CrashLimitsConfig {
            per_fingerprint_window: Duration::from_secs(60),
            ..CrashLimitsConfig::default()
        };
        let dedup = CrashDedup::new(cfg);
        let now = Instant::now();
        dedup.decide_at("fp", now);
        assert_eq!(dedup.tracked_fingerprints(), 1);
        dedup.sweep_expired_at(now + Duration::from_secs(59));
        assert_eq!(dedup.tracked_fingerprints(), 1);
        dedup.sweep_expired_at(now + Duration::from_secs(121));
        assert_eq!(dedup.tracked_fingerprints(), 0);
    }

    fn throttle_cfg() -> CrashLimitsConfig {
        CrashLimitsConfig {
            recurrence_comment_interval: Duration::from_secs(600),
            ..CrashLimitsConfig::default()
        }
    }

    #[test]
    fn dedup_throttles_recurrence_burst_and_folds_count() {
        let dedup = CrashDedup::new(throttle_cfg());
        let t0 = Instant::now();
        dedup.decide_at("fp", t0);
        dedup.record_issue_number("fp", 7);
        let later = t0 + Duration::from_secs(601);
        assert_eq!(
            dedup.decide_at("fp", later),
            CrashDecision::AppendToIssue {
                issue: 7,
                suppressed: 0
            }
        );
        for ms in 1..=4 {
            assert_eq!(
                dedup.decide_at("fp", later + Duration::from_millis(ms * 300)),
                CrashDecision::Throttled
            );
        }
        assert_eq!(
            dedup.decide_at("fp", later + Duration::from_secs(599)),
            CrashDecision::Throttled
        );
        assert_eq!(
            dedup.decide_at("fp", later + Duration::from_secs(600)),
            CrashDecision::AppendToIssue {
                issue: 7,
                suppressed: 5
            }
        );
    }

    /// The #948 bursts arrived after the fingerprint had been swept, so every
    /// report was an in-memory miss. While the first report's search/create is
    /// in flight, the rest must be throttled, not each search and append.
    #[test]
    fn dedup_throttles_reports_while_first_create_in_flight() {
        let dedup = CrashDedup::new(throttle_cfg());
        let t0 = Instant::now();
        assert_eq!(dedup.decide_at("fp", t0), CrashDecision::CreateIssue);
        for _ in 0..4 {
            assert_eq!(dedup.decide_at("fp", t0), CrashDecision::Throttled);
        }
        dedup.record_issue_number("fp", 9);
        assert_eq!(
            dedup.decide_at("fp", t0 + Duration::from_secs(600)),
            CrashDecision::AppendToIssue {
                issue: 9,
                suppressed: 4
            }
        );
    }

    #[test]
    fn dedup_throttled_reports_do_not_use_spike_cap() {
        let cfg = CrashLimitsConfig {
            per_fingerprint_max_reports: 2,
            ..throttle_cfg()
        };
        let dedup = CrashDedup::new(cfg);
        let t0 = Instant::now();
        assert_eq!(dedup.decide_at("fp", t0), CrashDecision::CreateIssue);
        dedup.record_issue_number("fp", 3);
        for _ in 0..10 {
            assert_eq!(dedup.decide_at("fp", t0), CrashDecision::Throttled);
        }
        assert_eq!(
            dedup.decide_at("fp", t0 + Duration::from_secs(600)),
            CrashDecision::AppendToIssue {
                issue: 3,
                suppressed: 10
            }
        );
    }

    #[test]
    fn dedup_failed_post_lifts_throttle_and_restores_count() {
        let dedup = CrashDedup::new(throttle_cfg());
        let t0 = Instant::now();
        dedup.decide_at("fp", t0);
        dedup.record_issue_number("fp", 7);
        dedup.decide_at("fp", t0 + Duration::from_secs(1));
        let t1 = t0 + Duration::from_secs(600);
        assert_eq!(
            dedup.decide_at("fp", t1),
            CrashDecision::AppendToIssue {
                issue: 7,
                suppressed: 1
            }
        );
        // That comment failed: its folded count plus itself go back.
        dedup.post_failed("fp", 2);
        assert_eq!(
            dedup.decide_at("fp", t1 + Duration::from_secs(1)),
            CrashDecision::AppendToIssue {
                issue: 7,
                suppressed: 2
            }
        );
    }

    /// `/crash` is unauthenticated: distinct fingerprints must not grow the
    /// map past its cap. The least recently seen entry goes first.
    #[test]
    fn dedup_caps_tracked_fingerprints() {
        let cfg = CrashLimitsConfig {
            max_tracked_fingerprints: 3,
            global_max_new_issues: 100,
            ..throttle_cfg()
        };
        let dedup = CrashDedup::new(cfg);
        let t0 = Instant::now();
        dedup.decide_at("keep", t0);
        dedup.record_issue_number("keep", 1);
        for i in 0..10u64 {
            let t = t0 + Duration::from_secs(i + 1);
            dedup.decide_at(&format!("flood{i}"), t);
            // Keep "keep" the most recently seen.
            dedup.decide_at("keep", t);
            assert!(dedup.tracked_fingerprints() <= 3);
        }
        assert_eq!(dedup.tracked_fingerprints(), 3);
        // "keep" survived with its issue number and throttle state.
        assert_eq!(
            dedup.decide_at("keep", t0 + Duration::from_secs(1000)),
            CrashDecision::AppendToIssue {
                issue: 1,
                suppressed: 10
            }
        );
    }

    // --- CrashService orchestration via a fake filer ---

    struct FakeFiler {
        creates: Mutex<Vec<(String, String)>>,
        comments: Mutex<Vec<(u64, String)>>,
        next_number: Mutex<u64>,
        fail: bool,
        /// What `find_open_issue` returns; `Err` simulates a search failure.
        search_result: Result<Option<u64>, ()>,
        searches: Mutex<Vec<String>>,
        /// Per-call latency, to hold a GitHub call in flight.
        delay: Duration,
    }

    impl FakeFiler {
        fn new() -> Self {
            Self {
                delay: Duration::ZERO,
                creates: Mutex::new(Vec::new()),
                comments: Mutex::new(Vec::new()),
                next_number: Mutex::new(100),
                fail: false,
                search_result: Ok(None),
                searches: Mutex::new(Vec::new()),
            }
        }
        fn with_search_result(search_result: Result<Option<u64>, ()>) -> Self {
            Self {
                search_result,
                ..Self::new()
            }
        }
        fn failing() -> Self {
            Self {
                fail: true,
                ..Self::new()
            }
        }
    }

    #[async_trait]
    impl GitHubIssueFiler for FakeFiler {
        async fn create_issue(
            &self,
            title: &str,
            body: &str,
            _labels: &[&str],
        ) -> Result<u64, GitHubError> {
            tokio::time::sleep(self.delay).await;
            if self.fail {
                return Err(GitHubError::Http("boom".into()));
            }
            self.creates
                .lock()
                .unwrap()
                .push((title.to_string(), body.to_string()));
            let mut n = self.next_number.lock().unwrap();
            let number = *n;
            *n += 1;
            Ok(number)
        }
        async fn comment_issue(&self, number: u64, body: &str) -> Result<(), GitHubError> {
            tokio::time::sleep(self.delay).await;
            if self.fail {
                return Err(GitHubError::Http("boom".into()));
            }
            self.comments
                .lock()
                .unwrap()
                .push((number, body.to_string()));
            Ok(())
        }
        async fn find_open_issue(&self, fingerprint: &str) -> Result<Option<u64>, GitHubError> {
            self.searches.lock().unwrap().push(fingerprint.to_string());
            tokio::time::sleep(self.delay).await;
            self.search_result
                .map_err(|()| GitHubError::Api(403, "rate limited".into()))
        }
    }

    fn sample_report() -> Value {
        serde_json::json!({
            "STACK_TRACE": SAMPLE_STACK,
            "APP_VERSION_NAME": "1.0.3",
        })
    }

    #[tokio::test]
    async fn process_files_then_appends_same_fingerprint() {
        let filer = Arc::new(FakeFiler::new());
        let (now, clock) = manual_clock();
        let svc = CrashService::with_filer(Some(filer.clone())).with_clock(clock);
        let first = svc.process(&sample_report()).await;
        assert!(matches!(first, CrashIngestOutcome::Filed(_)));
        advance(&now, Duration::from_secs(600));
        let second = svc.process(&sample_report()).await;
        assert!(matches!(second, CrashIngestOutcome::Appended(_)));
        assert_eq!(filer.creates.lock().unwrap().len(), 1);
        assert_eq!(filer.comments.lock().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn process_no_sink_when_filer_absent() {
        let svc = CrashService::disabled();
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::NoSink
        );
    }

    #[tokio::test]
    async fn process_invalid_report_without_stack() {
        let svc = CrashService::disabled();
        let raw = serde_json::json!({ "APP_VERSION_NAME": "1.0.3" });
        assert_eq!(svc.process(&raw).await, CrashIngestOutcome::InvalidReport);
    }

    #[tokio::test]
    async fn process_filing_failure_is_reported_not_panicked() {
        let svc = CrashService::with_filer(Some(Arc::new(FakeFiler::failing())));
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::FilingFailed
        );
    }

    #[tokio::test]
    async fn process_appends_to_open_issue_found_by_search() {
        let filer = Arc::new(FakeFiler::with_search_result(Ok(Some(42))));
        let svc = CrashService::with_filer(Some(filer.clone()));
        let fp = build_sanitized_report(&sample_report())
            .unwrap()
            .fingerprint;
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Appended(42)
        );
        assert_eq!(*filer.searches.lock().unwrap(), vec![fp]);
        assert!(filer.creates.lock().unwrap().is_empty());
        let comments = filer.comments.lock().unwrap();
        assert_eq!(comments.len(), 1);
        assert_eq!(comments[0].0, 42);
    }

    #[tokio::test]
    async fn process_creates_issue_when_search_finds_nothing() {
        let filer = Arc::new(FakeFiler::with_search_result(Ok(None)));
        let svc = CrashService::with_filer(Some(filer.clone()));
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Filed(100)
        );
        assert_eq!(filer.searches.lock().unwrap().len(), 1);
        assert_eq!(filer.creates.lock().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn process_creates_issue_when_search_fails() {
        let filer = Arc::new(FakeFiler::with_search_result(Err(())));
        let svc = CrashService::with_filer(Some(filer.clone()));
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Filed(100)
        );
        assert_eq!(filer.searches.lock().unwrap().len(), 1);
        assert_eq!(filer.creates.lock().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn process_caches_search_hit() {
        let filer = Arc::new(FakeFiler::with_search_result(Ok(Some(42))));
        let (now, clock) = manual_clock();
        let svc = CrashService::with_filer(Some(filer.clone())).with_clock(clock);
        svc.process(&sample_report()).await;
        advance(&now, Duration::from_secs(600));
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Appended(42)
        );
        assert_eq!(filer.searches.lock().unwrap().len(), 1);
        assert_eq!(filer.comments.lock().unwrap().len(), 2);
    }

    /// A manually advanced clock for `CrashService::with_clock`.
    fn manual_clock() -> (Arc<Mutex<Instant>>, Clock) {
        let now = Arc::new(Mutex::new(Instant::now()));
        let handle = now.clone();
        (now, Arc::new(move || *handle.lock().unwrap()))
    }

    fn advance(now: &Mutex<Instant>, by: Duration) {
        let mut t = now.lock().unwrap();
        *t += by;
    }

    /// #948: N reports in quick succession make one comment; the suppressed
    /// count shows up on the next comment after the window.
    #[tokio::test]
    async fn process_burst_posts_one_comment_and_folds_count_into_next() {
        let filer = Arc::new(FakeFiler::with_search_result(Ok(Some(728))));
        let (now, clock) = manual_clock();
        let svc = CrashService::with_filer(Some(filer.clone())).with_clock(clock);

        let mut outcomes = Vec::new();
        for _ in 0..5 {
            outcomes.push(svc.process(&sample_report()).await);
            advance(&now, Duration::from_millis(700));
        }
        assert_eq!(outcomes[0], CrashIngestOutcome::Appended(728));
        assert!(outcomes[1..]
            .iter()
            .all(|o| *o == CrashIngestOutcome::Throttled));
        {
            let comments = filer.comments.lock().unwrap();
            assert_eq!(comments.len(), 1);
            assert!(!comments[0].1.contains("more report"), "{}", comments[0].1);
        }
        assert_eq!(filer.searches.lock().unwrap().len(), 1);

        advance(&now, Duration::from_secs(10 * 60));
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Appended(728)
        );
        let comments = filer.comments.lock().unwrap();
        assert_eq!(comments.len(), 2);
        assert!(
            comments[1].1.contains("4 more reports"),
            "count missing: {}",
            comments[1].1
        );
    }

    /// A burst that opens the issue: the create counts as the post, so the
    /// rest of the burst is folded into the first recurrence comment.
    #[tokio::test]
    async fn process_burst_after_create_is_throttled() {
        let filer = Arc::new(FakeFiler::new());
        let (now, clock) = manual_clock();
        let svc = CrashService::with_filer(Some(filer.clone())).with_clock(clock);
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Filed(100)
        );
        for _ in 0..3 {
            assert_eq!(
                svc.process(&sample_report()).await,
                CrashIngestOutcome::Throttled
            );
        }
        assert!(filer.comments.lock().unwrap().is_empty());
        advance(&now, Duration::from_secs(10 * 60));
        assert_eq!(
            svc.process(&sample_report()).await,
            CrashIngestOutcome::Appended(100)
        );
        let comments = filer.comments.lock().unwrap();
        assert_eq!(comments.len(), 1);
        assert!(
            comments[0].1.contains("3 more reports"),
            "{}",
            comments[0].1
        );
    }

    /// Fire `n` `process()` calls at once (released together by a barrier)
    /// for one fingerprint and return their outcomes.
    async fn concurrent_burst(svc: Arc<CrashService>, n: usize) -> Vec<CrashIngestOutcome> {
        let barrier = Arc::new(tokio::sync::Barrier::new(n));
        let tasks: Vec<_> = (0..n)
            .map(|_| {
                let svc = svc.clone();
                let barrier = barrier.clone();
                tokio::spawn(async move {
                    barrier.wait().await;
                    svc.process(&sample_report()).await
                })
            })
            .collect();
        let mut outcomes = Vec::new();
        for t in tasks {
            outcomes.push(t.await.unwrap());
        }
        outcomes
    }

    fn slow_filer(search_result: Result<Option<u64>, ()>) -> FakeFiler {
        FakeFiler {
            delay: Duration::from_millis(200),
            ..FakeFiler::with_search_result(search_result)
        }
    }

    /// #948 under real concurrency: 8 simultaneous reports against a slow
    /// GitHub with an existing issue make 1 search and 1 comment. Fails if the
    /// throttle mark moves after the GitHub call.
    #[tokio::test(flavor = "multi_thread", worker_threads = 8)]
    async fn concurrent_burst_existing_issue_one_search_one_comment() {
        let filer = Arc::new(slow_filer(Ok(Some(728))));
        let svc = Arc::new(CrashService::with_filer(Some(filer.clone())));
        let outcomes = concurrent_burst(svc, 8).await;
        assert_eq!(filer.searches.lock().unwrap().len(), 1, "{outcomes:?}");
        assert_eq!(filer.comments.lock().unwrap().len(), 1, "{outcomes:?}");
        assert!(filer.creates.lock().unwrap().is_empty());
        let appended = outcomes
            .iter()
            .filter(|o| **o == CrashIngestOutcome::Appended(728))
            .count();
        let throttled = outcomes
            .iter()
            .filter(|o| **o == CrashIngestOutcome::Throttled)
            .count();
        assert_eq!((appended, throttled), (1, 7), "{outcomes:?}");
    }

    /// Same burst with no existing issue: exactly 1 issue created.
    #[tokio::test(flavor = "multi_thread", worker_threads = 8)]
    async fn concurrent_burst_new_issue_creates_exactly_one() {
        let filer = Arc::new(slow_filer(Ok(None)));
        let svc = Arc::new(CrashService::with_filer(Some(filer.clone())));
        let outcomes = concurrent_burst(svc, 8).await;
        assert_eq!(filer.searches.lock().unwrap().len(), 1, "{outcomes:?}");
        assert_eq!(filer.creates.lock().unwrap().len(), 1, "{outcomes:?}");
        assert!(filer.comments.lock().unwrap().is_empty(), "{outcomes:?}");
        let throttled = outcomes
            .iter()
            .filter(|o| **o == CrashIngestOutcome::Throttled)
            .count();
        assert_eq!(throttled, 7, "{outcomes:?}");
    }

    // --- RealGitHubIssueFiler::find_open_issue against a mock search API ---

    /// Spawn a mock `GET /search/issues` that records the `q` it receives and
    /// answers with `status` + `response`. Returns (base URL, recorded queries).
    async fn spawn_mock_search(
        status: u16,
        response: Value,
    ) -> (String, Arc<Mutex<Vec<HashMap<String, String>>>>) {
        spawn_mock_search_delayed(status, response, Duration::ZERO).await
    }

    /// Like [`spawn_mock_search`], but the handler waits `delay` before answering.
    async fn spawn_mock_search_delayed(
        status: u16,
        response: Value,
        delay: Duration,
    ) -> (String, Arc<Mutex<Vec<HashMap<String, String>>>>) {
        use axum::extract::Query;
        use axum::http::StatusCode;
        use axum::routing::get;
        let seen: Arc<Mutex<Vec<HashMap<String, String>>>> = Arc::default();
        let seen_handler = seen.clone();
        let app = axum::Router::new().route(
            "/search/issues",
            get(move |Query(params): Query<HashMap<String, String>>| {
                let seen = seen_handler.clone();
                let response = response.clone();
                async move {
                    seen.lock().unwrap().push(params);
                    tokio::time::sleep(delay).await;
                    (StatusCode::from_u16(status).unwrap(), axum::Json(response))
                }
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        (format!("http://{addr}"), seen)
    }

    fn marker_body(fp: &str) -> String {
        format!("trace\n\n<!-- crash-fingerprint: {fp} -->\n")
    }

    #[tokio::test]
    async fn real_filer_search_queries_open_issues_by_marker() {
        let fp = "8a3389db6af0de39";
        let (base, seen) = spawn_mock_search(
            200,
            serde_json::json!({
                "total_count": 3,
                "items": [
                    // A PR quoting the marker is not a crash issue.
                    { "number": 7, "body": marker_body(fp), "pull_request": {},
                      "labels": [{ "name": "crash" }] },
                    // Phrase search is fuzzy; require the exact marker.
                    { "number": 8, "body": marker_body("8a3389db6af0de3"),
                      "labels": [{ "name": "crash" }] },
                    // Anyone can open an issue quoting the exact marker; without
                    // the `crash` label it must not capture the dedup.
                    { "number": 9, "body": marker_body(fp),
                      "labels": [{ "name": "bug" }] },
                    { "number": 10, "body": marker_body(fp) },
                    { "number": 904, "body": marker_body(fp),
                      "labels": [{ "name": "bug" }, { "name": "crash" }] },
                ],
            }),
        )
        .await;
        let filer = RealGitHubIssueFiler::new(base, "Owner/repo".into(), "t".into());
        assert_eq!(filer.find_open_issue(fp).await.unwrap(), Some(904));
        let seen = seen.lock().unwrap();
        assert_eq!(seen.len(), 1);
        assert_eq!(
            seen[0].get("q").map(String::as_str),
            Some(
                "repo:Owner/repo is:issue is:open label:crash \"crash-fingerprint: 8a3389db6af0de39\" in:body"
            )
        );
        assert_eq!(seen[0].get("sort").map(String::as_str), Some("created"));
        assert_eq!(seen[0].get("order").map(String::as_str), Some("asc"));
    }

    #[tokio::test]
    async fn real_filer_search_returns_none_without_match() {
        let (base, _) =
            spawn_mock_search(200, serde_json::json!({ "total_count": 0, "items": [] })).await;
        let filer = RealGitHubIssueFiler::new(base, "Owner/repo".into(), "t".into());
        assert_eq!(filer.find_open_issue("abcd").await.unwrap(), None);
    }

    #[tokio::test]
    async fn real_filer_search_error_status_is_err() {
        let (base, _) = spawn_mock_search(
            403,
            serde_json::json!({ "message": "API rate limit exceeded" }),
        )
        .await;
        let filer = RealGitHubIssueFiler::new(base, "Owner/repo".into(), "t".into());
        assert!(matches!(
            filer.find_open_issue("abcd").await,
            Err(GitHubError::Api(403, _))
        ));
    }

    #[tokio::test]
    async fn real_filer_search_times_out() {
        let (base, seen) = spawn_mock_search_delayed(
            200,
            serde_json::json!({
                "total_count": 1,
                "items": [{ "number": 904, "body": marker_body("abcd"),
                            "labels": [{ "name": "crash" }] }],
            }),
            Duration::from_secs(3),
        )
        .await;
        let filer = RealGitHubIssueFiler::new(base, "Owner/repo".into(), "t".into())
            .with_search_timeout(Duration::from_millis(200));
        let started = Instant::now();
        let result = filer.find_open_issue("abcd").await;
        assert!(
            matches!(result, Err(GitHubError::Http(_))),
            "slow search must time out, got {result:?}"
        );
        assert!(started.elapsed() < Duration::from_secs(2));
        assert_eq!(seen.lock().unwrap().len(), 1);
    }

    /// A report whose fingerprint is unique per `i`.
    fn distinct_report(i: u32) -> Value {
        serde_json::json!({
            "STACK_TRACE": format!(
                "java.lang.Flood{i}Exception: x\n\tat com.rousecontext.app.Foo.bar(Foo.kt:1)"
            ),
            "APP_VERSION_NAME": "1.0.3",
        })
    }

    /// The search sits behind both caps, so an unauthenticated `/crash` flood
    /// can't drive GitHub searches past `global_max_new_issues` per window.
    #[tokio::test]
    async fn no_search_once_global_cap_reached() {
        let filer = Arc::new(FakeFiler::new());
        let svc = CrashService::new(
            Some(filer.clone()),
            default_ip_rate_config(),
            CrashLimitsConfig {
                global_max_new_issues: 3,
                ..CrashLimitsConfig::default()
            },
        );
        for i in 0..3 {
            assert!(matches!(
                svc.process(&distinct_report(i)).await,
                CrashIngestOutcome::Filed(_)
            ));
        }
        assert_eq!(filer.searches.lock().unwrap().len(), 3);
        for i in 3..10 {
            assert_eq!(
                svc.process(&distinct_report(i)).await,
                CrashIngestOutcome::DroppedCapped
            );
        }
        assert_eq!(filer.searches.lock().unwrap().len(), 3);
    }

    /// Same bound for the per-fingerprint spike cap. Creates fail here, so the
    /// fingerprint never gets an issue number and each report up to the cap is
    /// a fresh `CreateIssue` (and search); past the cap there must be none.
    #[tokio::test]
    async fn no_search_once_spike_cap_reached() {
        let filer = Arc::new(FakeFiler::failing());
        let svc = CrashService::new(
            Some(filer.clone()),
            default_ip_rate_config(),
            CrashLimitsConfig {
                per_fingerprint_max_reports: 3,
                ..CrashLimitsConfig::default()
            },
        );
        for _ in 0..3 {
            assert_eq!(
                svc.process(&sample_report()).await,
                CrashIngestOutcome::FilingFailed
            );
        }
        assert_eq!(filer.searches.lock().unwrap().len(), 3);
        for _ in 0..7 {
            assert_eq!(
                svc.process(&sample_report()).await,
                CrashIngestOutcome::DroppedDuplicate
            );
        }
        assert_eq!(filer.searches.lock().unwrap().len(), 3);
    }

    #[test]
    fn ip_rate_limit_rejects_after_burst() {
        let svc = CrashService::new(
            None,
            RateLimitConfig {
                max_tokens: 2,
                refill_interval: Duration::from_secs(10),
            },
            CrashLimitsConfig::default(),
        );
        assert!(svc.allow_ip("1.2.3.4").is_ok());
        assert!(svc.allow_ip("1.2.3.4").is_ok());
        assert!(svc.allow_ip("1.2.3.4").is_err());
        // A different IP has its own bucket.
        assert!(svc.allow_ip("5.6.7.8").is_ok());
    }
}
