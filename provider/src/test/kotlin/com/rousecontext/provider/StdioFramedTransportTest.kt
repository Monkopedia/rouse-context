package com.rousecontext.provider

import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Unit tests for the stdio framing adapter: newline-delimited UTF-8 JSON-RPC,
 * one message per line, over an arbitrary byte stream.
 */
class StdioFramedTransportTest {

    /** A regression in teardown must fail here, not hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private fun line(message: JSONRPCMessage): String =
        McpJson.encodeToString(JSONRPCMessage.serializer(), message) + "\n"

    private fun ping(id: Long) = JSONRPCRequest(id = RequestId.NumberId(id), method = "ping")

    /**
     * Framing tests use notifications: they are delivered inline, in order. A
     * request is handed to its own coroutine, which EOF (correctly) cancels.
     */
    private fun note(n: Int) = JSONRPCNotification(
        method = "notifications/test",
        params = buildJsonObject { put("n", JsonPrimitive(n)) }
    )

    private fun JSONRPCMessage.n(): Int =
        (this as JSONRPCNotification).params!!.jsonObject["n"]!!.jsonPrimitive.content.toInt()

    private fun cancel(id: Long) = JSONRPCNotification(
        method = "notifications/cancelled",
        params = buildJsonObject {
            put("requestId", JsonPrimitive(id))
            put("reason", JsonPrimitive("test"))
        }
    )

