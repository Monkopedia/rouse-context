package com.rousecontext.integrations.external

import java.io.IOException
import java.security.MessageDigest

/** Integration ids for third-party providers: `ext-<short hash of package>`. */
object ExternalIntegrationIds {
    private const val HASH_BYTES = 6

    fun forPackage(packageName: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(packageName.toByteArray())
        return ExternalProviderPolicy.INTEGRATION_ID_PREFIX +
            digest.take(HASH_BYTES).joinToString("") { "%02x".format(it) }
    }

    fun isExternal(integrationId: String): Boolean =
        integrationId.startsWith(ExternalProviderPolicy.INTEGRATION_ID_PREFIX)
}

/**
 * Why a provider could not be reached or used. Every subtype carries the
 * sentence the AI client sees as the tool error, naming the provider so it is
 * never mistaken for a Rouse failure.
 */
sealed class ProviderException(message: String, cause: Throwable? = null) :
    IOException(message, cause) {

    /** The provider speaks a protocol version this Rouse does not. */
    class UnsupportedProtocol(val providerName: String, val version: Int) :
        ProviderException(
            if (version > ExternalProviderPolicy.SUPPORTED_PROTOCOL_VERSIONS.last) {
                "$providerName needs a newer version of Rouse Context (it uses provider " +
                    "protocol $version). Update Rouse Context to use it."
            } else {
                "$providerName needs an update to work with this version of Rouse Context " +
                    "(it uses provider protocol $version). Update $providerName to use it."
            }
        )

    /** The provider's signing certificate is on the relay-served blocklist. */
    class Blocked(providerName: String) :
        ProviderException(
            "$providerName has been blocked by Rouse Context and can't be used."
        )

    /** The provider's signing certificate no longer matches the one pinned at enable. */
    class SigningChanged(providerName: String) :
        ProviderException(
            "$providerName was paused because its signing certificate changed. " +
                "Re-add it in Rouse Context to keep using it."
        )

    /** The provider is not installed (any more), or exposes no provider service. */
    class NotInstalled(providerName: String) :
        ProviderException(
            "$providerName is not installed."
        )

    /** Binding, the version check or `connect()` failed. */
    class StartFailed(providerName: String, reason: String, cause: Throwable? = null) :
        ProviderException("$providerName could not be started ($reason).", cause)

    /** The provider's process died or closed the connection mid-call. */
    class Stopped(providerName: String, cause: Throwable? = null) :
        ProviderException(
            "$providerName stopped while handling this request (its app closed or crashed). " +
                "Try again.",
            cause
        )

    /** The call hit Rouse's per-call timeout; a cancel was sent to the provider. */
    class TimedOut(providerName: String, timeoutMs: Long, cause: Throwable? = null) :
        ProviderException(
            "$providerName didn't respond within ${timeoutMs / MILLIS_PER_SECOND} seconds, " +
                "so Rouse Context cancelled the request.",
            cause
        )

    /** The response was over the tool's limit; it was discarded and a cancel sent. */
    class ResponseTooLarge(providerName: String, tool: String, size: Int, limit: Int) :
        ProviderException(
            "$providerName returned $size bytes for $tool, over its $limit-byte limit, " +
                "so Rouse Context discarded the response."
        )

    /**
     * The provider sent one message over [ExternalProviderPolicy.HOST_MAX_MESSAGE_BYTES].
     * The framing layer refuses to buffer it, so the whole connection is reset.
     */
    class MessageTooLarge(providerName: String, limit: Int) :
        ProviderException(
            "$providerName sent a message over Rouse Context's $limit-byte limit, " +
                "so the connection to it was reset."
        )

    /** The provider's `tools/list` went over the page or total-size cap. */
    class ToolListTooLarge(providerName: String, detail: String) :
        ProviderException(
            "$providerName's tool list is too large ($detail), so Rouse Context stopped reading it."
        )

    /** The provider answered with something that is not valid MCP. */
    class ProtocolError(providerName: String, detail: String) :
        ProviderException(
            "$providerName sent an invalid response ($detail)."
        )

    private companion object {
        const val MILLIS_PER_SECOND = 1000L
    }
}
