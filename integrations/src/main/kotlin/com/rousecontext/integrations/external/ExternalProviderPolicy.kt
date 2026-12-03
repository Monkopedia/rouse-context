package com.rousecontext.integrations.external

import com.rousecontext.provider.McpProviderContract

/**
 * Rouse's host-side policy for third-party MCP providers (#850, budgets from
 * #844). These are hard caps: going over one ends that call with a tool error
 * for that integration only.
 */
object ExternalProviderPolicy {

    /** Provider protocol versions this build of Rouse speaks. */
    val SUPPORTED_PROTOCOL_VERSIONS: IntRange = 1..McpProviderContract.PROTOCOL_VERSION

    /** Hard per-call timeout (#844). On expiry Rouse sends `notifications/cancelled`. */
    const val CALL_TIMEOUT_MS: Long = 30_000L

    /**
     * Upper bound on any single framed message from a provider. Lower than the
     * library's 32 MiB default: twice the 4 MiB response ceiling, so a response
     * a little over its cap still arrives whole and is refused with a precise
     * per-call error, while anything far larger is cut off at the framing layer
     * (which resets that provider's connection) before it can pressure the heap.
     */
    const val HOST_MAX_MESSAGE_BYTES: Int = 2 * McpProviderContract.MAX_RESPONSE_BYTES_CEILING

    /** Unbind a provider after this long with no call in flight. */
    const val IDLE_UNBIND_MS: Long = 60_000L

    /** How long a bind plus the `initialize` handshake may take. */
    const val CONNECT_TIMEOUT_MS: Long = 10_000L

    /**
     * The namespaced `_meta` key Rouse sets on every request to a provider. Its
     * value is a [CallerInfo]-shaped object: an opaque per-client id, plus the
     * client's display name only when the user allowed it. Never tokens, URLs
     * or secrets. See docs/design/third-party-providers.md, "Caller info".
     */
    const val CALLER_META_KEY: String = "com.rousecontext/caller"

    /** Prefix of every external integration id (and URL path). */
    const val INTEGRATION_ID_PREFIX: String = "ext-"
}
