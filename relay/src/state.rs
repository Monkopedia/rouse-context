//! In-memory relay state: active mux connections, streams, device cache, metrics.
//!
//! This is the shared state that the API handlers, SNI router, and mux
//! connection manager all need access to.

use dashmap::DashMap;
use lru::LruCache;
use std::collections::VecDeque;
use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::Instant;
use tokio::sync::broadcast;

use crate::firestore::UpdateTime;

/// Default cap on `valid_secrets_cache` entries. See
/// `ServerConfig::cache_capacity` for rationale.
pub const DEFAULT_CACHE_CAPACITY: usize = 10_000;

/// How many recent cache writes are remembered by subdomain (#818). A cold
/// lookup is only re-read for another device's writes if more than this many
/// land during its one Firestore read.
const RECENT_WRITES_CAPACITY: usize = 1024;

/// Cached secret sets for one device (see [`RelayState::set_secrets_cache`]).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CachedSecrets {
    /// Secrets that route to the device.
    pub valid: Vec<String>,
    /// Former secrets (`DeviceRecord::throttle_exempt_secrets`: stale plus
    /// retired); rejected, but not counted by the wrong-secret throttle.
    pub stale: Vec<String>,
}

/// Shared relay state, wrapped in Arc at the call site.
pub struct RelayState {
    /// When the relay started (for uptime calculation).
    pub started_at: Instant,
    /// Active mux connections keyed by subdomain.
    pub mux_connections: DashMap<String, MuxConnectionInfo>,
    /// Source of [`MuxConnectionInfo::session_id`].
    next_mux_session_id: AtomicU64,
    /// Broadcast channels for device-connect events, keyed by subdomain.
    /// Wake handlers subscribe to wait for a device to connect.
    pub connect_signals: DashMap<String, broadcast::Sender<()>>,
    /// Total streams opened since start (monotonically increasing).
    pub total_sessions_served: AtomicU64,
    /// Number of pending FCM wakeups (waiting for device to connect).
    pub pending_fcm_wakeups: AtomicU32,
    /// Optimistic per-device cache of `valid_secrets`. Populated by write
    /// endpoints (`/register`, `/rotate-secret`) so that the next SNI
    /// connection does not have to wait for Firestore eventual consistency
    /// to learn about freshly-pushed secrets. The passthrough path consults
    /// this cache before falling back to the Firestore record.
    ///
    /// Bounded with LRU eviction (see #109) so that a long-running relay
    /// doesn't accumulate one entry per device ever connected. Evicted
    /// entries are re-populated from Firestore on the next hit.
    ///
    /// Uses a `Mutex` rather than a concurrent map because `LruCache`
    /// requires `&mut self` even on reads (LRU bookkeeping). This is cold
    /// path code — one lookup per new TLS connection — so lock contention
    /// is negligible. Callers must never hold the lock across `.await`.
    valid_secrets_cache: Mutex<SecretsCache>,
}

/// The entries of `valid_secrets_cache` plus a record of write-endpoint
/// updates, kept under one lock so a seed can tell whether its own device was
/// written since its Firestore read began (#818).
struct SecretsCache {
    entries: LruCache<String, CachedSecrets>,
    /// Count of all writes so far.
    writes: u64,
    /// Subdomains of the last `RECENT_WRITES_CAPACITY` writes, oldest first,
    /// each with the Firestore update time it cached if known (#945); the
    /// back is write number `writes`.
    recent_writes: VecDeque<(String, Option<UpdateTime>)>,
}

impl SecretsCache {
    /// Record a write to `subdomain`'s entry in `recent_writes`.
    fn record_write(&mut self, subdomain: &str, written_at: Option<UpdateTime>) {
        self.writes += 1;
        if self.recent_writes.len() == RECENT_WRITES_CAPACITY {
            self.recent_writes.pop_front();
        }
        self.recent_writes
            .push_back((subdomain.to_string(), written_at));
    }

    /// The writes recorded since the count was `writes_before`, newest
    /// first, or `None` if more landed than `recent_writes` still holds.
    fn writes_since(
        &self,
        writes_before: u64,
    ) -> Option<impl Iterator<Item = &(String, Option<UpdateTime>)>> {
        let since = usize::try_from(self.writes - writes_before).unwrap_or(usize::MAX);
        (since <= self.recent_writes.len()).then(|| self.recent_writes.iter().rev().take(since))
    }
}

