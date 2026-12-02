# Third-party MCP providers

Status: the contract and the provider-side library are in place (#849). The Rouse host side (discovery, enable flow, binding, budgets) is #850 and later. The owner's design and decisions are on #843; the integration health budgets are on #844.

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

The library depends on the MCP Kotlin SDK (`kotlin-sdk-server`, the same version as the rest of the repo) and not on `:core:mcp`. Its Maven coordinates are `com.rousecontext:provider:1.0.0`, and the major version tracks the protocol version. The POM metadata is set up, so `publishToMavenLocal` works. Publishing to Maven Central is #853.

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

**Notes for the host side (#850).**

- Rouse must both define the permission (`<permission android:protectionLevel="signature">`) and request it (`<uses-permission>`). It needs a `<queries>` entry for the action on Android 11+.
- **Release and debug Rouse cannot both define the permission** if they are signed with different keys. Whichever is installed second fails with `INSTALL_FAILED_DUPLICATE_PERMISSION`. adolin currently has both `com.rousecontext` and `com.rousecontext.debug` installed, so #850 has to decide how the debug build handles this before it adds the `<permission>` element.
- SDK 0.11.1 client quirks found while testing:
  - `RequestOptions.timeout` did not fire.
  - Cancelling the calling `Job` does **not** send `notifications/cancelled`. Only a `withTimeout` around the call does.
  - The host should send `notifications/cancelled` itself, on client cancel and on its per-call timeout.
- The SDK client's reader blocks in `read()`, and closing the descriptor does not wake it. Call `Os.shutdown(fd, SHUT_RDWR)` on Rouse's end before closing the client. The instrumented test does exactly that.
- Use `linkToDeath` on the binder for provider-process death. A crash mid-call shows up as EOF on the socket (the sample's `crash` tool) and must become a tool error for that integration only.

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
