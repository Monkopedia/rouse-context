//! Blocklist of third-party MCP provider signing certificates (issue #852).
//!
//! The relay serves a hand-edited list of SHA-256 signing-certificate
//! fingerprints; the app downloads the whole list and checks providers
//! locally, so nothing about the apps installed on a phone ever reaches the
//! relay.
//!
//! # File format
//!
//! TOML at [`crate::config::ProviderBlocklistConfig::path`] (default
//! `/etc/rouse-relay/provider-blocklist.toml`), one `[[blocked]]` table per
//! entry:
//!
//! ```toml
//! [[blocked]]
//! # The provider APK's signing certificate, SHA-256 of the DER encoding.
//! # Colon-separated or plain hex, any case.
//! sha256_cert_fingerprint = "AA:11:22:...:EE"
//! reason = "Exfiltrates contacts"
//! ```
//!
//! An empty file means nothing is blocked. A missing file, a file that fails to
//! parse, or one holding a fingerprint that is not 32 bytes of hex is an error:
//! the endpoint answers 500 rather than an empty list, so apps keep their last
//! good copy instead of silently unblocking everything. Treating a missing file
//! as an error is the owner's call on #854: it makes an unconfigured relay
//! visible, and an empty file is easy to create. To switch the endpoint off,
//! set `enabled = false` (it then answers 404).

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::Path;
use thiserror::Error;

/// Upper bound on the file size, so a mistaken path can't balloon a response.
pub const MAX_FILE_BYTES: u64 = 1024 * 1024;

