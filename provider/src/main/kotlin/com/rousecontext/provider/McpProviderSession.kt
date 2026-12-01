package com.rousecontext.provider

import io.modelcontextprotocol.kotlin.sdk.server.Server
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Runs one MCP session for [server] over a byte-stream pair using the stdio
 * framing ([StdioFramedTransport]).
 *
 * Suspends until the session ends: the peer closes its end (EOF), the
 * transport fails, or the calling coroutine is cancelled. On return both
 * streams are closed and every in-flight tool call has been cancelled.
 *
 * [McpProviderService] calls this for each `connect()`; it is public so a
 * provider with its own service plumbing, and tests, can drive the exact same
 * path.
 */
object McpProviderSession {
    suspend fun serve(
        server: Server,
        input: InputStream,
        output: OutputStream,
        maxMessageBytes: Int = StdioFramedTransport.DEFAULT_MAX_MESSAGE_BYTES
    ) {
        coroutineScope {
            val transport = StdioFramedTransport(input, output, this, maxMessageBytes)
            try {
                server.createSession(transport)
                transport.awaitClosed()
            } finally {
                withContext(NonCancellable) { transport.close() }
            }
        }
    }
}
