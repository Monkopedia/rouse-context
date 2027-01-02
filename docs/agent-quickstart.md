# Agent quickstart

Distilled commands and paths agents reach for repeatedly. Pre-loading saves grep-then-discover cycles.

## JSON construction (mandatory)

Tools that return structured data MUST use `@Serializable` data classes plus `Json.encodeToString` (or `Json.encodeToJsonElement` if a tree is preferable). Manual template literals — `"""{"field":"$value"}"""` — are NOT permitted in production code.

### Why

`#417` shipped malformed JSON to user testing because a template-literal error helper interpolated a raw exception message containing quotes, producing output the connector proxy refused to parse. The `@Serializable` + `encodeToString` path escapes embedded quotes / backslashes / control characters automatically; the manual path does not.

### Two enforcement gates

1. **Test harness** — `McpToolTestHarness` at `integrations/src/test/kotlin/com/rousecontext/integrations/testing/` parse-asserts every `CallToolResult` body returned through it. Any tool whose result body fails `Json.parseToJsonElement` causes the test to fail with the offending tool name and body content.
2. **Static check** — `scripts/check-no-manual-json.sh` runs in the Android CI workflow. Greps for `"""{` in `*/src/main/*.kt` and fails the build on unallowlisted matches.

### The `// allow-manual-json` marker

For the rare case where a template literal is genuinely safe (e.g. a `@Preview`-only Compose fixture with hard-coded literals that never see runtime input), append a marker comment to the line:

```kotlin
val sample = """{"steps":7000}""" // allow-manual-json: @Preview fixture, no interpolation
```

The reason text after the colon should describe **why this isn't a runtime risk** — typically because no user-controlled value flows into the template. A reviewer should treat the absence of a clear reason as a blocker.

`AuditDetailScreen.kt` is implicitly allowlisted in the script because its preview fixtures exist purely for IDE rendering; new files should use the inline marker rather than expanding the file allowlist.

### Test harness usage

When writing or refactoring an `*McpProvider*Test`, use `McpToolTestHarness` rather than hand-rolling the mockk capture pattern:

```kotlin
private val harness = McpToolTestHarness()
private val fakeConnection: ClientConnection = mockk(relaxed = true)

@Before fun setUp() {
    val server = harness.createMockServer()
    MyMcpProvider(...).register(server)
}

@Test fun `tool does the thing`() = runBlocking {
    val result = harness.callTool(
        name = "my_tool",
        arguments = buildJsonObject { put("x", JsonPrimitive(1)) },
        connection = fakeConnection
    )
    // Body is guaranteed JSON-parseable; assert further as needed.
}
```

Pass `expectJsonBody = false` only for tools whose contract specifies a plain-text body (rare). Document the reason inline if you do.

## Module → path map

```
:app                       app/
:core:tunnel               core/tunnel/
:core:mcp                  core/mcp/
:core:bridge               core/bridge/
:core:testfixtures         core/testfixtures/
:api                       api/
:integrations              integrations/
:notifications             notifications/
:work                      work/
:device-tests              device-tests/
:emulator-tests            emulator-tests/         (helper apps + driver for the emulator run)
:e2e                       e2e/
relay (Rust)               relay/
```

Source-of-truth for the module list is `settings.gradle.kts:25-35`.

## Build & test recipes

All Gradle commands need `JAVA_HOME=/usr/lib/jvm/java-21-openjdk`.

```bash
# Build a debug APK. Distribution is a build flag, not a flavor (#467):
#   bare      = FOSS (Firebase-free; no google-services.json required)
#   -Pgoogle  = Firebase/FCM/Crashlytics (needs app/google-services.json)
./gradlew :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk  (FOSS)
./gradlew :app:assembleDebug -Pgoogle
# → app/build/outputs/apk/debug/app-debug.apk  (Google; overwrites the above)

# Build a release APK (shipping build is the Google distribution)
./gradlew :app:assembleRelease -Pgoogle
# → app/build/outputs/apk/release/app-release.apk

# Unit tests for one module
./gradlew :core:mcp:jvmTest                       # KMP/JVM
./gradlew :app:testDebugUnitTest                  # Android-only (FOSS)
./gradlew :app:testDebugUnitTest -Pgoogle         # Android-only (Google)
./gradlew :integrations:testDebugUnitTest         # Android-only

# Tunnel integration tests (against real relay binary)
./gradlew :core:tunnel:integrationTest --tests '*OAuthEndToEndTest*'

# E2E (against a real device — requires adb host + serial)
./gradlew :e2e:e2eTest -Dadb.host=adolin -Dadb.serial=1B151FDEE008EY

# Lint & analysis (whole tree)
./gradlew ktlintCheck detekt

# Format
./gradlew ktlintFormat
```

