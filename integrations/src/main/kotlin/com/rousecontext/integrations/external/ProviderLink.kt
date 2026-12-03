package com.rousecontext.integrations.external

import java.io.InputStream
import java.io.OutputStream

/**
 * One live, connected provider: the bound service plus Rouse's end of the
 * socket handed over by `connect()`. The protocol version has already been
 * checked by the time a link exists.
 */
interface ProviderLink {
    /** Rouse's end of the socket. `close()` must wake a reader blocked in `read()`. */
    val input: InputStream
    val output: OutputStream

    /** Runs [block] once if the provider's process dies (`linkToDeath`). */
    fun onDeath(block: () -> Unit)

    /** Shuts the socket down, closes it and unbinds. Idempotent. */
    fun close()
}

/**
 * Opens a [ProviderLink]: bind, `protocolVersion()`, then `connect()`.
 *
 * Throws a [ProviderException] the AI client can be shown:
 * [ProviderException.UnsupportedProtocol] when the version is outside
 * [ExternalProviderPolicy.SUPPORTED_PROTOCOL_VERSIONS] (connect is then never
 * called), and [ProviderException.StartFailed] or
 * [ProviderException.NotInstalled] otherwise.
 */
fun interface ProviderLinkFactory {
    suspend fun open(): ProviderLink
}
