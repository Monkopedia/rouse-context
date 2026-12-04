package com.rousecontext.mcp.core

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Overlapping `tools/call` requests on ONE MCP session, through the real
 * routing + SDK server stack (issue #782).
 *
 * The SDK server runs each tool inline in the request's coroutine, so two
 * in-flight HTTP requests on one session are two concurrent
 * [HttpTransport.handleRequest] calls. Each must get its own response, in
 * whatever order the tools finish.
 */
class OverlappingSessionRequestsTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    /** A tool that blocks until the test releases its `key`. */
    private class GatedProvider : McpServerProvider {
        override val id = "health"
        override val displayName = "Health Connect"

        val started = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val release = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        fun started(key: String) = started.computeIfAbsent(key) { CompletableDeferred() }
        fun release(key: String) = release.computeIfAbsent(key) { CompletableDeferred() }

        override fun register(server: Server) {
            server.addTool(
                name = "gated",
                description = "Returns its key once released",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put("key", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                    required = listOf("key")
                )
            ) { request ->
                val key = request.params.arguments!!["key"]!!.jsonPrimitive.content
                started(key).complete(Unit)
                release(key).await()
                CallToolResult(content = listOf(TextContent("done-$key")))
            }
        }
    }

    private suspend fun HttpClient.mcpPost(
        token: String,
        body: String,
        sessionId: String? = null
    ): HttpResponse = post("/mcp") {
        header("Authorization", "Bearer $token")
        if (sessionId != null) header("Mcp-Session-Id", sessionId)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun call(id: Int, key: String) =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call",""" +
            """"params":{"name":"gated","arguments":{"key":"$key"}}}"""

    private suspend fun HttpResponse.idAndText(): Pair<Int, String?> {
        val json = Json.parseToJsonElement(bodyAsText()).jsonObject
        val text = (json["result"] as? JsonObject)
            ?.get("content")?.jsonArray?.get(0)?.jsonObject
            ?.get("text")?.jsonPrimitive?.content
        return json["id"]!!.jsonPrimitive.int to text
    }

    private fun overlapTest(releaseOrder: List<String>) = testApplication {
        val provider = GatedProvider()
        val registry = InMemoryProviderRegistry()
        registry.register("health", provider)
        registry.setEnabled("health", true)
        val tokenStore = InMemoryTokenStore()
        val token = tokenStore.createTokenPair("health", "test-client").accessToken

        application {
            configureMcpRouting(
                registry = registry,
                tokenStore = tokenStore,
                deviceCodeManager = DeviceCodeManager(tokenStore = tokenStore),
                hostname = "test.rousecontext.com",
                integration = "health",
                serverVersion = TEST_SERVER_VERSION
            )
        }

        val init = client.mcpPost(
            token,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":""" +
                """{"protocolVersion":"2025-03-26","capabilities":{},""" +
                """"clientInfo":{"name":"test","version":"1.0"}}}"""
        )
        val sessionId = init.headers["Mcp-Session-Id"]!!

        coroutineScope {
            val callA = async { client.mcpPost(token, call(id = 2, key = "a"), sessionId) }
            withTimeout(WAIT_MS) { provider.started("a").await() }
            val callB = async { client.mcpPost(token, call(id = 3, key = "b"), sessionId) }
            withTimeout(WAIT_MS) { provider.started("b").await() }

            val calls = mapOf("a" to callA, "b" to callB)
            val expectedId = mapOf("a" to 2, "b" to 3)
            for (key in releaseOrder) {
                provider.release(key).complete(Unit)
                val response = withTimeout(WAIT_MS) { calls.getValue(key).await() }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(expectedId.getValue(key) to "done-$key", response.idAndText())
            }
        }
    }

    @Test
    fun `overlapping calls finishing in arrival order each get their own result`() =
        overlapTest(releaseOrder = listOf("a", "b"))

    @Test
    fun `overlapping calls finishing out of order each get their own result`() =
        overlapTest(releaseOrder = listOf("b", "a"))

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
