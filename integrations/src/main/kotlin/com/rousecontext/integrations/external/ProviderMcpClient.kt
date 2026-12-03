package com.rousecontext.integrations.external

import com.rousecontext.provider.StdioFramedTransport
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_PROTOCOL_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.RequestResult
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Rouse's MCP client for one provider socket.
 *
 * It runs over the library's [StdioFramedTransport] (the MCP stdio framing),
 * but deliberately not over the SDK `Client`: SDK 0.11.1's client neither fires
 * `RequestOptions.timeout` nor sends `notifications/cancelled` when the calling
 * job is cancelled, and it hides the JSON-RPC id the host needs to cancel a
 * request itself (#855). This client owns the ids, so:
 *
 * - every request has a hard timeout, and on expiry `notifications/cancelled`
 *   is sent for exactly that id;
 * - cancelling the calling coroutine also sends `notifications/cancelled`;
 * - a response arriving after its request was abandoned is dropped;
 * - EOF (or [close]) fails every pending request at once.
 *
 * The streams' `close()` must wake a reader blocked in `read()`. For a socket
 * that means shutting it down first (`Os.shutdown`), which is what
 * [AndroidProviderLinkFactory]'s streams do.
 */
class ProviderMcpClient(
    input: InputStream,
    output: OutputStream,
    private val scope: CoroutineScope,
    maxMessageBytes: Int = ExternalProviderPolicy.HOST_MAX_MESSAGE_BYTES
) {
    /** The provider's answer to one request. */
    sealed interface Outcome {
        data class Result(val result: RequestResult) : Outcome
        data class Error(val error: RPCError) : Outcome
    }

    /** A finished request: the [Outcome] plus the id, so a caller can still cancel it. */
    data class Response(val id: RequestId, val outcome: Outcome)

    /** The request ran past its timeout; a cancel has been sent. */
    class RequestTimeoutException : IOException("request timed out")

    /** The connection is closed; [cause] says why, when known. */
    class ConnectionClosedException(cause: Throwable?) : IOException("connection closed", cause)

    private val transport = StdioFramedTransport(input, output, scope, maxMessageBytes)
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<RequestId, CompletableDeferred<Outcome>>()
    private val progressHandlers =
        ConcurrentHashMap<RequestId, (ProgressNotificationParams) -> Unit>()
    private val closed = CompletableDeferred<Unit>()

    @Volatile
    private var failure: Throwable? = null

    val isClosed: Boolean get() = closed.isCompleted

    /** Why the connection closed: a framing or I/O error, or null for a clean EOF. */
    val closeCause: Throwable? get() = failure

    suspend fun start() {
        transport.onMessage { handle(it) }
        transport.onError { error -> if (failure == null) failure = error }
        transport.onClose { onClosed() }
        transport.start()
    }

    /** The MCP `initialize` handshake, then `notifications/initialized`. */
    suspend fun initialize(clientVersion: String, timeoutMs: Long) {
        val params = buildJsonObject {
            put("protocolVersion", LATEST_PROTOCOL_VERSION)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") {
                put("name", "Rouse Context")
                put("version", clientVersion)
            }
        }
        val response = request("initialize", params, timeoutMs)
        if (response.outcome is Outcome.Error) {
            throw IOException("initialize failed: ${response.outcome.error.message}")
        }
        val initialized = JSONRPCNotification("notifications/initialized", JsonObject(emptyMap()))
        if (!sendBounded(initialized, timeoutMs)) throw RequestTimeoutException()
    }

    /**
     * Sends [method] and waits for the answer, all within [timeoutMs]: the
     * deadline covers writing the request (a provider that stops reading would
     * otherwise block the socket write forever) as well as waiting for the
     * reply. When [onProgress] is set, a `progressToken` (the request id) is
     * added to the request's `_meta` and the provider's progress notifications
     * are routed to it. Any `_meta` already in [params] is kept.
     *
     * A write that is still blocked at the deadline resets the connection:
     * shutting the socket down is the only thing that wakes a blocked write.
     *
     * @throws RequestTimeoutException on timeout, after sending a cancel
     * @throws ConnectionClosedException if the connection is or becomes closed
     */
    // Each throw is a distinct, documented outcome callers map to a tool error.
    @Suppress("ThrowsCount")
    suspend fun request(
        method: String,
        params: JsonObject,
        timeoutMs: Long,
        onProgress: ((ProgressNotificationParams) -> Unit)? = null
    ): Response {
        val deadline = System.nanoTime() + timeoutMs * NANOS_PER_MILLI
        val id = RequestId(nextId.getAndIncrement())
        val answer = CompletableDeferred<Outcome>()
        pending[id] = answer
        if (onProgress != null) progressHandlers[id] = onProgress
        try {
            if (isClosed) throw ConnectionClosedException(failure)
            val withToken = if (onProgress != null) params.withProgressToken(id) else params
            val request = JSONRPCRequest(id = id, method = method, params = withToken)
            if (!sendBounded(request, timeoutMs)) throw RequestTimeoutException()
            // withTimeoutOrNull (not withTimeout + catch) so an OUTER
            // cancellation, including an outer timeout, propagates untouched.
            val outcome = withTimeoutOrNull(remainingMs(deadline)) { answer.await() }
            if (outcome == null) {
                cancel(id, "timeout")
                throw RequestTimeoutException()
            }
            return Response(id, outcome)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { cancel(id, "cancelled by the client") }
            throw e
        } finally {
            pending.remove(id)
            progressHandlers.remove(id)
        }
    }

    /**
     * Sends `notifications/cancelled` for [id]. Best effort, and bounded: a
     * closed connection has nothing left to cancel, and a provider that is not
     * reading gets its connection reset instead.
     */
    suspend fun cancel(id: RequestId, reason: String) {
        if (isClosed) return
        val params = buildJsonObject {
            put("requestId", McpJson.encodeToJsonElement(RequestId.serializer(), id))
            put("reason", reason)
        }
        try {
            sendBounded(
                JSONRPCNotification("notifications/cancelled", params),
                CANCEL_SEND_TIMEOUT_MS
            )
        } catch (_: ConnectionClosedException) {
            // Closed in the meantime: the provider's session is gone anyway.
        }
    }

    /**
     * Writes [message], giving up after [timeoutMs]. A socket write blocked in
     * the kernel cannot be cancelled, so a watchdog closes the transport at the
     * deadline (the streams shut the socket down, which fails the write).
     *
     * @return false if the deadline passed (the connection is then closed)
     * @throws ConnectionClosedException if the connection closed for another reason
     */
    private suspend fun sendBounded(message: JSONRPCMessage, timeoutMs: Long): Boolean {
        val timedOut = AtomicBoolean(false)
        val watchdog = scope.launch {
            delay(timeoutMs)
            timedOut.set(true)
            transport.close()
        }
        try {
            transport.send(message)
            return !timedOut.get()
        } catch (e: IOException) {
            if (timedOut.get()) return false
            throw ConnectionClosedException(failure ?: e)
        } finally {
            watchdog.cancel()
        }
    }

    private fun remainingMs(deadline: Long): Long =
        ((deadline - System.nanoTime()) / NANOS_PER_MILLI).coerceAtLeast(1)

    suspend fun close() {
        transport.close()
    }

    suspend fun awaitClosed() {
        closed.await()
    }

    private suspend fun handle(message: JSONRPCMessage) {
        when (message) {
            is JSONRPCResponse -> pending[message.id]?.complete(Outcome.Result(message.result))
            is JSONRPCError -> pending[message.id]?.complete(Outcome.Error(message.error))
            is JSONRPCNotification -> handleNotification(message)
            is JSONRPCRequest -> answerProviderRequest(message)
            else -> Unit
        }
    }

    private fun handleNotification(notification: JSONRPCNotification) {
        if (notification.method != METHOD_PROGRESS) return
        val params = notification.params ?: return
        val progress = try {
            McpJson.decodeFromJsonElement(ProgressNotificationParams.serializer(), params)
        } catch (_: SerializationException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        }
        progressHandlers[progress.progressToken]?.invoke(progress)
    }

    /**
     * Rouse offers the provider no client capabilities (no sampling, roots or
     * elicitation), so the only request it answers is `ping`.
     */
    private suspend fun answerProviderRequest(request: JSONRPCRequest) {
        val reply: JSONRPCMessage = if (request.method == METHOD_PING) {
            JSONRPCResponse(request.id, EmptyResult())
        } else {
            JSONRPCError(
                request.id,
                RPCError(METHOD_NOT_FOUND, "Method not found: ${request.method}")
            )
        }
        try {
            sendBounded(reply, CANCEL_SEND_TIMEOUT_MS)
        } catch (_: ConnectionClosedException) {
            // Closed; nothing to answer.
        }
    }

    private fun onClosed() {
        // Mark closed BEFORE failing the pending calls: a caller resumed by that
        // failure may immediately start another call, which must see this
        // connection as closed and rebind rather than reuse it.
        closed.complete(Unit)
        val error = ConnectionClosedException(failure)
        pending.values.forEach { it.completeExceptionally(error) }
    }

    private fun JsonObject.withProgressToken(id: RequestId): JsonObject {
        val meta = (this["_meta"] as? JsonObject).orEmpty()
        val token: JsonElement = when (id) {
            is RequestId.NumberId -> JsonPrimitive(id.value)
            is RequestId.StringId -> JsonPrimitive(id.value)
            else -> McpJson.encodeToJsonElement(RequestId.serializer(), id)
        }
        return JsonObject(this + ("_meta" to JsonObject(meta + ("progressToken" to token))))
    }

    private fun JsonObject?.orEmpty(): JsonObject = this?.jsonObject ?: JsonObject(emptyMap())

    private companion object {
        const val METHOD_PROGRESS = "notifications/progress"
        const val METHOD_PING = "ping"
        const val METHOD_NOT_FOUND = -32601
        const val CANCEL_SEND_TIMEOUT_MS = 2_000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