## Screenshot goldens (Roborazzi)

`:app` and `:notifications` commit golden PNGs and compare against them in CI
(#628). `testDebugUnitTest` alone does NOT compare — it renders and passes — so
a UI change that reflows a shared component looks green locally and goes red on
the `Screenshot goldens match the committed PNGs` step. That is expected: the
goldens need re-recording as part of the change that caused the drift.

```bash
# Compare against the committed PNGs (what CI runs). --continue so a mismatch
# in one module still reports the other's.
./gradlew :app:verifyRoborazziDebug :notifications:verifyRoborazziDebug --continue

# On a mismatch: <name>_actual.png and <name>_compare.png land in
# app/build/outputs/roborazzi/, and an HTML index in
# app/build/reports/roborazzi/debug/index.html. CI uploads both as the
# `roborazzi-screenshot-diffs` artifact.

# Re-record after an intended UI change, then EYEBALL the diff before committing
./gradlew :app:recordRoborazziDebug
./gradlew :notifications:recordRoborazziDebug
```

Golden locations: `app/screenshots/` (the browsable gallery),
`fastlane/metadata/android/en-US/images/phoneScreenshots/` (the F-Droid store
listing, written by `ListingScreenshotTest`), `notifications/screenshots/`.

## Emulator end-to-end run

`.github/workflows/emulator-e2e.yml` (#1012) installs the FOSS **release** build
on an Android 16 (API 36) emulator and uses it through its UI, against a relay
started in the same job. It takes about 15 minutes. Start it from the Actions tab
or with `gh workflow run emulator-e2e.yml --ref <branch>`. It also runs on `v*`
tags, but is not a required check and does not hold up a release: on a tag the
result arrives while or after `release.yml` publishes. **To use it as a
pre-release check, dispatch it on the release commit before tagging.**

What it proves, one step each:

| Step | Claim |
|---|---|
| `write-health-data` | Two other apps put overlapping steps, and a night with an awake stage, into Health Connect. Its own totals are the expected 1400 steps and 7 h. |
| `sign-up` | Onboarding registers with the relay and gets a certificate. |
| `allow-background` | The Home banner's "Fix this" gets the battery exemption that waking the FOSS app needs. |
| `add-health` | Health Connect is added in the UI, with its permissions granted on Android's own screen. |
| `copy-url` | After the copy button, another app reads the URL that is on screen from the clipboard. |
| `authorize-client` | A client outside the phone wakes it, is refused without a token, then approved on the phone (OAuth code flow), through the relay's SNI passthrough and the tunnel. |
| `wake-from-background` | With the app off screen and its tunnel closed by its own idle timeout, an MCP call makes the relay try to push once, and the phone opens one new tunnel, over which the call is answered. |
| `health-tools` | Still off screen, `steps_total`, the daily step total and `sleep_hours` are the expected numbers. |
| `app-never-crashed` | Android recorded no crash, native crash or ANR of the app up to here. |
| `crash-before-opt-in` | A native crash while opted out is not sent, also not after opting in. It also checks that `app-never-crashed` would have noticed it. |
| `crash-sent-once` | After opting in, a native crash and a relaunch send one report with exactly the expected fields and headers. A second relaunch sends nothing. |
| `anr-not-sent` | An ANR is not sent. |
| `crash-quick-relaunch` | A crash is reported once even if the app is reopened immediately. |
| `live-relay-untouched` | The emulator looked up the test relay and never a `rousecontext.com` name. The build job also fails if the APK's code names `relay.rousecontext.com`. |

**Not covered**, some of it because something stands in for it:

- **Push delivery.** The relay connects to a stand-in push server, but trusts
  only public certificate authorities, so the request itself never gets through.
  On each attempt the driver has a small distributor app (`:emulator-tests`)
  deliver the wake instead. To the relay the push failed, so it drops the
  client's first call; the client's second try is the one that is answered. The
  app's own receiver and wake path are real.
- **A cold wake.** The app is off screen and idle when it is woken, but its
  process is still running and the emulator is awake.
- **Kotlin and Java crash reports.** The app sends uncaught exceptions through
  ACRA. The run never causes one; only native crash reports are checked.
- **The certificate authority.** `fake_acme.py` signs with a throwaway CA and
  reports every authorization as already valid, so DNS-01 and Cloudflare are not
  exercised. That CA is added to the emulator's system store, not to the app.
- **DNS.** `fake_dns.py` answers only `*.rouse-e2e.test`.
- Battery behaviour, long screen-off stretches, real devices, other Android
  versions (34 and 35 passed the sign-up and Health Connect experiments for
  #1012, nothing more), and the Google build.

The APK differs from the released one in two ways: `-Pdomain=rouse-e2e.test` and
a signing key made in the job. The job has no repository secrets, and its relay
has no GitHub token, so `/crash` cannot file issues.

**Reading a failure.** The run's summary page lists every step; `skipped` means a
step it needs failed. The `emulator-e2e-results` artifact has a screenshot per
screen, `FAILED-<step>.png` and `-ui.xml` (what was on screen), `logcat.txt`, and
the relay, ACME and DNS logs under `backend/`. Everything in it is synthetic and
public. The driver is `emulator-tests/driver/run.py`.

## Dependency verification (bumping a dependency)

The Gradle build verifies every downloaded artifact (#870) against
`gradle/verification-metadata.xml`. Each artifact's jar/aar, POM and `.module`
file is pinned by sha256 under `<components>`. Anything not listed, and any file
whose checksum doesn't match, fails the build with `Dependency verification
failed`. A new version of an existing library is a new artifact, so it fails
until the metadata is refreshed. The only exemptions are `-sources.jar` and
`-javadoc.jar` (IDE downloads, never on a build classpath).

PGP signatures are **not** checked. Gradle's generator fetches signing keys from
public keyservers, and those serve different keys from run to run. That made a
refresh on unchanged versions produce thousands of lines of key churn (#1003),
so the build pins checksums only. A pin is trust-on-first-use: it proves the
bytes haven't changed since the refresh that recorded them, not who published
them.

Refresh in the same commit after **any** dependency change: a version bump in
`gradle/libs.versions.toml`, a new library or plugin, an AGP/Kotlin upgrade, or
a Gradle wrapper bump.

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk scripts/refresh-verification-metadata.sh
git diff gradle/    # review before committing
```

The script resolves every configuration in every project and runs the CI task
sets for both distributions (bare and `-Pgoogle`), so it covers artifacts that
only one CI job pulls in. It regenerates `<components>` from scratch, which drops
versions no longer used, and keeps the committed `<configuration>` block.
Downloads go into a fresh, empty Gradle user home, so checksums come from the
repositories rather than your local cache. It must be empty: with a warm cache,
Gradle records fewer metadata files, and a cold CI cache then fails on the
missing ones. The default location is `~/.cache/rouse-verification-gradle-home`
(override with `VERIFICATION_GRADLE_HOME`). It needs several GB and is wiped
before and after the run. If Maven Central keeps answering 429, set
`VERIFICATION_MAVEN_CENTRAL_MIRROR=https://maven-central.storage-download.googleapis.com/maven2/`.
If the script fails partway, it restores the metadata file.

On an unchanged tree the refresh is a no-op. In a bump's diff, added and removed
components should match what you bumped. A changed sha256 for a version that
did **not** change is a supply-chain red flag. Stop and investigate it; don't
commit it.

Hand edits are fine for small fixes. For example, if one CI job fails on a
single missing artifact, add its `<component>` entry. Re-running the script is
the default.

Robolectric's `android-all` jars are fetched outside Gradle at test time, so
they are not covered. Neither is the Rust relay (cargo has its own
`Cargo.lock` checksums).

## Relay (Rust)

```bash
cd relay
cargo test
cargo clippy --all-targets --all-features -- -D warnings
cargo fmt
```

NEVER build the relay on the GCP VPS. The PR-to-main triggers `.github/workflows/relay-deploy.yml` (or similar) which cross-compiles + deploys.

## GitHub CLI patterns

```bash
# Concise CI status
gh pr checks NNN --json name,state --jq '.[] | "\(.name)\t\(.state)"'

# Open PR
gh pr create --title "..." --body "..."

# Merge + delete branch (squash)
gh pr merge NNN --squash --delete-branch

# Issue management
gh issue create --title "..." --body "..." --label in-progress
gh issue edit NNN --add-label in-progress
gh issue edit NNN --remove-label in-progress
gh issue close NNN --comment "..."

# Just the body of a comment thread
gh issue view NNN --comments --json comments --jq '.comments[].body'
```

## Local-branch-deletion gotcha

If `gh pr merge --delete-branch` fails because another worktree has the branch checked out:

```bash
cd /home/jmonk/git/rouse-context && git checkout --detach origin/main && git branch -d <branch>
```

## adb via SSH (test device)

```bash
# adolin Pixel 6 Pro (agent-controlled)
ADB="ANDROID_SERIAL=1B151FDEE008EY /opt/android-sdk/platform-tools/adb"
ssh adolin "$ADB <command>"

# Common operations
ssh adolin "$ADB shell pidof com.rousecontext.debug"
ssh adolin "$ADB shell pm clear com.rousecontext.debug"
ssh adolin "$ADB shell am start -n com.rousecontext.debug/com.rousecontext.app.MainActivity"
ssh adolin "$ADB shell run-as com.rousecontext.debug ls files/"
ssh adolin "$ADB logcat -d -s 'Onboarding:*' 'TunnelClient:*' '*:S'"   # filter at logcat level

# Kill app cleanly (NOT am force-stop — that disables FCM until manual relaunch).
# Use cmd activity stop-app: kills the process including foreground services
# but leaves FCM reachable. See #394.
ssh adolin "$ADB shell cmd activity stop-app com.rousecontext.debug"

# Install
scp app-debug.apk adolin:/tmp/
ssh adolin "$ADB install -r /tmp/app-debug.apk"
```

## UI automation on device

Drive Android UI via `uiautomator dump` XML, NOT screencap PNGs (resolution blows up context). See `/tmp/drive_onboard.sh` for the pattern (extract bounds via regex on `text="..."[^>]*bounds="[x1,y1][x2,y2]"`).

## Relay over gcloud

```bash
gcloud compute ssh relay --zone=us-central1-a --tunnel-through-iap --command='sudo journalctl -u rouse-relay -f'
gcloud compute ssh relay --zone=us-central1-a --tunnel-through-iap --command='systemctl status rouse-relay | head -5'
```

The relay VM accepts SSH only through IAP (port 22 is open only to IAP's
`35.235.240.0/20` range), so every `gcloud compute ssh`/`scp` to it needs
`--tunnel-through-iap`; without it the call times out. OS Login is on, so you
log in as the user mapped from your Google account, not `jmonk`.

## Common files to know

- `core/tunnel/src/jvmMain/.../OnboardingFlow.kt` — canonical onboarding sequence
- `app/src/main/.../OnboardingViewModel.kt` — canonical VM (post-#392 single-VM invariant)
- `app/src/main/.../navigation/AppNavigation.kt` + `Routes.kt` — nav graph + routes
- `core/tunnel/src/jvmMain/.../TunnelClientImpl.kt` — tunnel client
- `core/tunnel/src/jvmMain/.../MuxFrame.kt` / `MuxDemux.kt` — mux protocol
- `relay/src/api/` — relay HTTP/WS endpoints
- `relay/src/passthrough.rs` — TLS-passthrough decision + FCM wake
- `relay/src/rate_limit.rs` — rate limiters (FcmWakeThrottle, etc.)
- `docs/design/relay-api.md` — endpoint catalog (kept current as of #410)
- `docs/design/android-app.md` — module map + dep graph (kept current as of #408)
- `docs/design/overall.md` — system overview (kept current as of #409)
- `docs/ux-decisions.md` — UX flow decisions log

## When in doubt

- Code is the source of truth over docs.
- A `.claude/rules/*` rule is the source of truth over a memory entry.
- The user's most recent in-session direction overrides everything else.
