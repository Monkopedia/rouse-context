package com.rousecontext.integrations.external

import com.rousecontext.mcp.core.DeviceCodeManager
import com.rousecontext.mcp.core.InMemoryProviderRegistry
import com.rousecontext.mcp.core.InMemoryTokenStore
import com.rousecontext.mcp.core.configureMcpRouting
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * End to end through Rouse's real MCP HTTP routing: a request on the
 * integration's URL reaches [ExternalProviderProxy], crosses a real socket to a
 * real provider session, and comes back. Covers the live tool list, the
 * caller `_meta`, client-initiated cancellation, and failure isolation.
 */
class ExternalProviderRoutingTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val providerScope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() {
        providerScope.cancel()
    }

    private val integrationId = "ext-0123456789ab"

    private val initializeParams =
        """{"protocolVersion":"2025-03-26","capabilities":{}""" +
            ""","clientInfo":{"name":"test","version":"1.0"}}"""

    private fun rpc(method: String, params: String? = null, id: Int? = null) =
        """{"jsonrpc":"2.0","method":"$method"""" +
            (if (params != null) ""","params":$params""" else "") +
            (if (id != null) ""","id":$id""" else "") + "}"

    private class Session(
        val client: HttpClient,
        val token: String,
        val sessionId: String,
        val proxy: ExternalProviderProxy
    ) {
        suspend fun post(body: String) = client.post("/mcp") {
            header("Authorization", "Bearer $token")
            header("Mcp-Session-Id", sessionId)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.bodyAsText()
    }

    private fun routed(
        provider: FakeProvider,
        shareName: Boolean = false,
        callTimeoutMs: Long = 5_000,
        block: suspend (Session) -> Unit
    ) = testApplication {
        val connection = ExternalProviderConnection(
            providerName = "Fake",
            linkFactory = provider,
            scope = providerScope,
            clientVersion = "test",
            callTimeoutMs = callTimeoutMs
        )
        val proxy = ExternalProviderProxy(
            id = integrationId,
            displayName = "Fake",
            connection = connection,
            shareClientName = { shareName }
        )
        val registry = InMemoryProviderRegistry()
        registry.register(integrationId, proxy)
        registry.setEnabled(integrationId, true)
        val tokenStore = InMemoryTokenStore()
        val token = tokenStore.createTokenPair(integrationId, "client-A", "Claude").accessToken
        application {
            configureMcpRouting(
                registry = registry,
                tokenStore = tokenStore,
                deviceCodeManager = DeviceCodeManager(tokenStore = tokenStore),
                hostname = "test.rousecontext.com",
                integration = integrationId,
                serverVersion = "test"
            )
        }
        val init = client.post("/mcp") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(rpc("initialize", initializeParams, id = 1))
        }
        block(Session(client, token, init.headers["Mcp-Session-Id"]!!, proxy))
        connection.disconnect()
    }

    @Test
    fun `tools are listed live and calls are proxied`() = routed(FakeProvider(providerScope)) {
        val tools = it.post(rpc("tools/list", id = 2))
        assertTrue(tools, tools.contains("\"slow_count\""))
        val echo = it.post(rpc("tools/call", """{"name":"echo","arguments":{"text":"hey"}}""", 3))
        assertTrue(echo, echo.contains("\"hey\""))
    }

    @Test
    fun `tool descriptions are remembered from the last live listing`() =
        routed(FakeProvider(providerScope)) {
            assertNull(it.proxy.toolDescription("echo"))
            it.post(rpc("tools/list", id = 2))
            assertEquals("Echo", it.proxy.toolDescription("echo"))
            assertNull(it.proxy.toolDescription("no_such_tool"))
        }

    @Test
    fun `the provider gets an opaque caller id and no name by default`() =
        routed(FakeProvider(providerScope)) {
            val body = it.post(rpc("tools/call", """{"name":"echo_meta","arguments":{}}""", 2))
            assertTrue(body, body.contains("com.rousecontext/caller"))
            assertTrue(body, body.contains("client_id"))
            assertFalse(body, body.contains("client-A"))
            assertFalse(body, body.contains("client_name"))
            assertFalse("no bearer token reaches the provider", body.contains(it.token))
        }

    @Test
    fun `the client name is passed only when the user allowed it`() =
        routed(FakeProvider(providerScope), shareName = true) {
            val body = it.post(rpc("tools/call", """{"name":"echo_meta","arguments":{}}""", 2))
            assertTrue(body, body.contains("client_name"))
            assertTrue(body, body.contains("Claude"))
        }

    @Test
    fun `a client cancel reaches the provider`() {
        val provider = FakeProvider(providerScope)
        // The call timeout is far beyond the waits below, so only the client's
        // notifications/cancelled can end the hang in time. (With a short
        // timeout this test passed via the timeout path: #856 review, B3.)
        routed(provider, callTimeoutMs = 60_000) { session ->
            kotlinx.coroutines.coroutineScope {
                val call = async {
                    session.post(rpc("tools/call", """{"name":"hang","arguments":{}}""", 7))
                }
                withTimeout(5_000) { provider.hangStarted.await() }
                val cancelledAt = System.nanoTime()
                session.post(rpc("notifications/cancelled", """{"requestId":7,"reason":"user"}"""))
                withTimeout(5_000) { provider.hangCancelled.await() }
                val body = withTimeout(5_000) { call.await() }
                val elapsedMs = (System.nanoTime() - cancelledAt) / 1_000_000
                assertTrue("took $elapsedMs ms", elapsedMs < 5_000)
                assertTrue(body, body.contains("Fake: the request was cancelled."))
                assertFalse(body, body.contains("didn't respond"))
                assertTrue(body, body.contains("\"isError\":true"))
            }
        }
    }

    @Test
    fun `a crash is a tool error for this integration and the next call recovers`() =
        routed(FakeProvider(providerScope)) {
            val crashed = it.post(rpc("tools/call", """{"name":"crash","arguments":{}}""", 2))
            assertTrue(crashed, crashed.contains("\"isError\":true"))
            assertTrue(crashed, crashed.contains("Fake stopped"))
            val echo = it.post(
                rpc("tools/call", """{"name":"echo","arguments":{"text":"up"}}""", 3)
            )
            assertTrue(echo, echo.contains("\"up\""))
        }

    @Test
    fun `an unsupported provider says it needs an update`() {
        val provider = FakeProvider(providerScope)
        provider.failOpenWith = ProviderException.UnsupportedProtocol("Fake", 0)
        routed(provider) {
            val list = it.post(rpc("tools/list", id = 2))
            assertTrue(list, list.contains("Fake needs an update"))
            val call = it.post(rpc("tools/call", """{"name":"echo","arguments":{}}""", 3))
            assertTrue(call, call.contains("Fake needs an update"))
            assertTrue(call, call.contains("\"isError\":true"))
        }
    }
}
