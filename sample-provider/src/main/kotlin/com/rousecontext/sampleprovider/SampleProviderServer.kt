package com.rousecontext.sampleprovider

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

/** Builds the sample provider's MCP server: one fresh [Server] per session. */
object SampleProviderServer {
    fun create(tools: SampleTools): Server {
        val server = Server(
            Implementation(name = "rouse-sample-provider", version = "1.0"),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false)
                )
            )
        )
        tools.register(server)
        return server
    }
}
