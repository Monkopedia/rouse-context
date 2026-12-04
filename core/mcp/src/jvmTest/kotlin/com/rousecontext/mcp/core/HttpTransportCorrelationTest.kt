package com.rousecontext.mcp.core

import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * [HttpTransport] correlates each server response with the request that
 * produced it by JSON-RPC id, so overlapping requests on one session each get
 * their own response (issue #782).
 *
 * The message handler installed here stands in for the SDK server but does NOT
 * answer inline: it only records the request. Each test then calls
 * [HttpTransport.send] itself, which lets it choose the order the responses
 * arrive in.
 */
class HttpTransportCorrelationTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    /** Records every message the transport delivers, keyed by request id. */
    private class RecordingServer {
        val delivered = ConcurrentHashMap<RequestId, CompletableDeferred<Unit>>()
        val notifications = mutableListOf<JSONRPCMessage>()

        fun arrived(id: RequestId): CompletableDeferred<Unit> =
            delivered.computeIfAbsent(id) { CompletableDeferred() }

        suspend fun handle(message: JSONRPCMessage) {
            when (message) {
                is JSONRPCRequest -> arrived(message.id).complete(Unit)
                else -> synchronized(notifications) { notifications += message }
            }
        }
    }

    private fun request(id: RequestId) = JSONRPCRequest(id = id, method = "tools/call")

    private fun response(id: RequestId, marker: String) = JSONRPCResponse(
        id = id,
        result = EmptyResult(meta = buildJsonObject { put("marker", JsonPrimitive(marker)) })
    )

    private fun JSONRPCMessage.marker(): String =
        (this as JSONRPCResponse).result.meta!!["marker"].toString().trim('"')

    private fun transportWith(
        server: RecordingServer,
        timeoutMs: Long = HttpTransport.REQUEST_TIMEOUT_MS
    ): HttpTransport = HttpTransport(requestTimeoutMs = timeoutMs).also {
        it.onMessage(server::handle)
    }

    @Test
    fun `overlapping requests answered out of order each get their own response`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)
        val idA = RequestId.NumberId(1)
        val idB = RequestId.StringId("b")
        val idC = RequestId.NumberId(3)

        val callA = async { transport.handleRequest(request(idA)) }
        val callB = async { transport.handleRequest(request(idB)) }
        val callC = async { transport.handleRequest(request(idC)) }
        withTimeout(WAIT_MS) {
            server.arrived(idA).await()
            server.arrived(idB).await()
            server.arrived(idC).await()
        }

        // Answer in reverse order of arrival.
        transport.send(response(idC, "c"), null)
        transport.send(response(idB, "b"), null)
        transport.send(response(idA, "a"), null)

        val a = withTimeout(WAIT_MS) { callA.await() }
        val b = withTimeout(WAIT_MS) { callB.await() }
        val c = withTimeout(WAIT_MS) { callC.await() }
        assertEquals(idA, (a as JSONRPCResponse).id)
        assertEquals("a", a.marker())
        assertEquals(idB, (b as JSONRPCResponse).id)
        assertEquals("b", b.marker())
        assertEquals(idC, (c as JSONRPCResponse).id)
        assertEquals("c", c.marker())
    }

    @Test
    fun `a response for the first request does not complete a later one`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)
        val idA = RequestId.NumberId(10)
        val idB = RequestId.NumberId(11)

        val callA = async { transport.handleRequest(request(idA)) }
        val callB = async { transport.handleRequest(request(idB)) }
        withTimeout(WAIT_MS) {
            server.arrived(idA).await()
            server.arrived(idB).await()
        }

        transport.send(response(idA, "a"), null)
        val a = withTimeout(WAIT_MS) { callA.await() }
        assertEquals("a", a.marker())
        assertTrue("B must still be waiting for its own response", callB.isActive)

        transport.send(response(idB, "b"), null)
        assertEquals("b", withTimeout(WAIT_MS) { callB.await() }.marker())
    }

    @Test
    fun `server notifications sent mid-request do not complete it`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)
        val id = RequestId.NumberId(1)

        val call = async { transport.handleRequest(request(id)) }
        withTimeout(WAIT_MS) { server.arrived(id).await() }

        transport.send(JSONRPCNotification(method = "notifications/message"), null)
        // A server-initiated request reuses the client's id space by accident.
        transport.send(JSONRPCRequest(id = id, method = "ping"), null)
        assertTrue("Notification must not answer the request", call.isActive)

        transport.send(response(id, "real"), null)
        assertEquals("real", withTimeout(WAIT_MS) { call.await() }.marker())
    }

    @Test
    fun `client notifications are delivered without disturbing a pending request`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)
        val id = RequestId.NumberId(1)

        val call = async { transport.handleRequest(request(id)) }
        withTimeout(WAIT_MS) { server.arrived(id).await() }

        transport.handleNotification(
            JSONRPCNotification(method = "notifications/initialized")
        )
        assertEquals(1, server.notifications.size)
        assertTrue(call.isActive)

        transport.send(response(id, "ok"), null)
        assertEquals("ok", withTimeout(WAIT_MS) { call.await() }.marker())
    }

    @Test
    fun `one request timing out does not affect an overlapping one`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server, timeoutMs = SHORT_TIMEOUT_MS)
        val slow = RequestId.NumberId(1)
        val fast = RequestId.NumberId(2)

        val slowCall = async { runCatching { transport.handleRequest(request(slow)) } }
        val fastCall = async { transport.handleRequest(request(fast)) }
        withTimeout(WAIT_MS) {
            server.arrived(slow).await()
            server.arrived(fast).await()
        }

        transport.send(response(fast, "fast"), null)
        assertEquals("fast", withTimeout(WAIT_MS) { fastCall.await() }.marker())

        val slowOutcome = withTimeout(WAIT_MS) { slowCall.await() }
        assertTrue(
            "Expected the unanswered request to time out, got $slowOutcome",
            slowOutcome.exceptionOrNull() is TimeoutCancellationException
        )

        // The late answer to the timed-out request is dropped, and the id is
        // free again: a new request with it gets its OWN response.
        transport.send(response(slow, "late"), null)
        server.delivered.remove(slow)
        val retry = async { transport.handleRequest(request(slow)) }
        withTimeout(WAIT_MS) { server.arrived(slow).await() }
        assertTrue("A stale response must not answer the retry", retry.isActive)
        transport.send(response(slow, "fresh"), null)
        assertEquals("fresh", withTimeout(WAIT_MS) { retry.await() }.marker())
    }

    @Test
    fun `cancelling one caller does not affect an overlapping one`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)
        val dropped = RequestId.NumberId(1)
        val kept = RequestId.NumberId(2)

        val droppedCall = async { transport.handleRequest(request(dropped)) }
        val keptCall = async { transport.handleRequest(request(kept)) }
        withTimeout(WAIT_MS) {
            server.arrived(dropped).await()
            server.arrived(kept).await()
        }

        droppedCall.cancelAndJoin()
        transport.send(response(dropped, "orphan"), null)
        assertTrue(keptCall.isActive)

        transport.send(response(kept, "kept"), null)
        assertEquals("kept", withTimeout(WAIT_MS) { keptCall.await() }.marker())
    }

    @Test
    fun `a duplicate in-flight id is rejected without disturbing the original`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)
        val id = RequestId.NumberId(7)

        val original = async { transport.handleRequest(request(id)) }
        withTimeout(WAIT_MS) { server.arrived(id).await() }

        val duplicate = runCatching { transport.handleRequest(request(id)) }
        assertTrue(
            "Expected the duplicate to be rejected, got $duplicate",
            duplicate.exceptionOrNull() is IllegalStateException
        )
        assertTrue(original.isActive)

        transport.send(response(id, "original"), null)
        assertEquals("original", withTimeout(WAIT_MS) { original.await() }.marker())
    }

    @Test
    fun `a message with no request id is delivered and fails fast`() = runBlocking {
        val server = RecordingServer()
        val transport = transportWith(server)

        val outcome = withTimeout(WAIT_MS) {
            runCatching {
                transport.handleRequest(JSONRPCNotification(method = "notifications/x"))
            }
        }

        assertEquals(1, server.notifications.size)
        assertTrue(
            "Expected an immediate failure, got $outcome",
            outcome.exceptionOrNull() is IllegalArgumentException
        )
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val SHORT_TIMEOUT_MS = 200L
    }
}