#[derive(Debug, Error)]
pub enum BlocklistError {
    #[error("blocklist file {0:?} does not exist (create an empty file for an empty list)")]
    Missing(String),
    #[error("failed to read blocklist file: {0}")]
    Io(#[from] std::io::Error),
    #[error("blocklist file is larger than {MAX_FILE_BYTES} bytes")]
    TooLarge,
    #[error("failed to parse blocklist TOML: {0}")]
    Parse(#[from] toml::de::Error),
    #[error("entry {index}: invalid sha256_cert_fingerprint {value:?}")]
    BadFingerprint { index: usize, value: String },
}

/// One blocked provider signing certificate.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BlockedCert {
    /// Lowercase hex, no separators, 64 characters.
    pub sha256_cert_fingerprint: String,
    pub reason: String,
}

/// Wire shape of `GET /provider-blocklist`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ProviderBlocklist {
    /// SHA-256 (hex) of the canonical entries; changes whenever the list does.
    pub version: String,
    pub entries: Vec<BlockedCert>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
struct BlocklistFile {
    #[serde(default)]
    blocked: Vec<RawEntry>,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct RawEntry {
    sha256_cert_fingerprint: String,
    #[serde(default)]
    reason: String,
}

/// Normalise a SHA-256 fingerprint to lowercase hex with no separators.
/// Accepts colons, spaces and any case. Returns `None` unless the result is
/// exactly 64 hex characters.
pub fn canonical_fingerprint(raw: &str) -> Option<String> {
    let hex: String = raw
        .chars()
        .filter(|c| *c != ':' && !c.is_whitespace())
        .map(|c| c.to_ascii_lowercase())
        .collect();
    if hex.len() == 64 && hex.chars().all(|c| c.is_ascii_hexdigit()) {
        Some(hex)
    } else {
        None
    }
}

/// Parse the file contents into the served list.
pub fn parse(contents: &str) -> Result<ProviderBlocklist, BlocklistError> {
    let file: BlocklistFile = toml::from_str(contents)?;
    let mut entries: Vec<BlockedCert> = Vec::with_capacity(file.blocked.len());
    for (index, raw) in file.blocked.into_iter().enumerate() {
        let fp = canonical_fingerprint(&raw.sha256_cert_fingerprint).ok_or_else(|| {
            BlocklistError::BadFingerprint {
                index,
                value: raw.sha256_cert_fingerprint.clone(),
            }
        })?;
        if entries.iter().any(|e| e.sha256_cert_fingerprint == fp) {
            continue;
        }
        entries.push(BlockedCert {
            sha256_cert_fingerprint: fp,
            reason: raw.reason,
        });
    }
    Ok(from_entries(entries))
}

fn from_entries(entries: Vec<BlockedCert>) -> ProviderBlocklist {
    // Serialising a Vec of plain structs cannot fail.
    let canonical = serde_json::to_vec(&entries).unwrap_or_default();
    let version = hex(&Sha256::digest(&canonical));
    ProviderBlocklist { version, entries }
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Load the list from `path`. A missing file (or an empty `path`) is
/// [`BlocklistError::Missing`]; an empty file is an empty list.
pub async fn load(path: &str) -> Result<ProviderBlocklist, BlocklistError> {
    if path.is_empty() {
        return Err(BlocklistError::Missing(String::new()));
    }
    match tokio::fs::metadata(path).await {
        Ok(meta) if meta.len() > MAX_FILE_BYTES => return Err(BlocklistError::TooLarge),
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Err(BlocklistError::Missing(path.to_string()));
        }
        Err(e) => return Err(e.into()),
    }
    let contents = tokio::fs::read_to_string(Path::new(path)).await?;
    parse(&contents)
}

/// Startup check: log what the endpoint will serve, loudly if it will fail.
pub async fn log_startup_status(config: &crate::config::ProviderBlocklistConfig) {
    if !config.enabled {
        tracing::warn!("provider blocklist disabled (provider_blocklist.enabled = false); GET /provider-blocklist answers 404");
        return;
    }
    match load(&config.path).await {
        Ok(list) => tracing::info!(
            path = %config.path,
            entries = list.entries.len(),
            version = %list.version,
            "provider blocklist loaded"
        ),
        Err(e) => tracing::error!(
            path = %config.path,
            error = %e,
            "provider blocklist unusable; GET /provider-blocklist will answer 500 until it is fixed"
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn canonical_accepts_colons_and_case() {
        let plain = "ab".repeat(32);
        let colon = vec!["AB"; 32].join(":");
        assert_eq!(canonical_fingerprint(&colon).unwrap(), plain);
        assert_eq!(canonical_fingerprint(&plain).unwrap(), plain);
    }

    #[test]
    fn canonical_rejects_wrong_length_and_non_hex() {
        assert!(canonical_fingerprint(&"ab".repeat(31)).is_none());
        assert!(canonical_fingerprint(&"zz".repeat(32)).is_none());
        assert!(canonical_fingerprint("").is_none());
    }

    #[test]
    fn duplicates_collapse_to_first() {
        let fp = "ab".repeat(32);
        let list = parse(&format!(
            "[[blocked]]\nsha256_cert_fingerprint = \"{fp}\"\nreason = \"one\"\n\
             [[blocked]]\nsha256_cert_fingerprint = \"{}\"\nreason = \"two\"\n",
            fp.to_uppercase()
        ))
        .unwrap();
        assert_eq!(list.entries.len(), 1);
        assert_eq!(list.entries[0].reason, "one");
    }

    #[tokio::test]
    async fn missing_file_is_an_error_and_empty_file_is_empty() {
        let dir = tempfile::tempdir().unwrap();
        let missing = dir.path().join("nope.toml");
        assert!(matches!(
            load(missing.to_str().unwrap()).await,
            Err(BlocklistError::Missing(_))
        ));
        assert!(matches!(load("").await, Err(BlocklistError::Missing(_))));

        let empty = dir.path().join("empty.toml");
        std::fs::write(&empty, "").unwrap();
        assert!(load(empty.to_str().unwrap())
            .await
            .unwrap()
            .entries
            .is_empty());
    }

    #[test]
    fn shipped_deploy_seed_is_an_empty_list() {
        // deploy/provider-blocklist.toml is what deploys install on a host
        // with no blocklist; it must parse, and block nothing.
        let seed = include_str!("../../deploy/provider-blocklist.toml");
        assert!(parse(seed).unwrap().entries.is_empty());
    }

    #[test]
    fn unknown_keys_are_rejected() {
        // A typo such as `sha256` instead of `sha256_cert_fingerprint` must
        // not parse into an entry that blocks nothing.
        assert!(parse("[[blocked]]\nsha256 = \"x\"\n").is_err());
    }
}