/// Info about an active mux connection for a device.
#[derive(Debug, Clone)]
pub struct MuxConnectionInfo {
    /// Identifies this registration, so a session's cleanup removes only its
    /// own entry and not one a reconnect has since put in its place (#809).
    pub session_id: u64,
    pub subdomain: String,
    pub active_streams: u32,
    pub connected_at: Instant,
}

impl RelayState {
    /// Build a new relay state with the default cache capacity
    /// (`DEFAULT_CACHE_CAPACITY`). Prefer `with_cache_capacity` when the
    /// production config value is available.
    pub fn new() -> Self {
        Self::with_cache_capacity(DEFAULT_CACHE_CAPACITY)
    }

    /// Build a new relay state with an explicit cache capacity. A capacity
    /// of zero falls back to `DEFAULT_CACHE_CAPACITY` so a misconfigured
    /// TOML can't accidentally disable the cache entirely.
    pub fn with_cache_capacity(cache_capacity: usize) -> Self {
        let cap = NonZeroUsize::new(cache_capacity)
            .unwrap_or_else(|| NonZeroUsize::new(DEFAULT_CACHE_CAPACITY).unwrap());
        Self {
            started_at: Instant::now(),
            mux_connections: DashMap::new(),
            next_mux_session_id: AtomicU64::new(0),
            connect_signals: DashMap::new(),
            total_sessions_served: AtomicU64::new(0),
            pending_fcm_wakeups: AtomicU32::new(0),
            valid_secrets_cache: Mutex::new(SecretsCache {
                entries: LruCache::new(cap),
                writes: 0,
                recent_writes: VecDeque::with_capacity(RECENT_WRITES_CAPACITY),
            }),
        }
    }

    /// Update the in-memory `valid_secrets` cache for a device. Called by
    /// write endpoints so that the passthrough path does not have to wait
    /// for Firestore eventual consistency after a rotate.
    ///
    /// An empty `secrets` list is cached as-is and means "no secret is
    /// valid" (#810): the passthrough path rejects every label without
    /// waking the device. It is NOT treated as a cache miss.
    ///
    /// Caches an empty stale set; use [`set_secrets_cache`](Self::set_secrets_cache)
    /// when the device has former secrets.
    pub fn set_valid_secrets_cache(&self, subdomain: &str, secrets: Vec<String>) {
        self.set_secrets_cache(subdomain, secrets, Vec::new());
    }

    /// Cache a device's `valid_secrets` together with its `stale_secrets`.
    /// Stale secrets are still rejected; the passthrough path only uses them
    /// to avoid counting a stale client toward the wrong-secret throttle
    /// (#811). Valid is checked first, so an overlap is treated as valid.
    pub fn set_secrets_cache(&self, subdomain: &str, valid: Vec<String>, stale: Vec<String>) {
        let mut cache = self
            .valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned");
        cache
            .entries
            .put(subdomain.to_string(), CachedSecrets { valid, stale });
        cache.record_write(subdomain, None);
    }

    /// [`set_secrets_cache`](Self::set_secrets_cache) for secrets a
    /// conditional Firestore write stored at `written_at`, so that of two
    /// writes for one device the cache keeps the later one's secrets, whatever
    /// order their callers get here in (#945).
    ///
    /// `writes_before` is [`secrets_cache_writes`](Self::secrets_cache_writes)
    /// taken before the Firestore read the write was based on. Any write to
    /// the device that Firestore stored after this one reached the cache
    /// after that, so it is among the writes recorded since. If one of them
    /// is later, the entry is left alone. If more writes landed than are
    /// remembered, so a later one cannot be ruled out, the entry is dropped:
    /// the next lookup reads Firestore.
    pub fn set_written_secrets_cache(
        &self,
        subdomain: &str,
        valid: Vec<String>,
        stale: Vec<String>,
        written_at: UpdateTime,
        writes_before: u64,
    ) {
        let mut cache = self
            .valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned");
        match cache.writes_since(writes_before).map(|mut writes| {
            writes.any(|(s, at)| s == subdomain && at.is_some_and(|at| at > written_at))
        }) {
            Some(false) => {
                cache
                    .entries
                    .put(subdomain.to_string(), CachedSecrets { valid, stale });
            }
            Some(true) => {}
            None => {
                cache.entries.pop(subdomain);
            }
        }
        cache.record_write(subdomain, Some(written_at));
    }

