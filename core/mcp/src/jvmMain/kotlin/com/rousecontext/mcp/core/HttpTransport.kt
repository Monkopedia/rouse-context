package com.rousecontext.mcp.core

import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * A Transport implementation for HTTP Streamable MCP.
 *
 * Each HTTP POST delivers a JSON-RPC request via [handleRequest], which feeds it
 * to the SDK Server's message handler. The server's response is captured and
 * returned to the HTTP handler.
 *
 * This transport is long-lived per integration, persisting across HTTP requests.
 * The SDK Server is connected once and processes all subsequent requests.
 *
 * Several HTTP requests on one session can be in flight at once, so each
 * response is matched to its request by JSON-RPC id: [handleRequest] registers
 * a pending slot under the request's id and [send] completes the slot whose id
 * the response carries. Server-initiated messages (notifications, requests)
 * are not answers to anything and are dropped here. See issue #782.
 *
 * Open so `core:mcp` tests can substitute a subclass through
 * [McpRoutes.transportFactory] and observe the session close paths — see
 * issue #571.
 */
internal open class HttpTransport(private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS) :
    Transport {

    private var messageHandler: (suspend (JSONRPCMessage) -> Unit)? = null
    private var closeHandler: (() -> Unit)? = null
    private var errorHandler: ((Throwable) -> Unit)? = null

    /** In-flight requests awaiting a response, keyed by JSON-RPC request id. */
    private val pending = ConcurrentHashMap<RequestId, CompletableDeferred<JSONRPCMessage>>()

    override suspend fun start() {
        // Nothing to do -- messages arrive via handleRequest
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        val id = when (message) {
            is JSONRPCResponse -> message.id
            is JSONRPCError -> message.id
            // Server-initiated notifications/requests answer no client request.
            else -> return
        }
        // No slot means the caller already timed out or went away: drop it.
        pending[id]?.complete(message)
    }

    override suspend fun close() {
        closeHandler?.invoke()
    }

    override fun onClose(block: () -> Unit) {
        closeHandler = block
    }

    override fun onError(block: (Throwable) -> Unit) {
        errorHandler = block
    }

    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
        messageHandler = block
    }

    /**
     * Handles an incoming HTTP JSON-RPC request. Feeds the message to the SDK Server
     * and returns the response carrying the same request id.
     *
     * Safe to call concurrently for one transport: each call waits only for the
     * response to its own request id, and a timeout or cancellation of one call
     * removes only its own pending slot.
     *
     * @throws IllegalArgumentException if [request] is not a [JSONRPCRequest]
     *   (it has no id to correlate a response with). The message is still
     *   delivered to the server first.
     * @throws IllegalStateException if a request with the same id is already in
     *   flight on this transport. The duplicate is NOT delivered to the server,
     *   whose answer to it would be indistinguishable from the original's.
     * @throws TimeoutCancellationException if the SDK server
     *   does not respond within [requestTimeoutMs].
     */
    suspend fun handleRequest(request: JSONRPCMessage): JSONRPCMessage {
        val handler = checkNotNull(messageHandler) {
            "Transport not started: no message handler"
        }

        if (request !is JSONRPCRequest) {
            handler(request)
            throw IllegalArgumentException(
                "Expected a JSON-RPC request with an id, got ${request::class.simpleName}"
            )
        }

        val id = request.id
        val deferred = CompletableDeferred<JSONRPCMessage>()
        check(pending.putIfAbsent(id, deferred) == null) {
            "A request with id $id is already in flight on this session"
        }

        try {
            try {
                handler(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deferred.completeExceptionally(e)
            }

            return withTimeout(requestTimeoutMs) {
                deferred.await()
            }
        } finally {
            // Only ever our own slot: a later request may reuse the id.
            pending.remove(id, deferred)
        }
    }

    /**
     * Handles an incoming JSON-RPC notification (no response expected).
     * Feeds the message to the SDK Server without waiting for a response.
     */
    suspend fun handleNotification(notification: JSONRPCMessage) {
        val handler = messageHandler ?: return
        handler(notification)
    }

    companion object {
        /** Timeout for SDK server to produce a response (30 seconds). */
        const val REQUEST_TIMEOUT_MS = 30_000L
    }
}
