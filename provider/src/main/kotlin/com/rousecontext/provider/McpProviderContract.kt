package com.rousecontext.provider

/**
 * The constants of the Rouse Context third-party MCP provider contract.
 *
 * Shared by the provider side (this library's [McpProviderService]) and the
 * Rouse host side, so the two can never disagree about a name. Every value here
 * is part of a published cross-app contract: changing one breaks every installed
 * provider. Add, never rename. See `docs/design/third-party-providers.md`.
 */
object McpProviderContract {

    /**
     * The provider protocol version this library speaks. A single integer; Rouse
     * supports a range and greys out providers outside it. The library's Maven
     * major version tracks it.
     */
    const val PROTOCOL_VERSION: Int = 1

    /** Intent action a provider's bound service declares in its intent filter. */
    const val ACTION_MCP_PROVIDER: String = "com.rousecontext.action.MCP_PROVIDER"

    /**
     * The permission a provider's service must require
     * (`android:permission` on the `<service>`).
     *
     * Rouse Context DEFINES it at `signature` protection level, so only Rouse can
     * hold it and therefore only Rouse can bind. Providers do not define it and
     * do not request it. See [McpProviderService] for the connect-time check
     * that backs this up against install-order permission squatting.
     */
    const val PERMISSION_BIND_MCP_PROVIDER: String =
        "com.rousecontext.permission.BIND_MCP_PROVIDER"

    /**
     * Every bind-permission name a caller may hold to be accepted: the release
     * name [PERMISSION_BIND_MCP_PROVIDER], plus, in DEBUG builds of this library
     * only, the name debug Rouse defines (see `src/debug/.../VariantPins.kt`;
     * the published artifact never contains it). Release and debug
     * Rouse are signed with different keys and cannot both define one name.
     * Each accepted name is checked independently against the full
     * [CallerPolicy] (Rouse definer, signature level, pinned certificate).
     */
    val BIND_PERMISSIONS: Set<String> =
        setOf(PERMISSION_BIND_MCP_PROVIDER) + VariantPins.EXTRA_BIND_PERMISSIONS

    /**
     * Package names of Rouse Context builds allowed to define
     * [PERMISSION_BIND_MCP_PROVIDER] and call [IMcpProvider.connect]: the release
     * app and its debug variant (`applicationIdSuffix = ".debug"`).
     */
    val ROUSE_PACKAGE_NAMES: Set<String> = setOf("com.rousecontext", "com.rousecontext.debug")

    /**
     * SHA-256 of the certificate that signs Rouse Context release builds: the
     * GitHub/F-Droid FOSS APK and the Google build's upload key. Verified with
     * `apksigner verify --print-certs` on the published v1.0.15 APKs.
     */
    const val ROUSE_RELEASE_CERT_SHA256: String =
        "7cc8d2d568eb3d20a5e190e77baa97b3bde80782dd2576f29088a16c4ce47850"

    /**
     * SHA-256 of Google Play's app-signing certificate for `com.rousecontext`:
     * builds installed from Play are re-signed with it, not the upload key.
     * From Play Console > App integrity > App signing (the owner, 2026-12-01),
     * cross-checked there against the upload key, which is
     * [ROUSE_RELEASE_CERT_SHA256].
     */
    const val ROUSE_PLAY_APP_SIGNING_CERT_SHA256: String =
        "331e0482dd6893077fa1bf01d61977b94adf839d7ffc0cce14105a09384703b1"

    /**
     * Rouse's pinned signing certificates (lowercase hex SHA-256): the release
     * and Play app-signing keys, plus, in DEBUG builds of this library only, the
     * Rouse debug key (see `src/debug/.../VariantPins.kt`; the published release
     * artifact never contains it). A caller of
     * [IMcpProvider.connect] must be signed by one of these, in addition to
     * holding [PERMISSION_BIND_MCP_PROVIDER]. Rotating a Rouse key WITHOUT a v3
     * signing lineage from a pinned key requires a new library release; see
     * docs/design/third-party-providers.md.
     */
    val ROUSE_SIGNING_CERT_SHA256: Set<String> = setOf(
        ROUSE_RELEASE_CERT_SHA256,
        ROUSE_PLAY_APP_SIGNING_CERT_SHA256
    ) + VariantPins.EXTRA_SIGNING_CERT_SHA256

    // ---- <meta-data> keys on the provider's <service> element ----

    private const val META_PREFIX = "com.rousecontext.provider."

    /** Display name. String or `@string` resource. Required. */
    const val META_NAME: String = META_PREFIX + "NAME"

    /** One-paragraph description. String or `@string` resource. Required. */
    const val META_DESCRIPTION: String = META_PREFIX + "DESCRIPTION"

    /**
     * Icon, as `android:resource="@drawable/..."` (or `@mipmap/...`). Optional;
     * Rouse falls back to the app's icon.
     */
    const val META_ICON: String = META_PREFIX + "ICON"

    /**
     * Fully-qualified class name of an activity in the provider's package that
     * Rouse may launch as the provider's settings screen. Must be exported.
     * Optional.
     */
    const val META_SETTINGS_ACTIVITY: String = META_PREFIX + "SETTINGS_ACTIVITY"

    /**
     * Protocol version, as `android:value="1"` (an integer). Required. Lets Rouse
     * grey out an incompatible provider without binding it; [IMcpProvider.protocolVersion]
     * is the authoritative answer once bound.
     */
    const val META_PROTOCOL_VERSION: String = META_PREFIX + "PROTOCOL_VERSION"

    /**
     * Per-tool response size limits, as `android:resource="@array/..."` pointing
     * at a `<string-array>` whose items are `"<tool name>=<bytes>"`. The item
     * `"*=<bytes>"` sets the default for every other tool. Optional. Rouse clamps
     * every value to its global ceiling ([MAX_RESPONSE_BYTES_CEILING]) and shows
     * the limits on the enable screen.
     */
    const val META_TOOL_LIMITS: String = META_PREFIX + "TOOL_LIMITS"

    /** The tool name used for the default entry in [META_TOOL_LIMITS]. */
    const val TOOL_LIMITS_DEFAULT_KEY: String = "*"

    /**
     * Supported MCP capabilities, as a comma-separated string of
     * [CAPABILITY_TOOLS], [CAPABILITY_RESOURCES] and [CAPABILITY_PROMPTS].
     * Optional; defaults to [CAPABILITY_TOOLS]. Tools themselves are listed live
     * over MCP, never frozen into meta-data.
     */
    const val META_CAPABILITIES: String = META_PREFIX + "CAPABILITIES"

    const val CAPABILITY_TOOLS: String = "tools"
    const val CAPABILITY_RESOURCES: String = "resources"
    const val CAPABILITY_PROMPTS: String = "prompts"

    /**
     * Rouse's global per-response ceiling (#844). A provider may declare a lower
     * limit, never a higher one.
     */
    const val MAX_RESPONSE_BYTES_CEILING: Int = 4 * 1024 * 1024
}