    /// Count of [`set_secrets_cache`](Self::set_secrets_cache) calls so far.
    /// Read it before a Firestore lookup and pass it to
    /// [`seed_secrets_cache`](Self::seed_secrets_cache).
    pub fn secrets_cache_writes(&self) -> u64 {
        self.valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned")
            .writes
    }

    /// Seed the cache from a Firestore read for the passthrough's cache-miss
    /// fallback, and return the entry the caller should check against.
    ///
    /// `writes_before_read` is [`secrets_cache_writes`](Self::secrets_cache_writes)
    /// taken before the read began. An existing entry wins over the read. If
    /// there is no entry and this subdomain was written since then, the read
    /// may predate that write (whose entry may have been evicted since), so
    /// nothing is cached and `None` tells the caller to read again (#818).
    /// The same happens if more than `RECENT_WRITES_CAPACITY` writes landed,
    /// since they can no longer all be checked.
    pub fn seed_secrets_cache(
        &self,
        subdomain: &str,
        valid: Vec<String>,
        stale: Vec<String>,
        writes_before_read: u64,
    ) -> Option<CachedSecrets> {
        let mut cache = self
            .valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned");
        if let Some(entry) = cache.entries.get(subdomain) {
            return Some(entry.clone());
        }
        let written_during_read = cache
            .writes_since(writes_before_read)
            .is_none_or(|mut writes| writes.any(|(s, _)| s == subdomain));
        if written_during_read {
            return None;
        }
        let entry = CachedSecrets { valid, stale };
        cache.entries.put(subdomain.to_string(), entry.clone());
        Some(entry)
    }

    /// Look up the cached secret sets for a device. `None` on a cache miss.
    pub fn get_secrets_cache(&self, subdomain: &str) -> Option<CachedSecrets> {
        let mut cache = self
            .valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned");
        cache.entries.get(subdomain).cloned()
    }

    /// Look up cached `valid_secrets` for a device. Returns `None` if the
    /// cache has no entry (callers should fall back to Firestore). Returns
    /// an owned `Vec<String>` so the caller is not holding the mutex across
    /// await points.
    pub fn get_valid_secrets_cache(&self, subdomain: &str) -> Option<Vec<String>> {
        let mut cache = self
            .valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned");
        cache.entries.get(subdomain).map(|c| c.valid.clone())
    }

    /// Number of entries currently held in the `valid_secrets_cache`.
    /// Exposed for metrics and tests.
    pub fn valid_secrets_cache_len(&self) -> usize {
        self.valid_secrets_cache
            .lock()
            .expect("valid_secrets_cache mutex poisoned")
            .entries
            .len()
    }

    /// Check whether a device has an active mux connection.
    pub fn is_device_online(&self, subdomain: &str) -> bool {
        self.mux_connections.contains_key(subdomain)
    }

    /// Register a device mux connection, replacing any existing one.
    /// Returns the id to pass to [`Self::remove_mux_connection`].
    pub fn register_mux_connection(&self, subdomain: &str) -> u64 {
        let session_id = self.next_mux_session_id.fetch_add(1, Ordering::Relaxed);
        let info = MuxConnectionInfo {
            session_id,
            subdomain: subdomain.to_string(),
            active_streams: 0,
            connected_at: Instant::now(),
        };
        self.mux_connections.insert(subdomain.to_string(), info);

        // Notify any wake handlers waiting for this device
        if let Some(sender) = self.connect_signals.get(subdomain) {
            let _ = sender.send(());
        }
        session_id
    }

    /// Remove the mux connection registered as `session_id`. A no-op if a
    /// newer connection has since replaced it for the same subdomain.
    pub fn remove_mux_connection(&self, subdomain: &str, session_id: u64) {
        self.mux_connections
            .remove_if(subdomain, |_, info| info.session_id == session_id);
    }