    /** Hands out at most one byte per read, so every boundary gets exercised. */
    private class TrickleInputStream(bytes: ByteArray) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (len == 0) 0 else inner.read(b, off, 1)
    }

    @Test
    fun `send writes exactly one newline-terminated UTF-8 line per message`() = runBlocking {
        val out = ByteArrayOutputStream()
        val transport = StdioFramedTransport(ByteArrayInputStream(ByteArray(0)), out, this)
        val tricky = "two\nlines, a \"quote\", é and ☃"
        val message = JSONRPCNotification(
            method = "notifications/message",
            params = buildJsonObject { put("text", JsonPrimitive(tricky)) }
        )

        transport.send(message)
        transport.close()

        val bytes = out.toByteArray()
        val text = String(bytes, Charsets.UTF_8)
        assertEquals("exactly one line terminator", 1, text.count { it == '\n' })
        assertTrue(text.endsWith("\n"))
        val decoded = McpJson.decodeFromString(JSONRPCMessage.serializer(), text.trimEnd())
        val params = (decoded as JSONRPCNotification).params!!.jsonObject
        assertEquals(tricky, params["text"]!!.jsonPrimitive.content)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `messages split across arbitrary read boundaries are reassembled in order`() = runBlocking {
        val payload = line(note(1)) + "\n" + line(note(2)).replace("\n", "\r\n")
        val received = Collections.synchronizedList(mutableListOf<JSONRPCMessage>())
        val transport = StdioFramedTransport(
            TrickleInputStream(payload.toByteArray(Charsets.UTF_8)),
            ByteArrayOutputStream(),
            this
        )
        transport.onMessage { received += it }

        transport.start()
        withTimeout(5_000) { transport.awaitClosed() }

        assertEquals(
            listOf(1, 2),
            received.map { it.n() }
        )
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a malformed line is reported and reading continues`() = runBlocking {
        val payload = "this is not json\n" + line(note(7))
        val received = Collections.synchronizedList(mutableListOf<JSONRPCMessage>())
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val transport = StdioFramedTransport(
            ByteArrayInputStream(payload.toByteArray()),
            ByteArrayOutputStream(),
            this
        )
        transport.onMessage { received += it }
        transport.onError { errors += it }

        transport.start()
        withTimeout(5_000) { transport.awaitClosed() }

        assertEquals(1, errors.size)
        assertEquals(7, received.single().n())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `EOF closes the transport exactly once`() = runBlocking {
        val closes = AtomicInteger()
        val received = Collections.synchronizedList(mutableListOf<JSONRPCMessage>())
        val transport = StdioFramedTransport(
            ByteArrayInputStream(line(note(1)).toByteArray()),
            ByteArrayOutputStream(),
            this
        )
        transport.onMessage { received += it }
        transport.onClose { closes.incrementAndGet() }

        transport.start()
        withTimeout(5_000) { transport.awaitClosed() }
        transport.close()

        assertEquals(1, received.size)
        assertEquals(1, closes.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `an unterminated trailing line at EOF is not delivered`() = runBlocking {
        val received = Collections.synchronizedList(mutableListOf<JSONRPCMessage>())
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val transport = StdioFramedTransport(
            ByteArrayInputStream((line(note(1)) + line(note(2)).trimEnd()).toByteArray()),
            ByteArrayOutputStream(),
            this
        )
        transport.onMessage { received += it }
        transport.onError { errors += it }

        transport.start()
        withTimeout(5_000) { transport.awaitClosed() }

        assertEquals(listOf(1), received.map { it.n() })
        assertEquals(1, errors.size)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `close unblocks a pending read and closes the output`() = runBlocking {
        val (local, peer) = LoopbackSockets.pair()
        val input = local.getInputStream()
        val peerWrites = peer.getOutputStream()
        val outputClosed = CompletableDeferred<Unit>()
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                outputClosed.complete(Unit)
            }
        }
        val transport = StdioFramedTransport(input, output, this)

        transport.start()
        transport.close()

        withTimeout(5_000) {
            transport.awaitClosed()
            outputClosed.await()
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a line over the size limit closes the transport`() = runBlocking {
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val big = "x".repeat(2_000) + "\n" + line(note(1))
        val received = Collections.synchronizedList(mutableListOf<JSONRPCMessage>())
        val transport = StdioFramedTransport(
            ByteArrayInputStream(big.toByteArray()),
            ByteArrayOutputStream(),
            this,
            maxMessageBytes = 1_000
        )
        transport.onMessage { received += it }
        transport.onError { errors += it }

        transport.start()
        withTimeout(5_000) { transport.awaitClosed() }

        assertTrue(errors.single() is MessageTooLargeException)
        assertTrue("nothing after the oversize line is read", received.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `requests are dispatched concurrently`() = runBlocking {
        val (local, peer) = LoopbackSockets.pair()
        val input = local.getInputStream()
        val peerWrites = peer.getOutputStream()
        val secondHandled = CompletableDeferred<Unit>()
        val transport = StdioFramedTransport(input, ByteArrayOutputStream(), this)
        transport.onMessage { message ->
            when ((message as JSONRPCRequest).id) {
                RequestId.NumberId(1) -> awaitCancellation()
                else -> secondHandled.complete(Unit)
            }
        }

        transport.start()
        peerWrites.write(line(ping(1)).toByteArray())
        peerWrites.write(line(ping(2)).toByteArray())
        peerWrites.flush()

        withTimeout(5_000) { secondHandled.await() }
        transport.close()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `notifications-cancelled cancels the in-flight handler and drops its response`() =
        runBlocking {
            val (local, peer) = LoopbackSockets.pair()
            val input = local.getInputStream()
            val peerWrites = peer.getOutputStream()
            val out = ByteArrayOutputStream()
            val handlerStarted = CompletableDeferred<Unit>()
            val handlerCancelled = CompletableDeferred<Unit>()
            val transport = StdioFramedTransport(input, out, this)
            transport.onMessage {
                handlerStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    handlerCancelled.complete(Unit)
                }
            }

            transport.start()
            peerWrites.write(line(ping(5)).toByteArray())
            peerWrites.flush()
            withTimeout(5_000) { handlerStarted.await() }

            peerWrites.write(line(cancel(5)).toByteArray())
            peerWrites.flush()
            withTimeout(5_000) { handlerCancelled.await() }

            // A response racing the cancellation must not reach the peer.
            transport.send(JSONRPCResponse(id = RequestId.NumberId(5), result = EmptyResult()))
            assertEquals("", out.toString(Charsets.UTF_8.name()))

            transport.close()
            coroutineContext.cancelChildren()
        }

    @Test
    fun `EOF cancels in-flight request handlers`() = runBlocking {
        val (local, peer) = LoopbackSockets.pair()
        val input = local.getInputStream()
        val peerWrites = peer.getOutputStream()
        val handlerStarted = CompletableDeferred<Unit>()
        val handlerCancelled = CompletableDeferred<Unit>()
        val transport = StdioFramedTransport(input, ByteArrayOutputStream(), this)
        transport.onMessage {
            handlerStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                handlerCancelled.complete(Unit)
            }
        }

        transport.start()
        peerWrites.write(line(ping(9)).toByteArray())
        peerWrites.flush()
        withTimeout(5_000) { handlerStarted.await() }
        peer.shutdownOutput()

        withTimeout(5_000) {
            handlerCancelled.await()
            transport.awaitClosed()
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `multibyte UTF-8 split across reads is decoded intact`() = runBlocking {
        // One byte per read guarantees every multibyte sequence (2-, 3- and
        // 4-byte) straddles a read boundary. Decoding per chunk would mangle
        // them into replacement characters.
        val text = "caf\u00e9 \u2603 \ud83d\ude00 \u4e2d\u6587 \u00fc".repeat(50)
        val message = JSONRPCNotification(
            method = "notifications/test",
            params = buildJsonObject { put("text", JsonPrimitive(text)) }
        )
        val received = Collections.synchronizedList(mutableListOf<JSONRPCMessage>())
        val transport = StdioFramedTransport(
            TrickleInputStream(line(message).toByteArray(Charsets.UTF_8)),
            ByteArrayOutputStream(),
            this
        )
        transport.onMessage { received += it }

        transport.start()
        withTimeout(5_000) { transport.awaitClosed() }

        val params = (received.single() as JSONRPCNotification).params!!.jsonObject
        assertEquals(text, params["text"]!!.jsonPrimitive.content)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `cancelling the parent scope closes both streams and ends the reader`() = runBlocking {
        val (local, peer) = LoopbackSockets.pair()
        val closes = AtomicInteger()
        lateinit var transport: StdioFramedTransport
        val owner = launch {
            transport = StdioFramedTransport(local.getInputStream(), local.getOutputStream(), this)
            transport.onClose { closes.incrementAndGet() }
            transport.start()
            awaitCancellation()
        }
        // Let the reader park in a blocking read() on a silent peer.
        yield()
        delay(200)

        owner.cancel()

        withTimeout(5_000) {
            // join() only returns once every child, including the reader
            // blocked in read(), has finished.
            owner.join()
            transport.awaitClosed()
        }
        assertEquals(1, closes.get())
        // The peer sees EOF: our output was closed too.
        peer.soTimeout = 5_000
        assertEquals(-1, peer.getInputStream().read())
        peer.close()
    }
}
