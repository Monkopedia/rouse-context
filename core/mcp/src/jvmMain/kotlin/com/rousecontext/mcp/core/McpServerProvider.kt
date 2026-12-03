package com.rousecontext.mcp.core

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession

/**
 * Contract that MCP server implementations (built-in or third-party) implement
 * to contribute tools and resources to an MCP session.
 *
 * Providers register their capabilities directly on the SDK [Server] instance
 * via [register]. In-process for now; a future bound-service IPC layer would
 * wrap this interface with a Binder proxy.
 */
interface McpServerProvider {

    /** Unique identifier for this provider, e.g. "health-connect". */
    val id: String

    /** Human-readable name shown in UI, e.g. "Health Connect". */
    val displayName: String

    /**
     * Register this provider's tools and resources on the given [server].
     *
     * Implementations should call [Server.addTool] and [Server.addResource]
     * using SDK types directly.
     */
    fun register(server: Server)

    /**
     * Called once per MCP session, right after the SDK session is created on
     * the [Server] that [register] populated. Default: nothing.
     *
     * For providers whose tools are not known up front. A third-party provider
     * (#850) proxies to another app, so it replaces the session's `tools/list`
     * and `tools/call` handlers here to fetch the tool list live and forward
     * calls, instead of registering a fixed set in [register].
     */
    fun configureSession(session: ServerSession) {}
}
