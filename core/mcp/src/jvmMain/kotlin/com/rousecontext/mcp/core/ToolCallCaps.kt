package com.rousecontext.mcp.core

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The hard caps every `tools/call` runs under, built-in and third-party alike
 * (#844, approved 2026-12-05). Going over one ends that call with a tool error
 * to the AI client and marks its audit entry; nothing else is affected.
 *
 * [McpRoutes] enforces them for built-in providers. A provider that enforces
 * them itself ([McpServerProvider.enforcesCallCaps], the third-party proxy
 * from #856, which must also send the provider a cancel) uses the same values
 * and messages and reports a hit through [ToolCallObservation].
 */
data class ToolCallCaps(
    val timeoutMs: Long = TIMEOUT_MS,
    val maxResponseBytes: Int = MAX_RESPONSE_BYTES
) {
    companion object {
        /** Hard per-call timeout: 30 s. */
        const val TIMEOUT_MS: Long = 30_000L

        /**
         * Hard response cap: 4 MiB, in UTF-8 bytes of the JSON that would cross
         * the wire. Matches the provider library's ceiling
         * (`McpProviderContract.MAX_RESPONSE_BYTES_CEILING`).
         */
        const val MAX_RESPONSE_BYTES: Int = 4 * 1024 * 1024

        private const val MILLIS_PER_SECOND = 1000L

        /** The tool error the AI client sees for a call cut off at [timeoutMs]. */
        fun timeoutMessage(integrationName: String, timeoutMs: Long): String =
            "$integrationName didn't respond within ${timeoutMs / MILLIS_PER_SECOND} seconds, " +
                "so Rouse Context cancelled the request."

        /** The tool error the AI client sees for a response over [limit] bytes. */
        fun responseTooLargeMessage(
            integrationName: String,
            tool: String,
            size: Int,
            limit: Int
        ): String =
            "$integrationName returned $size bytes for $tool, over its $limit-byte limit, " +
                "so Rouse Context discarded the response."
    }
}

/** Which hard cap a call hit. Persisted by name in the audit log. */
enum class CapHit {
    /** The call ran past [ToolCallCaps.timeoutMs] and was cancelled. */
    TIMEOUT,

    /** The response was over the size cap and was discarded. */
    RESPONSE_TOO_LARGE
}

/**
 * Per-call scratchpad in the coroutine context of a `tools/call` dispatch, so
 * a provider that enforces its own caps (or talks to another process) can tell
 * the routing layer what happened. Read once the call returns, for the audit
 * event and the integration-health numbers.
 */
class ToolCallObservation : AbstractCoroutineContextElement(Key) {
    /** Set when the call hit a hard cap. */
    @Volatile
    var capHit: CapHit? = null

    /** Set when a third-party provider's process stopped while handling the call. */
    @Volatile
    var providerStopped: Boolean = false

    companion object Key : CoroutineContext.Key<ToolCallObservation>
}
