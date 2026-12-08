package com.rousecontext.integrations.external

import com.rousecontext.provider.MessageTooLargeException
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.RequestResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Rouse's connection to ONE provider: binds on demand, runs the MCP client
 * over the socket, enforces the hard caps, and unbinds when idle.
 *
 * - **On demand.** Nothing is bound until a request needs the provider. Every
 *   request first runs [preCheck] (blocklist, signing pin), so a provider that
 *   becomes blocked while bound is torn down on its next request.
 * - **Idle unbind.** [idleUnbindMs] after the last call finishes, the socket is
 *   closed and the service unbound.
 * - **Teardown.** EOF on the socket, a framing error, or the provider's process
 *   dying (`linkToDeath`) closes the client; every pending call fails with a
 *   [ProviderException] for this provider only, and the next request rebinds.
 * - **Caps.** Each call has a hard [callTimeoutMs]; on expiry a
 *   `notifications/cancelled` is sent. A response over the tool's limit
 *   ([toolLimits]) is discarded, a cancel is sent for its id, and the call
 *   fails.
 *
 * [scope] owns the client's I/O coroutines and the idle timer, and should be
 * the application scope: a provider connection outlives any one MCP request.
 */
@Suppress("LongParameterList")
class ExternalProviderConnection(
    private val providerName: String,
    private val linkFactory: ProviderLinkFactory,
    private val scope: CoroutineScope,
    private val clientVersion: String,
    private val toolLimits: () -> ToolLimits = { ToolLimits.DEFAULT },
    private val preCheck: suspend () -> Unit = {},
    private val callTimeoutMs: Long = ExternalProviderPolicy.CALL_TIMEOUT_MS,
    private val idleUnbindMs: Long = ExternalProviderPolicy.IDLE_UNBIND_MS,
    private val connectTimeoutMs: Long = ExternalProviderPolicy.CONNECT_TIMEOUT_MS,
    private val maxMessageBytes: Int = ExternalProviderPolicy.HOST_MAX_MESSAGE_BYTES,
    private val maxToolListBytes: Int = ExternalProviderPolicy.MAX_TOOL_LIST_BYTES,
    /** The provider's process died (`linkToDeath`): counted for integration health (#844). */
    private val onProcessDeath: () -> Unit = {},
    private val log: (String) -> Unit = {}
) {
    private class Active(val link: ProviderLink, val client: ProviderMcpClient, val job: Job)

    private val mutex = Mutex()
    private var active: Active? = null
    private val inFlight = AtomicInteger(0)
    private var idleJob: Job? = null

    /** True while a provider is bound and its socket open. */
    val isConnected: Boolean get() = active?.client?.isClosed == false

    /**
     * The provider's live tool list (`tools/list`, following pagination). The
     * whole list is capped: at most [ExternalProviderPolicy.MAX_TOOL_PAGES]
     * pages and [maxToolListBytes] bytes in total, so a provider cannot pile up
     * pages (each up to the 8 MiB framing limit) until Rouse runs out of memory.
     */
    suspend fun listTools(): List<Tool> = withCall { client, deadline ->
        val tools = mutableListOf<Tool>()
        var cursor: String? = null
        var pages = 0
        var bytes = 0L
        do {
            if (pages >= ExternalProviderPolicy.MAX_TOOL_PAGES) {
                throw ProviderException.ToolListTooLarge(providerName, "more than $pages pages")
            }
            val params = buildJsonObject { cursor?.let { put("cursor", it) } }
            val response = client.requestMapped("tools/list", params, deadline, onProgress = null)
            val result = when (val outcome = response.outcome) {
                is ProviderMcpClient.Outcome.Error -> throw ProviderException.ProtocolError(
                    providerName,
                    "tools/list failed: ${outcome.error.message}"
                )
                is ProviderMcpClient.Outcome.Result -> outcome.result.decodeAs<ListToolsResult>()
                    ?: throw ProviderException.ProtocolError(providerName, "bad tools/list result")
            }
            bytes += McpJson.encodeToString(ListToolsResult.serializer(), result)
                .toByteArray(Charsets.UTF_8).size
            if (bytes > maxToolListBytes) {
                throw ProviderException.ToolListTooLarge(
                    providerName,
                    "over $maxToolListBytes bytes"
                )
            }
            tools += result.tools
            cursor = result.nextCursor
            pages++
        } while (cursor != null)
        tools
    }

    /**
     * Forwards one `tools/call`. [meta] becomes the request's `_meta` (the
     * caller info). Returns the provider's result, or a tool error for a
     * provider-reported JSON-RPC error.
     *
     * @throws ProviderException for anything that stops the call (unreachable,
     *   blocked, timed out, too large, crashed)
     */
    suspend fun callTool(
        name: String,
        arguments: JsonObject?,
        meta: JsonObject,
        onProgress: ((ProgressNotificationParams) -> Unit)? = null
    ): CallToolResult = withCall { client, deadline ->
        val params = buildJsonObject {
            put("name", name)
            put("arguments", arguments ?: JsonObject(emptyMap()))
            put("_meta", meta)
        }
        val response = client.requestMapped("tools/call", params, deadline, onProgress)
        when (val outcome = response.outcome) {
            is ProviderMcpClient.Outcome.Error -> toolError(
                "$providerName reported an error: ${outcome.error.message}"
            )
            is ProviderMcpClient.Outcome.Result -> {
                val result = outcome.result.decodeAs<CallToolResult>()
                    ?: throw ProviderException.ProtocolError(providerName, "bad tools/call result")
                val size = McpJson.encodeToString(CallToolResult.serializer(), result)
                    .toByteArray(Charsets.UTF_8).size
                val limit = toolLimits().limitFor(name)
                if (size > limit) {
                    // The response is already here, so the cancel is a formality,
                    // but it keeps the rule simple for providers: any call Rouse
                    // abandons gets a notifications/cancelled.
                    client.cancel(response.id, "response over the $limit-byte limit")
                    throw ProviderException.ResponseTooLarge(providerName, name, size, limit)
                }
                result
            }
        }
    }

    /** Tears the connection down now (disabled, blocked, uninstalled). */
    suspend fun disconnect() {
        mutex.withLock {
            active?.let { teardown(it) }
            active = null
        }
    }

    /**
     * Runs one call against a bound provider. The whole call, including waiting
     * for the connection lock and binding, is bounded by [callTimeoutMs]: the
     * deadline is fixed here and every step gets what is left of it.
     */
    private suspend fun <T> withCall(block: suspend (ProviderMcpClient, Long) -> T): T {
        val deadline = System.nanoTime() + callTimeoutMs * NANOS_PER_MILLI
        val current = withTimeoutOrNull(remainingMs(deadline)) { acquireCounted() }
            ?: throw ProviderException.TimedOut(providerName, callTimeoutMs)
        try {
            return block(current.client, deadline)
        } finally {
            if (inFlight.decrementAndGet() == 0) scheduleIdleUnbind(current)
        }
    }

    private suspend fun ProviderMcpClient.requestMapped(
        method: String,
        params: JsonObject,
        deadline: Long,
        onProgress: ((ProgressNotificationParams) -> Unit)?
    ): ProviderMcpClient.Response = try {
        request(method, params, remainingMs(deadline), onProgress)
    } catch (e: ProviderMcpClient.RequestTimeoutException) {
        throw ProviderException.TimedOut(providerName, callTimeoutMs, e)
    } catch (e: ProviderMcpClient.ConnectionClosedException) {
        throw closedError(e)
    }

    private fun closedError(cause: Throwable): ProviderException {
        // Walk the chain: coroutine stack-trace recovery may wrap the original.
        val tooLarge = generateSequence(cause) { it.cause }.take(MAX_CAUSE_DEPTH)
            .any { it is MessageTooLargeException }
        return if (tooLarge) {
            ProviderException.MessageTooLarge(providerName, maxMessageBytes)
        } else {
            ProviderException.Stopped(providerName, cause)
        }
    }

    /**
     * Returns a live connection with [inFlight] already incremented. The
     * increment happens under the same lock the idle-unbind job takes, so an
     * idle timer firing between "got the connection" and "started the call"
     * cannot tear down the connection this call is about to use.
     */
    private suspend fun acquireCounted(): Active = mutex.withLock {
        try {
            preCheck()
        } catch (e: ProviderException) {
            active?.let { teardown(it) }
            active = null
            throw e
        }
        val current = active?.takeIf { !it.client.isClosed } ?: run {
            active?.let { teardown(it) }
            active = null
            connect().also { active = it }
        }
        inFlight.incrementAndGet()
        idleJob?.cancel()
        current
    }

    private suspend fun connect(): Active {
        val link = openLink()
        val job = SupervisorJob(scope.coroutineContext[Job])
        val sessionScope = CoroutineScope(scope.coroutineContext + job)
        val client = ProviderMcpClient(link.input, link.output, sessionScope, maxMessageBytes)
        val connected = Active(link, client, job)
        handshake(connected, sessionScope)
        // EOF, a framing error or process death: release the binding promptly
        // rather than waiting for the next request to notice.
        sessionScope.launch {
            client.awaitClosed()
            log(
                "$providerName: connection closed (${client.closeCause?.javaClass?.simpleName ?: "EOF"})"
            )
            mutex.withLock {
                if (active === connected) active = null
            }
            teardown(connected)
        }
        log("$providerName: connected")
        return connected
    }

    // open() is cancellable at every wait (the binder handshake runs in its
    // own abandonable job), so this timeout really returns on time.
    private suspend fun openLink(): ProviderLink =
        withTimeoutOrNull(connectTimeoutMs) { linkFactory.open() }
            ?: throw ProviderException.StartFailed(providerName, "it took too long to start")

    /** Starts the client and runs `initialize`; tears [connected] down on any failure. */
    private suspend fun handshake(connected: Active, sessionScope: CoroutineScope) {
        val client = connected.client
        val failure: Throwable = try {
            client.start()
            connected.link.onDeath {
                log("$providerName: process died")
                onProcessDeath()
                sessionScope.launch { client.close() }
            }
            // Bounded inside: every write and the wait for the reply.
            client.initialize(clientVersion, connectTimeoutMs)
            return
        } catch (e: CancellationException) {
            e
        } catch (e: IOException) {
            ProviderException.StartFailed(providerName, "the MCP handshake failed", e)
        }
        withContext(NonCancellable) { teardown(connected) }
        throw failure
    }

    private fun scheduleIdleUnbind(target: Active) {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(idleUnbindMs)
            mutex.withLock {
                if (active === target && inFlight.get() == 0) {
                    log("$providerName: idle, unbinding")
                    teardown(target)
                    active = null
                }
            }
        }
    }

    private suspend fun teardown(target: Active) {
        withContext(NonCancellable) {
            target.client.close()
            target.link.close()
        }
        target.job.cancel()
    }

    private inline fun <reified T : RequestResult> RequestResult.decodeAs(): T? {
        if (this is T) return this
        // The SDK picks a RequestResult subtype from the JSON's shape alone;
        // re-decode into the type the method actually returns.
        return try {
            val element = McpJson.encodeToJsonElement(RequestResult.serializer(), this)
            McpJson.decodeFromJsonElement(kotlinx.serialization.serializer<T>(), element)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L

        private fun remainingMs(deadline: Long): Long =
            ((deadline - System.nanoTime()) / NANOS_PER_MILLI).coerceAtLeast(1)
        private const val MAX_CAUSE_DEPTH = 8

        /** A tool error result carrying [message] as its only text. */
        fun toolError(message: String): CallToolResult =
            CallToolResult(content = listOf(TextContent(message)), isError = true)
    }
}
