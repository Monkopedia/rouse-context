package com.rousecontext.integrations.external

import com.rousecontext.mcp.core.CapHit
import com.rousecontext.mcp.core.McpClientContext
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.mcp.core.ToolCallObservation
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CancelledNotification
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive

/**
 * The [McpServerProvider] for one enabled third-party provider: every MCP
 * session on its integration URL is proxied to the provider over
 * [connection].
 *
 * Nothing is registered up front. [configureSession] replaces the session's
 * `tools/list` (fetched live from the provider each time) and `tools/call`
 * (forwarded), and handles the client's `notifications/cancelled` by
 * cancelling the matching forwarded call, which in turn sends
 * `notifications/cancelled` to the provider.
 *
 * Failures never escape as Rouse errors: anything that stops a call becomes a
 * tool error naming the provider, for this integration only.
 */
class ExternalProviderProxy(
    override val id: String,
    override val displayName: String,
    private val connection: ExternalProviderConnection,
    /** Read per call: the user's "share the AI client's name" choice for this provider. */
    private val shareClientName: suspend () -> Boolean = { false },
    private val log: (String) -> Unit = {}
) : McpServerProvider {

    /**
     * Last tool list the provider returned in this process. Served when the
     * provider can't be reached for `tools/list`, so the client still sees the
     * tools and a call explains what is wrong (e.g. "needs an update") instead
     * of the tools silently vanishing.
     */
    @Volatile
    private var lastKnownTools: List<Tool>? = null

    /**
     * The description the provider gave [toolName] in its last tool list in
     * this process, or null if it has not listed tools yet (#851: shown in the
     * UI as the provider's claim, "<App> says: ...").
     */
    fun toolDescription(toolName: String): String? =
        lastKnownTools?.firstOrNull { it.name == toolName }?.description

    override fun register(server: Server) = Unit

    /**
     * [connection] enforces the #844 hard caps (timeout and response size,
     * with a cancel to the provider), so the routing layer must not wrap its
     * calls a second time. Hits are reported through [ToolCallObservation].
     */
    override val enforcesCallCaps: Boolean = true

    override fun configureSession(session: ServerSession) {
        // Remote request id -> forwarded call, per session (ids are per session).
        val inFlight = ConcurrentHashMap<RequestId, Deferred<CallToolResult>>()

        session.setRequestHandler<ListToolsRequest>(Method.Defined.ToolsList) { _, _ ->
            ListToolsResult(tools = listTools(), nextCursor = null)
        }
        session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, _ ->
            callTool(request, inFlight)
        }
        session.setNotificationHandler<CancelledNotification>(
            Method.Defined.NotificationsCancelled
        ) { notification ->
            inFlight[notification.params.requestId]?.cancel(
                CancellationException("cancelled by the client")
            )
            CompletableDeferred(Unit)
        }
    }

    private suspend fun listTools(): List<Tool> = try {
        connection.listTools().also { lastKnownTools = it }
    } catch (e: ProviderException) {
        log("$id: tools/list failed: ${e.javaClass.simpleName}")
        // No cached list: surface the reason as the JSON-RPC error message.
        lastKnownTools ?: throw e
    }

    private suspend fun callTool(
        request: CallToolRequest,
        inFlight: ConcurrentHashMap<RequestId, Deferred<CallToolResult>>
    ): CallToolResult {
        val context = coroutineContext[McpClientContext]
        val caller = CallerInfo.of(
            integrationId = id,
            rouseClientId = context?.clientId,
            clientName = context?.clientName,
            shareClientName = shareClientName()
        )
        val remoteId = context?.requestId
        val observation = coroutineContext[ToolCallObservation]
        return coroutineScope {
            val call = async {
                try {
                    connection.callTool(request.name, request.arguments, caller.toMeta())
                } catch (e: ProviderException) {
                    log("$id: ${request.name} failed: ${e.javaClass.simpleName}")
                    observation?.let { observe(it, e) }
                    ExternalProviderConnection.toolError(e.message.orEmpty())
                }
            }
            remoteId?.let { inFlight[it] = call }
            try {
                call.await()
            } catch (e: CancellationException) {
                // The client cancelled this call (not us being cancelled): answer
                // the still-open HTTP request with a tool error.
                ensureActive()
                if (!call.isCancelled) throw e
                ExternalProviderConnection.toolError("$displayName: the request was cancelled.")
            } finally {
                remoteId?.let { inFlight.remove(it, call) }
            }
        }
    }

    /** Tells the routing layer which cap this call hit, or that the provider stopped (#844). */
    private fun observe(observation: ToolCallObservation, e: ProviderException) {
        when (e) {
            is ProviderException.TimedOut -> observation.capHit = CapHit.TIMEOUT
            is ProviderException.ResponseTooLarge,
            is ProviderException.MessageTooLarge -> observation.capHit = CapHit.RESPONSE_TOO_LARGE
            is ProviderException.Stopped -> observation.providerStopped = true
            else -> Unit
        }
    }
}
