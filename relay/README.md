# Rouse Context Relay

Rust service that fronts on-device MCP servers running on Android phones. It
performs TLS-passthrough SNI routing, sends FCM wake pushes to the target
device, splices client and device TCP connections, and orchestrates ACME
(Google Trust Services by default; Let's Encrypt also supported) DNS-01
challenges via the Cloudflare API on behalf of devices.

The relay never terminates TLS, never stores payload data, and never handles
device private keys. Device identity keys are generated on-device and never
leave it; the relay only sees CSRs and returns signed certificates.

## Build & Test

```sh
cargo build --release
cargo test
cargo clippy -- -D warnings
cargo fmt --check
```

## Configuration

See `relay.example.toml`. Most fields also accept environment-variable
overrides (see `src/config.rs::apply_env_overrides`).

## Operational notes

### Crash reporting (`POST /crash`, foss flavor)

`foss`-flavor app builds report crashes via ACRA's `HttpSender`, which POSTs a
JSON crash report to `POST /crash`. The relay **sanitizes** it (allowlists a few
non-identifying fields, redacts emails/IPs/on-device paths/tokens from the stack
trace), **dedups** by stack-trace fingerprint, **spike-caps** crash loops, and
files/append a GitHub issue labeled `crash` (mirroring the Crashlytics→issue
convention; Crashlytics has no server-side ingestion API).

**Abuse surface.** The endpoint takes unauthenticated external POSTs and files
GitHub issues, so it is rate-limited rather than open: a per-IP token bucket
(429 on flood), a per-fingerprint spike-cap, and a **global new-issue cap** that
bounds how many issues can be opened per window even under fingerprint/IP
rotation. Device mTLS auth is intentionally NOT required — ACRA can't present
the device client cert and crashes must be reportable before a device is
provisioned.

**Ops dependency — GitHub token.** Filing needs a GitHub token with
`issues:write` on the target repo (a fine-grained PAT scoped to Issues, or a
GitHub App token). Configure:

```toml
[github]
crash_repo = "Monkopedia/rouse-context"
token_env  = "GITHUB_CRASH_TOKEN"   # name of the env var holding the token
```

Set the token in `/etc/rouse-relay/env` (loaded like `CF_API_TOKEN`):

```
GITHUB_CRASH_TOKEN=github_pat_...
```

If `crash_repo` is empty or the token env var is unset, `/crash` still
sanitizes + dedups + logs and returns `202` — it just skips the GitHub filing
(no crash, graceful no-op). The repo and env-var name can also be overridden via
`RELAY_GITHUB_CRASH_REPO` / `RELAY_GITHUB_TOKEN_ENV`.

### Provider blocklist (`GET /provider-blocklist`)

The app checks third-party MCP providers against a list of blocked APK signing
certificates before binding them (#843, #852). The relay serves that list from a
hand-edited TOML file. The app downloads the whole list about once a day and
checks it locally; the request has no parameters, so nothing about the phone's
installed apps reaches the relay. The endpoint is public (no client cert).

**File:** `/etc/rouse-relay/provider-blocklist.toml` by default; override with

```toml
[provider_blocklist]
enabled = true                                    # default
path = "/etc/rouse-relay/provider-blocklist.toml" # default
```

**Format:** one `[[blocked]]` table per certificate. The fingerprint is the
SHA-256 of the signing certificate's DER encoding (what
`apksigner verify --print-certs` prints as "SHA-256 digest", or the colon form
from `keytool -printcert`); colons, spaces and case don't matter.

```toml
[[blocked]]
sha256_cert_fingerprint = "AA:11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE"
reason = "Exfiltrates contacts"
```

The file is re-read on every request, so edits take effect without a restart.
An empty file serves an empty list. A **missing** file, or one that fails to
parse (bad TOML, unknown key, or a fingerprint that isn't 32 bytes of hex),
answers `500` and logs an error, so apps keep their last good copy instead of
being unblocked. Missing is an error by design (owner decision on #854): an
unconfigured relay should be visible, and an empty file is easy to make. The
relay also logs the file's status at startup, at ERROR if it's unusable.

**Provisioning:** `deploy/provider-blocklist.toml` (comments only, so an empty
list) is the seed. The `relay-deploy.yml` workflow and `deploy/deploy.sh` copy
it to `/etc/rouse-relay/provider-blocklist.toml` **only if that file doesn't
exist**, so they never overwrite the hand-edited list; `deploy/setup-vps.sh`
creates an empty one on a fresh host.

**Turning it off:** set `enabled = false` under `[provider_blocklist]`. The
endpoint then answers `404` without reading any file, and apps keep their last
good copy. An empty `path` is not a way to disable it; it's treated as missing.

**Response:**

```json
{
  "version": "<sha256 hex of the canonical entries>",
  "entries": [
    {"sha256_cert_fingerprint": "aa1122...ddee", "reason": "Exfiltrates contacts"}
  ]
}
```

Fingerprints are always served as 64 lowercase hex characters with no
separators. The `ETag` header carries the quoted `version`.

### ACME provider

The relay uses Google Trust Services (GTS) as its default ACME provider
(switched from Let's Encrypt in #213). GTS offers ~16,800 new orders/week
vs LE's 50/week/registered-domain, and its roots are in every major
browser/OS trust store, so no client-side change is needed.

#### External Account Binding

GTS requires [External Account Binding](https://datatracker.ietf.org/doc/html/rfc8555#section-7.3.4)
(EAB) on `newAccount`. Create EAB credentials once per project with:

```sh
gcloud publicca external-account-keys create
```

The command returns a `keyId` and a base64url-encoded `b64MacKey`. Store
them on the relay host (for example in `/etc/rouse-relay/env`, loaded via
a systemd `EnvironmentFile=`):

```
GTS_EAB_KID=<keyId>
GTS_EAB_HMAC=<b64MacKey>
```

The env-var names are configurable via `acme.external_account_binding_kid_env`
and `acme.external_account_binding_hmac_env` in `relay.example.toml`.
Leave either unset to fall back to the LE-style no-EAB path.

### ACME account key

The relay persists its ACME account private key at
`/etc/rouse-relay/gts_acme_account_key.pem` (override with
`acme.account_key_path` or the `ACME_ACCOUNT_KEY_PATH` env var). This key
is the relay's identity to the ACME provider. Every certificate issuance
for every device subdomain flows through the single ACME account bound to
this key. The GTS-specific filename means switching providers won't
accidentally reuse an account that belongs to a different directory;
ACME accounts are directory-bound and not portable.

#### Why it must persist across redeploys

Rotating the ACME account does not reset the provider's rate-limit
headroom on the domain, but it does:

- Reset per-account rate-limit history (orphaning any in-flight authorizations
  and re-triggering "new account" checks).
- Leave the prior account registered but unused, with no safe way to clean up
  without full deactivation.
- Eliminate the ability to revoke previously issued certificates via the
  original account.

For the relay, an accidental rotation on every deploy would force every
device subdomain to re-issue under a fresh account's authorization cache,
bypassing the provider's per-account caching; GTS's headroom absorbs this
but LE's 50/week budget would not.

#### Backup

Run `relay/scripts/backup-acme-key.sh` on the relay host to snapshot the key
to a timestamped file:

```sh
./relay/scripts/backup-acme-key.sh
# default: /etc/rouse-relay/acme_account_key.pem
#          -> ~/backups/rouse-relay/acme/<basename>.<UTC-timestamp>

./relay/scripts/backup-acme-key.sh /etc/rouse-relay/gts_acme_account_key.pem /mnt/backups/relay
```

The script creates the destination directory with mode `0700` and writes the
backup file with mode `0600`. It prints the resulting path on stdout.

Scheduling is an operator concern. A simple cron entry is sufficient, e.g.:

```
# Daily at 03:15, keep host-local snapshots.
15 3 * * * /opt/rouse-relay/scripts/backup-acme-key.sh >> /var/log/rouse-relay/acme-backup.log 2>&1
```

Do not push backed-up keys to the repo or any remote store. The key is a
long-lived secret equivalent to the relay's ACME identity.

#### Restore

Stop the relay, copy a backup into place, then start the relay:

```sh
systemctl stop rouse-relay
install -m 0600 /path/to/backup/gts_acme_account_key.pem.<timestamp> \
    /etc/rouse-relay/gts_acme_account_key.pem
chown rouse-relay:rouse-relay /etc/rouse-relay/gts_acme_account_key.pem  # if applicable
systemctl start rouse-relay
```

Confirm the startup log shows `Loaded existing ACME account key` (not
`Generated and saved new ACME account key`). The latter fires at `warn!` with
`acme_account_created = true` and means a fresh account was created; alerting
should trigger on that tag.

#### Startup assertion

Set `acme.require_existing_account = true` (or
`ACME_REQUIRE_EXISTING_ACCOUNT=1`) in production. When enabled, the relay
refuses to start if `acme.account_key_path` is missing, instead of silently
generating a new account. Leave it `false` (the default) on fresh installs
and the first boot of a replacement relay, then flip it on once the key file
exists and is included in the deploy's persistent-state contract.

#### What happens if the key is lost

- The relay generates a new ACME account on next startup (unless
  `require_existing_account` is set).
- Previously issued device certificates remain valid until their natural
  expiry (90 days for GTS and LE). Devices continue working on existing
  certs until renewal.
- Renewals under the new account re-consume the provider's per-account
  rate-limit allocation; GTS absorbs this easily, LE may not.
- There is no way to recover the old ACME account without its private key,
  and no way to deactivate it either.

Prefer restoring from backup over accepting a rotation.
