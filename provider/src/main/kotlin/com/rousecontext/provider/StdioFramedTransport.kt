package com.rousecontext.provider

import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CancelledNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/**
 * An MCP [AbstractTransport] over a pair of byte streams using the MCP stdio
 * framing: newline-delimited UTF-8 JSON-RPC, exactly one message per line.
 *
 * This is the transport both ends of a Rouse ↔ provider socket speak. It is
 * framing-compatible with the SDK's own stdio transports, and adds the three
 * things a long-lived app-to-app session needs that they do not provide:
 *
 * 1. **Cancellation.** Each incoming request is handled in its own coroutine,
 *    so a `notifications/cancelled` for request N is read and acted on while N
 *    is still running: N's handler coroutine is cancelled, and any response it
 *    still produces is dropped, as the MCP spec requires. (SDK 0.11's
 *    `Protocol` handles requests inline and ignores `notifications/cancelled`.)
 * 2. **Teardown on EOF.** End of input closes the transport, which cancels
 *    every in-flight handler and closes both streams, so the peer sees EOF too.
 * 3. **A size bound.** A line longer than [maxMessageBytes] is a protocol
 *    violation: it is reported through `onError` and the transport closes,
 *    rather than buffering without limit.
 *
 * All work runs in a child of [parentScope]. Cancelling that scope, or calling
 * [close], tears the transport down: both streams are closed (which is what
 * unblocks a reader parked in a blocking read and gives the peer EOF), every
 * in-flight handler is cancelled, and onClose fires once. Blocking reads run
 * on [ioDispatcher]. To also shut a socket down (not just close the
 * descriptor), pass streams whose close() does that, as McpProviderService
 * does.
 */