    /// Get a broadcast receiver to wait for a device to connect.
    pub fn subscribe_connect(&self, subdomain: &str) -> broadcast::Receiver<()> {
        let entry = self
            .connect_signals
            .entry(subdomain.to_string())
            .or_insert_with(|| broadcast::channel(4).0);
        entry.subscribe()
    }

    /// Count of active mux connections.
    pub fn active_mux_count(&self) -> u32 {
        self.mux_connections.len() as u32
    }

    /// Count of active streams across all devices.
    pub fn active_stream_count(&self) -> u32 {
        self.mux_connections
            .iter()
            .map(|entry| entry.value().active_streams)
            .sum()
    }

    /// Uptime in seconds.
    pub fn uptime_secs(&self) -> u64 {
        self.started_at.elapsed().as_secs()
    }
}

impl Default for RelayState {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Inserting more than `cache_capacity` entries must evict the oldest
    /// entries in LRU order, bounding memory growth. This is the core
    /// invariant that fixes #109.
    #[test]
    fn cache_evicts_oldest_when_capacity_exceeded() {
        let state = RelayState::with_cache_capacity(3);

        // Fill to capacity.
        state.set_valid_secrets_cache("dev-1", vec!["s1".to_string()]);
        state.set_valid_secrets_cache("dev-2", vec!["s2".to_string()]);
        state.set_valid_secrets_cache("dev-3", vec!["s3".to_string()]);
        assert_eq!(state.valid_secrets_cache_len(), 3);

        // Exceed capacity: dev-1 (oldest) must be evicted.
        state.set_valid_secrets_cache("dev-4", vec!["s4".to_string()]);
        assert_eq!(state.valid_secrets_cache_len(), 3);
        assert_eq!(state.get_valid_secrets_cache("dev-1"), None);
        assert_eq!(
            state.get_valid_secrets_cache("dev-2"),
            Some(vec!["s2".to_string()])
        );
        assert_eq!(
            state.get_valid_secrets_cache("dev-4"),
            Some(vec!["s4".to_string()])
        );
    }

    /// `get` must refresh recency so a recently-read entry is not the next
    /// victim. This is what makes LRU different from FIFO and is the reason
    /// the cache performs well for a working set smaller than the cap.
    #[test]
    fn cache_get_refreshes_recency() {
        let state = RelayState::with_cache_capacity(2);
        state.set_valid_secrets_cache("dev-1", vec!["s1".to_string()]);
        state.set_valid_secrets_cache("dev-2", vec!["s2".to_string()]);

        // Touch dev-1 so dev-2 becomes the LRU victim.
        let _ = state.get_valid_secrets_cache("dev-1");

        // Insert dev-3: dev-2 must be evicted, dev-1 must survive.
        state.set_valid_secrets_cache("dev-3", vec!["s3".to_string()]);
        assert_eq!(
            state.get_valid_secrets_cache("dev-1"),
            Some(vec!["s1".to_string()])
        );
        assert_eq!(state.get_valid_secrets_cache("dev-2"), None);
        assert_eq!(
            state.get_valid_secrets_cache("dev-3"),
            Some(vec!["s3".to_string()])
        );
    }

    /// Below capacity, the cache behaves exactly like a hashmap: inserts
    /// are retained, overwrites replace the value, and empty-list writes
    /// are cached as the empty set ("nothing valid", #810), not removed.
    #[test]
    fn cache_behaves_like_hashmap_below_capacity() {
        let state = RelayState::with_cache_capacity(100);
        state.set_valid_secrets_cache("dev-1", vec!["a".to_string()]);
        assert_eq!(
            state.get_valid_secrets_cache("dev-1"),
            Some(vec!["a".to_string()])
        );

        // Overwrite.
        state.set_valid_secrets_cache("dev-1", vec!["b".to_string(), "c".to_string()]);
        assert_eq!(
            state.get_valid_secrets_cache("dev-1"),
            Some(vec!["b".to_string(), "c".to_string()])
        );

        // Empty list is retained as an explicit empty set.
        state.set_valid_secrets_cache("dev-1", vec![]);
        assert_eq!(state.get_valid_secrets_cache("dev-1"), Some(Vec::new()));
        assert_eq!(state.valid_secrets_cache_len(), 1);
    }

