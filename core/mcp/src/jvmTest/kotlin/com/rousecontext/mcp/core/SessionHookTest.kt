package com.rousecontext.mcp.core

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-session hook third-party providers (#850) rely on:
 * [McpServerProvider.configureSession] can replace `tools/list` and
 * `tools/call`, and the handlers see the caller's client id and the JSON-RPC
 * request id through [McpClientContext].
 */
class SessionHookTest {

    private class LiveToolsProvider : McpServerProvider {
        override val id = "ext-test"
        override val displayName = "Live"
        val seenContext = AtomicReference<McpClientContext?>()
        var listCalls = 0

        override fun register(server: Server) = Unit

        override fun configureSession(session: ServerSession) {
            session.setRequestHandler<ListToolsRequest>(Method.Defined.ToolsList) { _, _ ->
                listCalls++
                ListToolsResult(
                    tools = listOf(Tool(name = "live_$listCalls", inputSchema = ToolSchema())),
                    nextCursor = null
                )
            }
            session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, _ ->
                seenContext.set(coroutineContext[McpClientContext])
                CallToolResult(content = listOf(TextContent("proxied ${request.name}")))
            }
        }
    }

    private val initializeParams =
        """{"protocolVersion":"2025-03-26","capabilities":{}""" +
            ""","clientInfo":{"name":"test","version":"1.0"}}"""

    private fun rpc(method: String, params: String? = null, id: Int) =
        """{"jsonrpc":"2.0","method":"$method"""" +
            (if (params != null) ""","params":$params""" else "") + ""","id":$id}"""

    @Test
    fun `configureSession handlers serve tools live and see the caller context`() =
        testApplication {
            val provider = LiveToolsProvider()
            val registry = InMemoryProviderRegistry()
            registry.register("ext-test", provider)
            registry.setEnabled("ext-test", true)
            val tokenStore = InMemoryTokenStore()
            val token = tokenStore.createTokenPair("ext-test", "client-A").accessToken
            application {
                configureMcpRouting(
                    registry = registry,
                    tokenStore = tokenStore,
                    deviceCodeManager = DeviceCodeManager(tokenStore = tokenStore),
                    hostname = "test.rousecontext.com",
                    integration = "ext-test",
                    serverVersion = TEST_SERVER_VERSION
                )
            }

            val init = client.post("/mcp") {
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(rpc("initialize", initializeParams, id = 1))
            }
            assertEquals(HttpStatusCode.OK, init.status)
            val sessionId = init.headers["Mcp-Session-Id"]!!

            suspend fun call(body: String) = client.post("/mcp") {
                header("Authorization", "Bearer $token")
                header("Mcp-Session-Id", sessionId)
                contentType(ContentType.Application.Json)
                setBody(body)
            }.bodyAsText()

            assertTrue(call(rpc("tools/list", id = 2)).contains("live_1"))
            // Fetched again, not frozen at session creation.
            assertTrue(call(rpc("tools/list", id = 3)).contains("live_2"))

            val result = call(rpc("tools/call", """{"name":"anything","arguments":{}}""", id = 42))
            assertTrue(result, result.contains("proxied anything"))

            val context = provider.seenContext.get()!!
            assertEquals("client-A", context.clientId)
            assertEquals(RequestId(42L), context.requestId)
        }
}
