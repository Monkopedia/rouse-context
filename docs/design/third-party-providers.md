# Third-party MCP providers

Status: the contract and the provider-side library are in place (#849), and so is the Rouse host side: discovery, signing pin, binding, routing, hard caps and caller info (#850, see "Rouse host side" below). The screens (picker, enable screen, third-party labels) are #851; until then a provider can only be enabled with a debug-only receiver. The blocklist check is wired to "nothing blocked" until `ProviderBlocklist` (#854) merges. The owner's design and decisions are on #843; the integration health budgets are on #844.

A **provider** is another Android app that exposes an MCP server to Rouse Context. Rouse binds the provider's service, gets a socket to it, and runs MCP over that socket. TLS, OAuth, the per-integration URL secret, approvals, audit and size limits all stay in Rouse. The provider only ever sees MCP requests.

## Contract (protocol version 1)

The whole contract lives in the `:provider` module (`com.rousecontext.provider`), which both providers (through the published library) and Rouse's host side depend on. Nothing about it may be renamed or reordered. New things are only ever added, and anything new is gated on the protocol version.

### AIDL: `IMcpProvider`

```aidl
interface IMcpProvider {
    int protocolVersion();
    void connect(in ParcelFileDescriptor socket);
}
```

- `protocolVersion()` returns `McpProviderContract.PROTOCOL_VERSION` (1). Rouse checks it before `connect()`.
- `connect(socket)` hands the provider one end of `ParcelFileDescriptor.createSocketPair()`. Each call starts one independent MCP session, with Rouse as the MCP client and the provider as the MCP server. It returns as soon as the session has started. It throws `SecurityException` if the caller is not Rouse (see below).
- Binder transaction codes follow declaration order, so methods may only be appended.

### Constants (`McpProviderContract`)

| Constant | Value |
|---|---|
| `PROTOCOL_VERSION` | `1` |
| `ACTION_MCP_PROVIDER` | `com.rousecontext.action.MCP_PROVIDER` |
| `PERMISSION_BIND_MCP_PROVIDER` | `com.rousecontext.permission.BIND_MCP_PROVIDER` |
| `BIND_PERMISSIONS` | The names a caller may hold: the one above, plus `com.rousecontext.debug.permission.BIND_MCP_PROVIDER` in **debug builds of the library only** (see "Debug builds") |
| `ROUSE_PACKAGE_NAMES` | `com.rousecontext`, `com.rousecontext.debug` |
| `ROUSE_SIGNING_CERT_SHA256` | The pinned Rouse signing certificates (see "Pinned signing certificates") |
| `MAX_RESPONSE_BYTES_CEILING` | 4 MiB (the global cap from #844) |

### Service meta-data

These keys go on the provider's `<service>` element. All of them start with `com.rousecontext.provider.`.

| Key | Form | Required | Meaning |
|---|---|---|---|
| `NAME` | `android:value` (string or `@string`) | yes | Display name |
| `DESCRIPTION` | `android:value` (string or `@string`) | yes | One-paragraph description |
| `ICON` | `android:resource` (`@drawable`/`@mipmap`) | no | Icon. Without it, the app icon is used. |
| `SETTINGS_ACTIVITY` | `android:value`, a fully-qualified class name | no | Exported activity in the provider's package that Rouse can launch |
| `PROTOCOL_VERSION` | `android:value="1"` (integer) | yes | Lets Rouse grey out an incompatible provider without binding it |
| `TOOL_LIMITS` | `android:resource="@array/..."` (`<string-array>`) | no | Items are `"<tool>=<bytes>"`. `"*=<bytes>"` is the default. Rouse clamps every value to the 4 MiB ceiling and shows the limits on the enable screen. |
| `CAPABILITIES` | `android:value`, comma-separated | no | Any of `tools`, `resources`, `prompts`. Defaults to `tools`. |

Tools are listed live over MCP. They are never frozen into meta-data.

## Transport: stdio framing over a socket

Each message is newline-delimited UTF-8 JSON-RPC, one message per line. This is the MCP stdio framing, which the MCP spec says custom byte-stream transports should reuse. `StdioFramedTransport` implements it for both ends of the socket. It is compatible on the wire with the SDK's own stdio transports, and the tests drive it with the SDK's `StdioClientTransport`.

The transport adds what a long-lived app-to-app session needs and the SDK (0.11.1) does not provide:

- **Cancellation.** Each incoming request runs in its own coroutine. A `notifications/cancelled` for request N is read and acted on while N is still running: N's handler is cancelled, and any response it still produces is dropped, as the spec requires. The SDK's `Protocol` handles requests inline and ignores `notifications/cancelled`, so a hung tool would otherwise block the whole session. Honouring cancellation is required of providers. With the library, the only thing a tool handler has to do is stay cancellable.
- **Teardown on EOF, `close()` or parent cancellation.** At end of input, on `close()`, or when the parent scope is cancelled, the transport closes. A reader blocked in `read()` cannot see coroutine cancellation, so closing the streams is what wakes it. That cancels every in-flight handler and closes both streams, so the peer sees EOF too. A line left unterminated at EOF is reported as an error and is not delivered.
- **A size bound.** A line longer than `maxMessageBytes` (32 MiB by default) is reported, and the session closes. Rouse's own 4 MiB response cap (#844) is enforced on the host side. It is a policy, not a framing rule.

## Provider library (`:provider`)

```kotlin
class MyProviderService : McpProviderService() {
    override fun createServer(): Server = Server(...).apply { addTool(...) }
}
```

`McpProviderService` (a `LifecycleService`) does the following:

- answers the bind for `ACTION_MCP_PROVIDER`, and returns null for any other action;
- verifies the caller on every `connect()`;
- takes its own dups of the socket descriptor and releases the one it was handed;
- calls `createServer()` once per connection;
- runs `McpProviderSession.serve()` in `lifecycleScope` on `Dispatchers.IO`;
- shuts the socket down when the session ends, which wakes any blocked read and gives Rouse EOF;
- refuses a `connect()` that arrives after `onDestroy` (Rouse may still hold the binder proxy after an idle unbind): it closes the socket, so Rouse sees EOF, and throws `IllegalStateException`. The session coroutine starts `ATOMIC`, so the descriptors are closed even if the service is destroyed mid-`connect()`;
- cancels every session when the service is destroyed.

If a session fails, it is logged and turned into EOF. It never crashes the provider.

The library depends on the MCP Kotlin SDK (`kotlin-sdk-server`, the same version as the rest of the repo) and not on `:core:mcp`. Its Maven coordinates are `com.rousecontext:provider:1.0.0`, and the major version tracks the protocol version. `publishToMavenLocal` works with no secrets; it builds unsigned.

For a provider app's local runs against **debug** Rouse, `./gradlew :provider:publishToMavenLocal -PproviderDebugLocal=true` publishes the debug variant (debug Rouse key and debug bind permission pinned) as `com.rousecontext:provider:<version>-debug-local` (#936). It is for Maven Local only. With the property set, the build refuses to run unless the whole command line is on an allow-list: the tasks are exactly `publishToMavenLocal` (or `:provider:publishToMavenLocal`) with no task option; there is no `-x`, `-I`/`--init-script`, `--include-build`, `-c`/`--settings-file` or `-b`/`--build-file`; there is no `-p` other than the checkout root and no `-g` other than the default Gradle user home; and the build is not included by another build. As a second layer, it also fails if any publishing task other than the Maven Local ones (a `PublishToMavenRepository`, or a task in the `publishing` group) reaches the task graph. `ci.yml` asserts both layers. The guard catches command-line mistakes and the injection forms listed above. It does not stop anything that controls the JVM or its environment: `GRADLE_USER_HOME` set in the environment (and the `init.d` or `gradle.properties` in it), `org.gradle.jvmargs`/`GRADLE_OPTS`/`JAVA_TOOL_OPTIONS` (e.g. a `-javaagent`), `org.gradle.java.home`, or `--scan` (which applies the Develocity plugin). Nor does it stop code already in `~/.gradle/init.d`, edits to the build or settings files, or a modified Gradle distribution. `-Dmaven.repo.local` can point Maven Local at any directory. An artifact made any of these ways would still say `-debug-local`. `provider-publish.yml` refuses a `-debug-local` version, which covers the CI publish path only.

### Releasing the provider library

`:provider` is the only module this repo publishes. It goes to Maven Central under `com.rousecontext`, through the Central Portal, by `.github/workflows/provider-publish.yml` (#853).

- **Version.** Set `version` in `provider/build.gradle.kts`. The major version tracks `McpProviderContract.PROTOCOL_VERSION`: a protocol bump is a new major, and anything else is a minor or a patch within it.
- **Tag.** Push `provider-v<version>` (for example `provider-v1.0.0`) on the commit to release. This tag name is separate from the app's `v*` release tags, and neither workflow fires on the other's. A manual run (`workflow_dispatch`) must also select a `provider-v*` tag. On a branch it refuses.
- **Gates.** The workflow refuses to publish unless the tag's version equals the Gradle `version`. It then runs the release unit tests and the debug-pin check on the artifacts it is about to upload, and only after that signs them and uploads them with automatic release.
- **Secrets.** `OSSRH_USERNAME` and `OSSRH_TOKEN` hold the Central Portal user token. `OSSRH_GPG_SECRET_KEY` holds the ASCII-armored signing key, and `OSSRH_GPG_SECRET_KEY_PASSWORD` its passphrase. They reach Gradle only as `ORG_GRADLE_PROJECT_*` environment variables (`mavenCentralUsername`, `mavenCentralPassword`, `signingInMemoryKey`, `signingInMemoryKeyPassword`), with `RELEASE_SIGNING_ENABLED=true`.
- **A publish can't be undone.** Maven Central never deletes or replaces a released version. A bad release can only be followed by a new version, so check the version and the tagged commit before pushing the tag. If the run fails after the upload starts, look at the deployment in the Central Portal before re-running.

## Who may bind: the permission, and install order

**Decision.** The provider's `<service>` declares `android:permission="com.rousecontext.permission.BIND_MCP_PROVIDER"`. Rouse defines that permission at `signature` level and requests it with `<uses-permission>`. The provider neither defines it nor requests it. This is the `BIND_NOTIFICATION_LISTENER_SERVICE` pattern, except that the definer is an app rather than the platform. On top of that, the library re-checks the caller inside `connect()` (`CallerPolicy`). The caller is trusted only if all of the following are true:

1. it holds the permission;
2. the permission's defining package is one of `ROUSE_PACKAGE_NAMES`;
3. the permission is defined at `signature` protection;
4. the calling uid *is* that defining package, not just another app signed with the same key;
5. that package is signed by a **pinned Rouse signing certificate** (owner decision on #855, 2026-12-01: pin the keys in addition to the signature permission).

The provider's own uid is always trusted. Its UI and its instrumentation tests depend on that.

**Can a service require a permission another app defines?** Yes. The service's `android:permission` is a plain string, checked when someone binds. PackageManager does not validate it at install time. The sample provider installs on Android 17 (adolin) with nothing on the device defining the permission. On that device, `dumpsys package` shows the service filter with `permission com.rousecontext.permission.BIND_MCP_PROVIDER`.

**Install-order cases.**

- **Provider first, then Rouse.** This is fine and needs no reinstall. Until Rouse is installed, nobody holds the permission, so only the provider's own uid can bind. Once Rouse is installed and defines the permission, Rouse holds it. The check happens at bind time, so it applies immediately.
- **Rouse first, then provider.** This is fine.
- **Rouse uninstalled.** The definition disappears, nobody can bind, and `CallerPolicy` sees no definer and refuses.
- **Permission squatting.** Suppose another app installed *before* Rouse defines `com.rousecontext.permission.BIND_MCP_PROVIDER` itself, at `normal` level or under its own key. It then holds the permission, and Android lets it bind every provider. Rouse could not even be installed afterwards (`INSTALL_FAILED_DUPLICATE_PERMISSION`, since a permission name can belong to only one signer). The manifest requirement alone cannot see this. The `connect()` check refuses because the definer is not a Rouse package. An impostor published under one of the Rouse package names, `com.rousecontext` **or `com.rousecontext.debug`**, with a different key, is refused by the certificate pin. Without the pin it would pass on a device where the real Rouse is not installed. `com.rousecontext.debug` is the easier of the two names to squat, because the project never publishes anything under it. Either impostor also makes the real Rouse uninstallable on that device (`INSTALL_FAILED_DUPLICATE_PERMISSION`).

### Pinned signing certificates

`McpProviderContract.ROUSE_SIGNING_CERT_SHA256` lists the lowercase hex SHA-256 fingerprints of the certificates that may sign Rouse:

| Key | SHA-256 | Source |
|---|---|---|
| Release (FOSS APK, F-Droid, and the Google build's upload key) | `7cc8d2d568eb3d20a5e190e77baa97b3bde80782dd2576f29088a16c4ce47850` | `apksigner verify --print-certs` on the published v1.0.15 `-foss.apk` and `-google.apk` |
| Debug (`com.rousecontext.debug`), **debug builds of the library only** | `66b58631fcbbe06258e4caafca7b5251ea04eb7126901618ba586c9277dc4eb5` | `keytool -list` (read-only) on `.signing/debug.keystore`. It lives in `provider/src/debug/.../VariantPins.kt`. The release variant is empty, so the published artifact trusts only the release and Play keys (owner decision, 2026-12-02). Only `:provider`'s own debug variant pins it, as used by in-repo consumers like `:sample-provider`. Third-party providers consume the published release variant in all their build types, so they accept only release or Play Rouse. CI greps the release AAR and the sources jar for this fingerprint, using the debug AAR as a positive control. |
| Google Play app signing (builds installed from Play) | `331e0482dd6893077fa1bf01d61977b94adf839d7ffc0cce14105a09384703b1` | Play Console > App integrity > App signing. The same page lists the upload key as the release key above. |


**Provider authors testing against debug Rouse.** The published library (`com.rousecontext:provider`) is release-only: Gradle resolves it to the release variant in every one of your build types, so even your debug build refuses a debug-signed Rouse (`com.rousecontext.debug`). To test against debug Rouse, build `:provider` from this repository in its debug variant and depend on that, as `:sample-provider` does with `implementation(project(":provider"))`. Otherwise, test against a release or Play-installed Rouse.

How the library reads and checks the signer:

- **API 28 and up:** it reads `GET_SIGNING_CERTIFICATES` / `SigningInfo`.
  - **Single signer:** the whole proven lineage (`signingCertificateHistory`) is checked, and any pinned entry is enough.
  - **Multiple signers** (`hasMultipleSigners`): every signer must be pinned.
- **Below API 28:** it reads `GET_SIGNATURES`. A single signature must be pinned, or every signature if there are several.

**Rotating a key:**

- A rotation done with an APK Signature Scheme v3 lineage that starts from a pinned key keeps working with no library change, because the pinned key stays in the proven history.
- That same property cuts the other way. A key Rouse has rotated **away from** stays trusted until a library release drops its pin, because the old key still appears in the history of anything it signed. So retiring a compromised key means a library release, and providers then have to adopt it.
- Any other new key needs its fingerprint added to the set and a new release of the provider library. Providers then have to pick that release up before they will accept the re-keyed Rouse.
- This applies to the Play key too, if Google ever rotates it.

### Debug builds: a separate permission name

**Decision (#850).** Each Rouse build defines `<applicationId>.permission.BIND_MCP_PROVIDER`, through the `${applicationId}` manifest placeholder:

| Build | Package | Defines |
|---|---|---|
| Release | `com.rousecontext` | `com.rousecontext.permission.BIND_MCP_PROVIDER` (exactly the published contract) |
| Debug | `com.rousecontext.debug` | `com.rousecontext.debug.permission.BIND_MCP_PROVIDER` |

Release and debug Rouse are signed with different keys, and a permission name can belong to only one signer, so if both defined the release name, whichever was installed second would fail with `INSTALL_FAILED_DUPLICATE_PERMISSION`. That rules out a shared name. The two other options were:

- **Debug defines nothing.** Then nothing on a debug-only device grants a permission a provider could require, so debug Rouse could never bind a provider, and none of the host side could be tested on a device.
- **A separate debug name (chosen).** The release manifest is byte-for-byte what the contract says, the release library accepts only the release name, and the release behaviour is unchanged. The debug name is an addition that exists only in debug builds.

The provider side pairs with this:

- `McpProviderContract.BIND_PERMISSIONS` is the set of names `McpProviderService` accepts. In the **release** library it is just the release name. In the **debug** library it adds the debug name, in `provider/src/debug/.../VariantPins.kt` next to the debug signing pin. CI greps the release AAR and sources jar for the debug name, with the debug AAR as a positive control.
- Each accepted name is judged on its own against the full `CallerPolicy`: the caller must hold that name, and that name must be defined at signature level by a Rouse package that is the caller and is signed by a pinned key.
- A provider's service can require only one permission. `:sample-provider` uses a manifest placeholder: its debug build requires the debug name (it pairs with debug Rouse), its release build the release name. A third-party provider just writes the release name.
- Rouse only discovers services that require the name it defines itself, so release Rouse never lists a provider built for debug Rouse, and the other way round.

The earlier SDK and socket notes that #855 left for this side (no client timeout, no cancel on job cancellation, a blocked read that closing does not wake, `linkToDeath`) are handled in "Rouse host side" below.

## Rouse host side (#850)

The code is in `integrations/src/main/kotlin/com/rousecontext/integrations/external/`. The app wires it in `AppModule`.

### Discovery and enabling

- **Discovery.** `ProviderDiscovery` queries the package manager for services with the action. The app's manifest has a `<queries>` entry for it. A service is listed only if it is exported and requires this build's bind permission. A service that does not require it would be bindable by any app, so it is skipped, the way Android ignores a notification listener without `BIND_NOTIFICATION_LISTENER_SERVICE`. The meta-data is read as follows:
  - `@string` references are resolved in the provider's own resources.
  - `TOOL_LIMITS` items are clamped to the 4 MiB ceiling. Malformed items are ignored. With no `*` entry, the default is the ceiling.
  - `PROTOCOL_VERSION` from the meta-data only greys a provider out. `protocolVersion()` over Binder is the authoritative answer.
- **Enabling** (`ExternalProviderManager.enable`) refuses a provider that is missing, blocklisted, or declares an unsupported version. It also refuses one whose `ext-` id is already held by a different package (a 48-bit hash collision), instead of letting one provider shadow the other. Otherwise it pins the signing identity and stores a record: package, integration id, display name, pin, pause reason, and the client-name choice. The records are one JSON list in Preferences DataStore and hold no secrets.
- **The signing pin** is the SHA-256 of the current signer, read with `GET_SIGNING_CERTIFICATES` / `SigningInfo` on API 28+ and `GET_SIGNATURES` below. With several signers, the pin is all of them, sorted. A single signer still matches if the pinned certificate is in its proven v3 rotation lineage, since that rotation is the developer proving continuity. This is the same rule the library applies to Rouse's keys. Any other change **pauses** the provider: the record is kept with `paused = SIGNING_CHANGED`, the integration leaves the enabled set (so its URL dies), and calls fail with "…was paused because its signing certificate changed. Re-add it…". Enabling again re-pins, and that is the "re-add".
- **When the pin is checked:** at startup, on every package add, replace or remove broadcast while Rouse is running, and before every request to the provider.
- **The blocklist** is checked at enable and before every request. A provider that becomes blocked while bound is torn down. It stays enabled, and its calls fail with "…has been blocked by Rouse Context…". The check is `ProviderBlocklistCheck`, currently `None` (nothing blocked). When #854 merges, the app binds it to `ProviderBlocklist.isBlocked`, with no other change. All current signers and the lineage are checked.
- **Uninstall** removes the record. The integration leaves the enabled set, the secrets sync drops it from the next `/rotate-secret` push (which kills its URL), and its OAuth tokens are revoked.
  - While Rouse runs, the package broadcast triggers this.
  - Otherwise, the startup reconcile catches it. The secrets sync also pushes at startup when the stored secrets and the enabled set disagree about `ext-` ids, so a URL does not stay live until the next unrelated change.

### Integration wiring

An enabled provider is an integration with the id **`ext-<first 12 hex of SHA-256(package)>`**, which is also its URL path. It plugs into the existing plumbing:

- **`ExternalIntegrations`** (in `:api`) is the dynamic counterpart to the fixed `List<McpIntegration>`. `IntegrationProviderRegistry` resolves its paths after the built-ins, `enabledPaths()` includes them, and the registry is not ready until the external records have loaded. Without that last point, a cold-start wake whose only enabled integration is a provider would be dropped.
- **Relay secret.** Each provider gets its own `{adjective}-ext-<hash>` secret. The relay accepts any id, and Rouse's host routing splits the first label at its first hyphen, so the hyphenated id survives. Every `/rotate-secret` push includes the enabled `ext-` ids: the secrets synchronizer, the setup screen, and Settings' "Generate new address". The relay replaces the set wholesale, so leaving them out would kill their URLs.
- **Sessions and audit.** Sessions are keyed by integration and audit rows carry the integration id, so each provider gets its own sessions and its own audit stream with no extra code. The "Third-party" labels in the UI are #851.
- **Live tools.** `McpServerProvider` gained a `configureSession(session)` hook, which runs once per MCP session after the SDK session is created. `ExternalProviderProxy` registers nothing up front. Instead it replaces the session's handlers:
  - `tools/list` is fetched from the provider every time.
  - `tools/call` is forwarded.
  - The client's `notifications/cancelled` cancels the matching forwarded call, which sends `notifications/cancelled` on to the provider. The JSON-RPC id reaches the handler through `McpClientContext.requestId`.
  - When the provider cannot be reached for `tools/list`, the last list seen in this process is served, so the client still sees the tools and a call explains the problem. With no list seen yet, `tools/list` returns a JSON-RPC error with the same explanation.

### Binding and the socket

- **On demand.** Nothing is bound until a request needs the provider. `AndroidProviderLinkFactory` takes these steps:
  1. `bindService(BIND_AUTO_CREATE)` on the explicit component;
  2. `linkToDeath`;
  3. `protocolVersion()`. A version outside the supported range (1..1) is refused **before** `connect()`.
  4. `connect()` with one end of `createSocketPair()`.

  Binder calls run on `Dispatchers.IO`, in their own job: the caller only *awaits* them, for at most 10 s. A binder transaction cannot be interrupted, so a provider whose `protocolVersion()` or `connect()` never returns would otherwise hold the call (and the connection lock) forever. On timeout the service is unbound and the call fails with "…could not be started (it didn't answer)"; if the abandoned transaction ever finishes, its socket is closed.
- **Priority: `BIND_AUTO_CREATE` only, not `BIND_NOT_FOREGROUND`.** While Rouse runs its foreground service, a bound provider shares that priority. `BIND_NOT_FOREGROUND` was tried during review of #856 and reverted. It caps the provider at a background process state, which has two effects. The provider gets background CPU, so heavy tools hit the 30 s cap more often. It may also lose network access under Doze or power-save restrictions, and Doze is exactly when an FCM wake brings Rouse up. Reliable calls matter more than keeping a third-party process from sharing Rouse's priority. The sharing is limited instead by unbinding after 30 s idle, the main reason that timeout is short. A call that throws any exception over Binder (`protocolVersion()`, `connect()`) unbinds and becomes "…could not be started…".
- **Idle unbind.** The socket is closed and the service unbound 30 s after the last call ends.
- **The client.** `ProviderMcpClient` is Rouse's own MCP client over the library's `StdioFramedTransport`. It does not use the SDK `Client`, because SDK 0.11.1's client never fires `RequestOptions.timeout`, sends no cancel when the calling job is cancelled, and hides the JSON-RPC id the host needs to cancel a request itself. This client owns the ids. On a timeout, and on cancellation of the calling coroutine, it sends `notifications/cancelled` for that id. It drops late responses, answers the provider's `ping`, and refuses every other provider-to-client request. Rouse offers no sampling, roots or elicitation. It sends a `progressToken` and routes progress back to the caller.
- **Teardown.**
  - Rouse's socket streams call `Os.shutdown` before closing. Closing a descriptor does not wake a thread blocked in `read()`, but shutting the socket down does, and it gives the provider EOF.
  - EOF, a framing error, or `binderDied` closes the client. Every pending call then fails with a tool error for that provider only, the binding is released, and the next request rebinds. That rebind restarts a crashed provider.
- **Message size.** The host's framing limit is 8 MiB (`HOST_MAX_MESSAGE_BYTES`, twice the response ceiling), lower than the library's 32 MiB default. A response a little over its cap still arrives whole and is refused with a precise per-call error. Anything over 8 MiB is cut off at the framing layer, which resets that provider's connection.

### Hard caps (#844) and errors

Every failure is a tool error (`isError: true`) for that integration only, worded so it is never mistaken for a Rouse failure:

| Situation | What the AI client sees |
|---|---|
| Call runs past **30 s** | "<App> didn't respond within 30 seconds, so Rouse Context cancelled the request." A `notifications/cancelled` is sent. The 30 s covers the **whole** call: waiting for the connection, binding, writing the request and waiting for the reply. A write still blocked at the deadline (a provider that stopped reading its socket) resets that connection, since shutting the socket down is the only way to wake a blocked write. |
| `tools/list` over **20 pages** or **4 MiB in total** | "<App>'s tool list is too large (…), so Rouse Context stopped reading it." Each page is up to 8 MiB, so without a total cap a provider could exhaust Rouse's memory one page at a time. |
| Response over the tool's limit (declared, clamped to **4 MiB**) | "<App> returned N bytes for <tool>, over its L-byte limit…" A cancel is sent for the id. The size is the UTF-8 length of the JSON-encoded `CallToolResult`. |
| One message over 8 MiB | "<App> sent a message over Rouse Context's 8388608-byte limit, so the connection to it was reset." |
| Crash, process death, EOF mid-call | "<App> stopped while handling this request (its app closed or crashed). Try again." |
| Unsupported protocol version | "<App> needs an update to work with this version of Rouse Context…" (or "needs a newer version of Rouse Context" when the provider is ahead). It stays enabled (#843). |
| Blocked / signing changed / not installed | As described under "Discovery and enabling" |
| Client cancels | "<App>: the request was cancelled." The cancel is forwarded to the provider. |

**Same caps as built-ins.** The 30 s and 4 MiB values are `ToolCallCaps` in `:core:mcp`; built-in tools run under them in the routing layer, with the same error sentences. The proxy declares `enforcesCallCaps`, so the routing layer does not wrap its calls a second time, and it reports a timeout or oversize hit (and a provider stopping mid-call) through the `ToolCallObservation` coroutine-context element. That marks the audit row "Cut off" and feeds the integration-health numbers, which also count binder deaths (`onProcessDeath`). See #844 and the 2026-12-05 entry in `docs/ux-decisions.md`.

**Progress** notifications from a provider reach Rouse, but they are not forwarded to the AI client. Rouse's HTTP transport answers each request with a single JSON-RPC response and has no stream to carry them. The 30 s hard cap applies regardless of progress.

### Caller info

A provider learns who is calling only through one namespaced `_meta` key on every `tools/call`:

```json
"_meta": {
  "com.rousecontext/caller": { "client_id": "3f9c…(32 hex)", "client_name": "Claude" },
  "progressToken": 7
}
```

- `client_id` is opaque and per provider: the first 16 bytes of `SHA-256("rouse-provider-caller-v1" ‖ integration id ‖ Rouse's OAuth client id)`, as hex. It is stable for one AI client and one provider. The provider cannot recover the client id from it, and two providers see unrelated ids for the same client.
- `client_name` is the client's registered display name. It is present **only** if the user allowed it for this provider. That toggle is on the enable screen (#851), it is stored in the record, and it defaults to off.
- Nothing else is passed: no bearer token, refresh token, URL, URL secret, hostname or Rouse client id. The client's own `_meta` on the request is not forwarded, so a client cannot impersonate this key.

### User interface (#851)

The screens follow the mockups approved on #845 (final commit 9fc61edb); the decision is logged in `docs/ux-decisions.md`.

- **Add Integration** lists installed providers under "From other apps", each with its launcher icon, name, the "Third-party" chip and its install source ("from F-Droid", "from Google Play", "sideloaded" or "install source unknown", from `PackageManager.getInstallSourceInfo`). A provider whose declared protocol is unsupported is greyed out with "Needs an update"; one on the relay blocklist is greyed out as blocked, with the list's reason when it has one.
- **Enable screen** shows the install source, package, short signing-certificate fingerprint, the "separate app, not part of Rouse Context" statement, the declared response limit (never above 4 MB), what the provider says it does, and the "Share your AI client's name with this app" toggle (off). Enable calls `ExternalProviderManager.enable`, which pins the certificate and checks the blocklist; setup then continues like a built-in's (cert provisioning, secret push, URL screen).
- **Labels:** the chip and app name on the Home card (with install source), the client-approval screen, audit rows (no install source) and audit detail (with install source and "<App> says: …" for the tool's description, when this process has listed the provider's tools). Per-call notifications carry the plain-text "Third-party" sub-text and "<App> · Third-party, <source>" as their body.
- **Manage page:** the header with icon, chip and source; "Update needed" (still enabled, its tools return an error) or "Blocked" cards; the client-name toggle under Privacy; Disable. A provider paused on a signing change shows only the "Signing changed — review again" review, with "Leave paused" or "Disable".

### Debug-only enabling from adb

`DebugProviderReceiver` exists in debug builds only. The enable screen is the user's path; the receiver stays for scripted on-device tests and for `list`, which reports state the UI doesn't show. It requires `android.permission.DUMP`, which the adb shell holds and apps cannot.

```
adb shell am broadcast -a com.rousecontext.debug.PROVIDERS --es op enable \
  --es package com.rousecontext.sampleprovider \
  -n com.rousecontext.debug/com.rousecontext.app.debug.DebugProviderReceiver
```

The ops are `enable` (with an optional `--ez share_client_name true`), `disable` and `list`. Results go to logcat under the tag `DebugProviders`. The log says whether a URL secret exists, never the secret itself.

## Sample provider (`:sample-provider`)

`com.rousecontext.sampleprovider` is a sideloadable debug app, signed with the standard Android debug key (not the Rouse keystores). It is never a dependency of `:app`, and CI checks that the FOSS APK contains none of its classes. Its tools:

| Tool | Behaviour |
|---|---|
| `echo` | Plain text, fast |
| `slow_count` | Takes `seconds` seconds (1 to 60) and sends a progress notification every second |
| `get_image` | Generates a gradient bitmap and returns it as PNG `ImageContent` |
| `read_big_text` | Reads an `offset`/`length` range (at most 1,000,000 chars) from a generated ~11 MB document. Returns JSON. |
| `fail` | Returns a tool error (`isError = true`) |
| `hang` | Never returns, and finishes as soon as it is cancelled |
| `oversize` | Returns 5 MiB of text, over Rouse's 4 MiB cap |
| `crash` | Kills its own process mid-call |

The launcher activity explains what the app is. It is also the declared `SETTINGS_ACTIVITY`.

## Tests

- `:provider`, JVM:
  - `StdioFramedTransportTest` covers framing, one-byte reads, CRLF, malformed lines, EOF, unterminated tails, the size limit, concurrent dispatch, cancellation with the late response dropped, and EOF cancelling in-flight work.
  - `McpProviderSessionTest` runs the SDK stdio client over real loopback sockets: round trip, 3 MB and 8 MB messages, client cancel, and EOF teardown.
  - `CallerPolicyTest` covers the squatting and install-order cases.
- `:provider`, Robolectric: `McpProviderServiceTest` covers the action filter, the protocol version, and rejection of an untrusted uid.
- `:sample-provider`, JVM: `SampleToolsTest` runs every tool through the real session path.
- `:sample-provider`, Robolectric: `SampleProviderManifestTest` checks that the service is discoverable by action, requires the permission, and carries the meta-data.
- `:sample-provider`, instrumented: `SampleProviderConnectTest` binds the real service, calls `connect()` with a real `createSocketPair()` end, and calls tools (including the 5 MiB one) with the SDK client. It needs a device, so CI builds it but does not run it.
- Host side (#850), JVM, in `:integrations`, over real loopback sockets against the library's `McpProviderSession`:
  - `ExternalProviderConnectionTest` covers on-demand binding, the caller `_meta`, progress, the timeout with its cancel, caller cancellation, the per-tool and 4 MiB caps, the 8 MiB framing reset (and that 8 MiB is the default), the `tools/list` page and total-size caps, a provider that stops reading (blocked write), a connect that never finishes, an outer timeout not being swallowed, crash and rebind, unsupported version, a blocklist hit while bound, idle unbind (including a multi-threaded race against it) and concurrent calls. `RawProvider` plays the misbehaving providers.
  - `AndroidProviderLinkFactoryTest` (Robolectric) drives the real binder handshake against a stub `IMcpProvider`: a version outside the range is refused before `connect()`, and a `protocolVersion()` that never returns fails on time and unbinds.
  - `ExternalProviderRoutingTest` goes through Rouse's real MCP HTTP routing: the live tool list, the opaque id, the name only when allowed, a client cancel reaching the provider, crash isolation, and "needs an update".
  - `ExternalProviderManagerTest` covers enable and the pin, blocked or unsupported refusals, a signing change pausing the provider and a re-add re-pinning it, v3 rotation, uninstall, and the startup reconcile.
- Host side, other modules: `SessionHookTest` (`:core:mcp`), plus external-id cases in `IntegrationSecretsSynchronizerTest` (`:work`) and `IntegrationProviderRegistryTest` (`:app`).
- Host side, instrumented (needs the debug sample provider installed; CI builds these and does not run them):
  - `:app` `SampleProviderDeviceTest`: debug Rouse against the installed sample provider, across processes, with every tool. Its `connect()` passing is CallerPolicy admitting Rouse on a real device.
  - `:app` `InProcessSocketPairTest`: a real `createSocketPair()` with an in-process provider session.
  - `:provider` `ForeignCallerRefusedTest`: the library's own test APK, a separate non-Rouse app, is denied the signature permission and cannot bind the sample.
