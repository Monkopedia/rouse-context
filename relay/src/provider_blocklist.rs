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
//! A missing or empty file means nothing is blocked. A file that fails to
//! parse, or holds a fingerprint that is not 32 bytes of hex, is an error: the
//! endpoint answers 500 rather than an empty list, so apps keep their last good
//! copy instead of silently unblocking everything.

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::Path;
use thiserror::Error;

/// Upper bound on the file size, so a mistaken path can't balloon a response.
pub const MAX_FILE_BYTES: u64 = 1024 * 1024;

#[derive(Debug, Error)]
pub enum BlocklistError {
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

/// Load the list from `path`. An empty `path` or a missing file is an empty
/// list; anything else that goes wrong is an error.
pub async fn load(path: &str) -> Result<ProviderBlocklist, BlocklistError> {
    if path.is_empty() {
        return Ok(from_entries(Vec::new()));
    }
    let path = Path::new(path);
    match tokio::fs::metadata(path).await {
        Ok(meta) if meta.len() > MAX_FILE_BYTES => return Err(BlocklistError::TooLarge),
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Ok(from_entries(Vec::new()));
        }
        Err(e) => return Err(e.into()),
    }
    let contents = tokio::fs::read_to_string(path).await?;
    parse(&contents)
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

    #[test]
    fn unknown_keys_are_rejected() {
        // A typo such as `sha256` instead of `sha256_cert_fingerprint` must
        // not parse into an entry that blocks nothing.
        assert!(parse("[[blocked]]\nsha256 = \"x\"\n").is_err());
    }
}
