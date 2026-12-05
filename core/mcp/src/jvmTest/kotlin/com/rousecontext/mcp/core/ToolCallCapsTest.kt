package com.rousecontext.mcp.core

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.Collections
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hard caps on every `tools/call` (#844): a per-call timeout and a response
 * size cap. A built-in tool over a cap is answered with a tool error and its
 * audit event is marked; a provider that enforces the caps itself (#856's
 * third-party proxy) is left alone, and the cap hit it reports through
 * [ToolCallObservation] reaches the audit event.
 */
class ToolCallCapsTest {

    private val testCaps = ToolCallCaps(timeoutMs = 300, maxResponseBytes = 2_000)

    private class BuiltIn(private val toolCancelled: CompletableDeferred<Unit>) :
        McpServerProvider {
        override val id = "health"
        override val displayName = "Health Connect"

        override fun register(server: Server) {
            server.addTool(name = "hang", description = "", inputSchema = ToolSchema()) {
                try {
                    awaitCancellation()
                } finally {
                    toolCancelled.complete(Unit)
                }
            }
            server.addTool(name = "huge", description = "", inputSchema = ToolSchema()) {
                CallToolResult(content = listOf(TextContent("x".repeat(5_000))))
            }
            server.addTool(name = "small", description = "", inputSchema = ToolSchema()) {
                CallToolResult(content = listOf(TextContent("ok")))
            }
        }
    }

    /** Stands in for the third-party proxy: enforces its own caps, reports a hit. */
    private class SelfCapping : McpServerProvider {
        override val id = "ext-abc"
        override val displayName = "Recipe Box"
        override val enforcesCallCaps = true

        override fun register(server: Server) = Unit

        override fun configureSession(session: ServerSession) {
            session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, _ ->
                if (request.name == "slow_but_fine") {
                    // Longer than the routing test cap: must NOT be cut off here.
                    delay(600)
                    return@setRequestHandler CallToolResult(content = listOf(TextContent("fine")))
                }
                coroutineContext[ToolCallObservation]!!.capHit = CapHit.TIMEOUT
                CallToolResult(
                    content = listOf(TextContent("Recipe Box didn't respond")),
                    isError = true
                )
            }
        }
    }

    private val initializeParams =
        """{"protocolVersion":"2025-03-26","capabilities":{}""" +
            ""","clientInfo":{"name":"test","version":"1.0"}}"""

    private fun rpc(method: String, params: String? = null, id: Int) =
        """{"jsonrpc":"2.0","method":"$method"""" +
            (if (params != null) ""","params":$params""" else "") + ""","id":$id}"""

    private suspend fun ApplicationTestBuilder.session(
        provider: McpServerProvider,
        events: MutableList<ToolCallEvent>
    ): suspend (String) -> String {
        val registry = InMemoryProviderRegistry()
        registry.register(provider.id, provider)
        registry.setEnabled(provider.id, true)
        val tokenStore = InMemoryTokenStore()
        val token = tokenStore.createTokenPair(provider.id, "client-A").accessToken
        application {
            configureMcpRouting(
                registry = registry,
                tokenStore = tokenStore,
                deviceCodeManager = DeviceCodeManager(tokenStore = tokenStore),
                hostname = "test.rousecontext.com",
                integration = provider.id,
                serverVersion = TEST_SERVER_VERSION,
                auditListener = object : AuditListener {
                    override suspend fun onToolCall(event: ToolCallEvent) {
                        events += event
                    }
                },
                toolCallCaps = testCaps
            )
        }
        val init = client.post("/mcp") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(rpc("initialize", initializeParams, id = 1))
        }
        val sessionId = init.headers["Mcp-Session-Id"]!!
        return { body ->
            client.post("/mcp") {
                header("Authorization", "Bearer $token")
                header("Mcp-Session-Id", sessionId)
                contentType(ContentType.Application.Json)
                setBody(body)
            }.bodyAsText()
        }
    }

    private fun toolResult(body: String) =
        Json.parseToJsonElement(body).jsonObject.getValue("result").jsonObject

    private fun call(tool: String, id: Int) =
        rpc("tools/call", """{"name":"$tool","arguments":{}}""", id = id)

    @Test
    fun `the approved caps are 30 s and 4 MB`() {
        assertEquals(30_000L, ToolCallCaps.TIMEOUT_MS)
        assertEquals(4 * 1024 * 1024, ToolCallCaps.MAX_RESPONSE_BYTES)
        assertEquals(
            ToolCallCaps(ToolCallCaps.TIMEOUT_MS, ToolCallCaps.MAX_RESPONSE_BYTES),
            ToolCallCaps()
        )
    }

    @Test
    fun `a built-in call past the timeout is cut off with a tool error and marked`() =
        testApplication {
            val cancelled = CompletableDeferred<Unit>()
            val events = Collections.synchronizedList(mutableListOf<ToolCallEvent>())
            val send = session(BuiltIn(cancelled), events)

            val result = toolResult(send(call("hang", id = 2)))

            assertTrue(result.getValue("isError").jsonPrimitive.boolean)
            val text = result.getValue("content").jsonArray[0].jsonObject
                .getValue("text").jsonPrimitive.content
            assertTrue(text, text.contains("Health Connect"))
            assertTrue("the tool itself was cancelled", cancelled.isCompleted)
            val event = events.single()
            assertEquals(CapHit.TIMEOUT, event.capHit)
            assertTrue(event.result.isError == true)
        }

    @Test
    fun `a built-in response over the size cap is discarded with a tool error and marked`() =
        testApplication {
            val events = Collections.synchronizedList(mutableListOf<ToolCallEvent>())
            val send = session(BuiltIn(CompletableDeferred()), events)

            val body = send(call("huge", id = 2))
            val result = toolResult(body)

            assertTrue(result.getValue("isError").jsonPrimitive.boolean)
            assertFalse("the oversized payload is not forwarded", body.contains("xxxxxxxxxx"))
            val event = events.single()
            assertEquals(CapHit.RESPONSE_TOO_LARGE, event.capHit)
            // The size recorded is what was refused, for the health numbers.
            assertTrue(event.responseBytes > 5_000)
        }

    @Test
    fun `a call within the caps is unmarked and records its sizes`() = testApplication {
        val events = Collections.synchronizedList(mutableListOf<ToolCallEvent>())
        val send = session(BuiltIn(CompletableDeferred()), events)

        val request = call("small", id = 2)
        val body = send(request)

        assertFalse(toolResult(body)["isError"]?.jsonPrimitive?.boolean ?: false)
        val event = events.single()
        assertNull(event.capHit)
        assertEquals(request.toByteArray().size, event.requestBytes)
        assertEquals(body.toByteArray().size, event.responseBytes)
    }

    @Test
    fun `a self-capping provider is not cut off by routing and its own cap hit is recorded`() =
        testApplication {
            val events = Collections.synchronizedList(mutableListOf<ToolCallEvent>())
            val send = session(SelfCapping(), events)

            val fine = toolResult(send(call("slow_but_fine", id = 2)))
            assertFalse(fine["isError"]?.jsonPrimitive?.boolean ?: false)
            assertNull(events[0].capHit)

            send(call("hang", id = 3))
            assertEquals(CapHit.TIMEOUT, events[1].capHit)
        }
}
