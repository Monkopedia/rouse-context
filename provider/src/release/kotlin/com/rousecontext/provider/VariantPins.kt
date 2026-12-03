package com.rousecontext.provider

/**
 * RELEASE (published) builds of the library: no extra pins. Only the release
 * and Play app-signing keys in [McpProviderContract] are trusted. The debug
 * variant's copy of this object adds the Rouse debug key.
 */
internal object VariantPins {
    val EXTRA_SIGNING_CERT_SHA256: Set<String> = emptySet()

    /** No extra bind permission: only [McpProviderContract.PERMISSION_BIND_MCP_PROVIDER]. */
    val EXTRA_BIND_PERMISSIONS: Set<String> = emptySet()
}