    /// A zero capacity in config must not disable the cache — it falls
    /// back to the default capacity instead.
    #[test]
    fn zero_capacity_falls_back_to_default() {
        let state = RelayState::with_cache_capacity(0);
        for i in 0..100 {
            state.set_valid_secrets_cache(&format!("dev-{i}"), vec![format!("s{i}")]);
        }
        assert_eq!(state.valid_secrets_cache_len(), 100);
    }

    /// #818: a seed is refused only when THIS subdomain was written during
    /// the read, or when too many writes landed to tell.
    #[test]
    fn seed_is_refused_only_for_own_write_or_overflow() {
        let state = RelayState::new();
        let seed = |state: &RelayState, before| {
            state.seed_secrets_cache("dev", vec!["s".to_string()], Vec::new(), before)
        };

        let before = state.secrets_cache_writes();
        for i in 0..RECENT_WRITES_CAPACITY {
            state.set_valid_secrets_cache(&format!("other-{i}"), Vec::new());
        }
        assert!(seed(&state, before).is_some(), "other devices' writes only");

        let state = RelayState::new();
        let before = state.secrets_cache_writes();
        state.set_valid_secrets_cache("other", Vec::new());
        state.set_valid_secrets_cache("dev", Vec::new());
        state.valid_secrets_cache.lock().unwrap().entries.pop("dev");
        assert!(seed(&state, before).is_none(), "own write during the read");

        let state = RelayState::new();
        let before = state.secrets_cache_writes();
        for i in 0..=RECENT_WRITES_CAPACITY {
            state.set_valid_secrets_cache(&format!("other-{i}"), Vec::new());
        }
        assert!(seed(&state, before).is_none(), "ring overflowed");
    }

    /// #945: of two conditional writes for one device, the cache keeps the
    /// one Firestore stored later, whichever caller gets there last, even
    /// once the later entry was evicted. If too many writes landed to tell,
    /// the entry is dropped rather than risk keeping an older one.
    #[test]
    fn written_cache_keeps_later_firestore_write() {
        use std::time::{Duration, SystemTime};
        let at = |micros| UpdateTime(SystemTime::UNIX_EPOCH + Duration::from_micros(micros));
        let valid = |state: &RelayState| state.get_valid_secrets_cache("dev");
        let write = |state: &RelayState, secret: &str, written_at, before| {
            state.set_written_secrets_cache(
                "dev",
                vec![secret.to_string()],
                Vec::new(),
                written_at,
                before,
            )
        };

        // Both writes read before either reached the cache; the later
        // Firestore write reaches it first.
        let state = RelayState::new();
        state.set_valid_secrets_cache("dev", vec!["old".to_string()]);
        let before = state.secrets_cache_writes();
        write(&state, "later", at(2), before);
        write(&state, "earlier", at(1), before);
        assert_eq!(valid(&state), Some(vec!["later".to_string()]));

        // The same, with the later entry evicted in between.
        let state = RelayState::new();
        let before = state.secrets_cache_writes();
        write(&state, "later", at(2), before);
        state.valid_secrets_cache.lock().unwrap().entries.pop("dev");
        write(&state, "earlier", at(1), before);
        assert_eq!(valid(&state), None, "the earlier write must not be cached");

        // In order, each write replaces the entry.
        let state = RelayState::new();
        let before = state.secrets_cache_writes();
        write(&state, "earlier", at(1), before);
        let before = state.secrets_cache_writes();
        write(&state, "later", at(2), before);
        assert_eq!(valid(&state), Some(vec!["later".to_string()]));

        // Too many writes to rule out a later one: no entry.
        let state = RelayState::new();
        state.set_valid_secrets_cache("dev", vec!["old".to_string()]);
        let before = state.secrets_cache_writes();
        for i in 0..=RECENT_WRITES_CAPACITY {
            state.set_valid_secrets_cache(&format!("other-{i}"), Vec::new());
        }
        write(&state, "new", at(1), before);
        assert_eq!(valid(&state), None, "ring overflowed");
    }
}
