package com.rousecontext.provider

import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * End-to-end over real sockets: the SDK's own stdio CLIENT transport talks to
 * an SDK [Server] served by [McpProviderSession]. Using the SDK's stdio client
 * (not our transport on both ends) is what proves the framing is the standard
 * MCP stdio framing rather than something merely self-consistent.
 */
class McpProviderSessionTest {

    /** A regression in teardown must fail here, not hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val hangStarted = CompletableDeferred<Unit>()
    private val hangCancelled = CompletableDeferred<Unit>()

    private fun testServer(): Server {
        val server = Server(
            Implementation("test-provider", "1.0"),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false)
                )
            )
        )
        server.addTool("echo", "Echo text back", ToolSchema()) { request ->
            val text = request.arguments?.get("text")?.jsonPrimitive?.content.orEmpty()
            CallToolResult(content = listOf(TextContent(text)))
        }
        server.addTool("big", "Returns a large body", ToolSchema()) { request ->
            val size = request.arguments?.get("size")?.jsonPrimitive?.content?.toInt() ?: 0
            CallToolResult(content = listOf(TextContent("b".repeat(size))))
        }
        server.addTool("hang", "Never returns", ToolSchema()) { _ ->
            hangStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                hangCancelled.complete(Unit)
            }
        }
        return server
    }

    private suspend fun CoroutineScope.connectedClient(): Pair<Client, Socket> {
        val (providerEnd, rouseEnd) = LoopbackSockets.pair()
        launch(Dispatchers.IO) {
            McpProviderSession.serve(
                testServer(),
                providerEnd.getInputStream(),
                providerEnd.getOutputStream()
            )
        }
        val client = Client(Implementation("test-rouse", "1.0"))
        client.connect(
            StdioClientTransport(
                input = rouseEnd.getInputStream().asSource().buffered(),
                output = rouseEnd.getOutputStream().asSink().buffered()
            )
        )
        return client to rouseEnd
    }

    @Test
    fun `tools list and call round trip`() = runBlocking {
        val (client, _) = connectedClient()

        val tools = client.listTools().tools.map { it.name }.toSet()
        val result = client.callTool("echo", mapOf("text" to "hi ☃\nthere"))

        assertEquals(setOf("echo", "big", "hang"), tools)
        assertEquals("hi ☃\nthere", (result.content.single() as TextContent).text)
        client.close()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `large messages cross the socket intact in both directions`() = runBlocking {
        val (client, _) = connectedClient()
        val bigArgument = "a".repeat(3 * 1024 * 1024)
        val bigResponse = 8 * 1024 * 1024

        val echoed = client.callTool("echo", mapOf("text" to bigArgument))
        val big = client.callTool("big", mapOf("size" to bigResponse))

        assertEquals(bigArgument, (echoed.content.single() as TextContent).text)
        assertEquals(bigResponse, (big.content.single() as TextContent).text!!.length)
        client.close()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a client-side cancel reaches the provider's handler`() = runBlocking {
        val (client, _) = connectedClient()

        // A withTimeout around the call makes the SDK client (0.11.1) send
        // notifications/cancelled for the in-flight request. NOTE: a plain
        // Job.cancel() of the caller does NOT, and RequestOptions.timeout does
        // not fire at all, so Rouse's host (#850) must send the cancel itself.
        val timedOut = runCatching {
            withTimeout(1_000) { client.callTool("hang", emptyMap()) }
        }
        assertTrue(timedOut.exceptionOrNull() is TimeoutCancellationException)
        assertTrue(hangStarted.isCompleted)

        withTimeout(5_000) { hangCancelled.await() }
        // The session survives a cancelled call.
        val after = withTimeout(5_000) {
            client.callTool("echo", mapOf("text" to "still here"))
        }
        assertEquals("still here", (after.content.single() as TextContent).text)
        client.close()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `EOF from Rouse ends the session and cancels in-flight calls`() = runBlocking {
        val (providerEnd, rouseEnd) = LoopbackSockets.pair()
        val served = async(Dispatchers.IO) {
            McpProviderSession.serve(
                testServer(),
                providerEnd.getInputStream(),
                providerEnd.getOutputStream()
            )
        }
        val client = Client(Implementation("test-rouse", "1.0"))
        client.connect(
            StdioClientTransport(
                input = rouseEnd.getInputStream().asSource().buffered(),
                output = rouseEnd.getOutputStream().asSink().buffered()
            )
        )
        launch {
            runCatching { client.callTool("hang", emptyMap()) }
        }
        withTimeout(5_000) { hangStarted.await() }

        rouseEnd.shutdownOutput()

        withTimeout(5_000) {
            hangCancelled.await()
            served.await()
        }
        assertTrue(served.isCompleted)
        coroutineContext.cancelChildren()
    }
}