class StdioFramedTransport(
    private val input: InputStream,
    private val output: OutputStream,
    parentScope: CoroutineScope,
    private val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AbstractTransport() {

    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job + ioDispatcher)

    private val started = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val closed = CompletableDeferred<Unit>()
    private val writeLock = Mutex()

    private val inFlight = ConcurrentHashMap<RequestId, Job>()

    // Ids cancelled by the peer. Kept (bounded) after the handler finishes, so a
    // response that was already on its way when the cancel arrived is still
    // dropped. JSON-RPC ids are not reused within a session.
    private val cancelledIds = object : LinkedHashMap<RequestId, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RequestId, Unit>?) =
            size > MAX_REMEMBERED_CANCELLATIONS
    }

    @OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC, see below
    override suspend fun start() {
        check(started.compareAndSet(false, true)) { "StdioFramedTransport already started" }
        // Teardown watcher. A reader parked in a blocking read() cannot see
        // coroutine cancellation, so when the parent scope is cancelled this
        // closes both streams, which is what wakes the reader (and gives the
        // peer EOF). ATOMIC: even if the scope is already cancelled, the
        // finally still runs.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                awaitCancellation()
            } finally {
                closeNow()
            }
        }
        scope.launch { readLoop() }
    }

    /** Suspends until the transport has closed, for whatever reason. */
    suspend fun awaitClosed() {
        closed.await()
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        if (closing.get()) throw IOException("transport is closed")
        val responseTo = when (message) {
            is JSONRPCResponse -> message.id
            is JSONRPCError -> message.id
            else -> null
        }
        // MCP: the receiver of a cancellation SHOULD NOT send a response for
        // the cancelled request. Drop it here so a handler that finishes in the
        // race window cannot violate that.
        if (responseTo != null && isCancelled(responseTo)) return

        val bytes = encode(message)
        writeLock.withLock {
            withContext(ioDispatcher) {
                output.write(bytes)
                output.flush()
            }
        }
    }

    override suspend fun close() {
        closeNow()
    }

    /**
     * Idempotent, non-suspending teardown: closes both streams (unblocking a
     * pending read), cancels every in-flight handler and the transport's jobs,
     * then fires onClose. Safe to call from a `finally` of a cancelled job.
     */
    private fun closeNow() {
        if (!closing.compareAndSet(false, true)) return
        // Closing the input is what unblocks a reader parked in read().
        closeQuietly(input)
        closeQuietly(output)
        inFlight.values.forEach { it.cancel(CancellationException("transport closed")) }
        job.cancel(CancellationException("transport closed"))
        invokeOnCloseCallback()
        closed.complete(Unit)
    }

    private suspend fun readLoop() {
        val reader = LineReader(input, maxMessageBytes)
        try {
            var line = reader.readLine()
            while (line != null) {
                processLine(line)
                line = reader.readLine()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // After close() the streams are closed under the reader on purpose;
            // that is not an error worth reporting.
            if (!closing.get()) _onError(e)
        } finally {
            closeNow()
        }
    }

    private suspend fun processLine(line: String) {
        if (line.isBlank()) return
        decodeOrNull(line)?.let { dispatch(it) }
    }

    private fun decodeOrNull(line: String): JSONRPCMessage? = try {
        McpJson.decodeFromString(JSONRPCMessage.serializer(), line)
    } catch (e: SerializationException) {
        _onError(e)
        null
    } catch (e: IllegalArgumentException) {
        _onError(e)
        null
    }

    private suspend fun dispatch(message: JSONRPCMessage) {
        when {
            message is JSONRPCRequest -> launchRequest(message)
            message is JSONRPCNotification && message.method == METHOD_CANCELLED ->
                handleCancelled(message)
            // Responses and other notifications are delivered in order, inline.
            // Handlers awaiting a response run in their own coroutines, so this
            // never blocks behind a slow request.
            else -> deliver(message)
        }
    }

    private fun launchRequest(request: JSONRPCRequest) {
        val id = request.id
        val handler = scope.launch(start = CoroutineStart.LAZY) {
            try {
                deliver(request)
            } finally {
                inFlight.remove(id, coroutineContext.job)
            }
        }
        inFlight[id] = handler
        handler.start()
    }

    private fun handleCancelled(notification: JSONRPCNotification) {
        val params = notification.params ?: return
        val cancelled = try {
            McpJson.decodeFromJsonElement(CancelledNotificationParams.serializer(), params)
        } catch (e: SerializationException) {
            _onError(e)
            return
        } catch (e: IllegalArgumentException) {
            _onError(e)
            return
        }
        // Unknown or already-finished ids are ignored, per the MCP spec: the
        // notification may race the response.
        val handler = inFlight[cancelled.requestId] ?: return
        synchronized(cancelledIds) { cancelledIds[cancelled.requestId] = Unit }
        handler.cancel(CancellationException("cancelled by peer: ${cancelled.reason}"))
    }

    private suspend fun deliver(message: JSONRPCMessage) {
        try {
            _onMessage(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _onError(e)
        }
    }

    private fun isCancelled(id: RequestId): Boolean =
        synchronized(cancelledIds) { cancelledIds.containsKey(id) }

    private fun closeQuietly(closeable: java.io.Closeable) {
        try {
            closeable.close()
        } catch (_: IOException) {
            // Already closed or the peer is gone; nothing to do.
        }
    }

    companion object {
        /**
         * Default upper bound on one framed message. Comfortably above Rouse's
         * 4 MB response ceiling (#844) once JSON-escaping and base64 overhead are
         * counted, and far below anything that threatens the heap.
         */
        const val DEFAULT_MAX_MESSAGE_BYTES: Int = 32 * 1024 * 1024

        private const val METHOD_CANCELLED = "notifications/cancelled"
        private const val MAX_REMEMBERED_CANCELLATIONS = 256

        private fun encode(message: JSONRPCMessage): ByteArray {
            // McpJson is compact (never pretty-printed) and escapes control
            // characters inside strings, so the encoding contains no raw '\n'.
            val json = McpJson.encodeToString(JSONRPCMessage.serializer(), message)
            return (json + "\n").toByteArray(Charsets.UTF_8)
        }
    }
}

/** A framed line exceeded the transport's `maxMessageBytes`. */
class MessageTooLargeException(limit: Int) :
    IOException("MCP message exceeds the $limit-byte limit")

/**
 * Reads '\n'-terminated lines of UTF-8 from a stream, tolerating a trailing
 * '\r'. Returns null at a clean EOF; throws [EOFException] if the stream ends
 * mid-line, and [MessageTooLargeException] if a line exceeds [maxLineBytes].
 */
internal class LineReader(private val input: InputStream, private val maxLineBytes: Int) {
    private val buffer = ByteArray(BUFFER_SIZE)
    private var position = 0
    private var limit = 0
    private val line = ByteArrayOutputStream()

    fun readLine(): String? {
        line.reset()
        while (true) {
            if (position == limit && !fill()) {
                if (line.size() == 0) return null
                throw EOFException("stream ended inside a message (no trailing newline)")
            }
            val newline = indexOfNewline()
            val end = if (newline >= 0) newline else limit
            val chunk = end - position
            if (line.size() + chunk > maxLineBytes) throw MessageTooLargeException(maxLineBytes)
            line.write(buffer, position, chunk)
            position = end
            if (newline >= 0) {
                position++ // consume the '\n'
                return decodeLine()
            }
        }
    }

    /** Refills the buffer; false at EOF. */
    private fun fill(): Boolean {
        val read = input.read(buffer)
        if (read < 0) return false
        position = 0
        limit = read
        return true
    }

    private fun indexOfNewline(): Int {
        for (i in position until limit) {
            if (buffer[i] == NEWLINE) return i
        }
        return -1
    }

    private fun decodeLine(): String {
        val text = line.toString(Charsets.UTF_8.name())
        return if (text.endsWith('\r')) text.dropLast(1) else text
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val NEWLINE = '\n'.code.toByte()
    }
}
