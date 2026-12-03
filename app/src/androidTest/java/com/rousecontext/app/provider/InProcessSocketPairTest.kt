package com.rousecontext.app.provider

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rousecontext.integrations.external.ExternalProviderConnection
import com.rousecontext.integrations.external.ParcelSocketLink
import com.rousecontext.integrations.external.ProviderException
import com.rousecontext.integrations.external.ProviderLinkFactory
import com.rousecontext.integrations.external.ToolLimits
import com.rousecontext.provider.McpProviderSession
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The host stack over a REAL `ParcelFileDescriptor.createSocketPair()` with an
 * in-process provider session (the library's [McpProviderSession]) on the
 * other end: no Binder, so it isolates the socket, framing, shutdown and cap
 * behaviour on a real kernel socket.
 */
@RunWith(AndroidJUnit4::class)
class InProcessSocketPairTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val empty = JsonObject(emptyMap())
    private val providerEnds = CopyOnWriteArrayList<ParcelFileDescriptor>()
    private val hangCancelled = CompletableDeferred<Unit>()

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun server() = Server(
        Implementation("in-process", "1.0"),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(false)))
    ).apply {
        addTool("echo", "Echo", ToolSchema()) { r ->
            CallToolResult(
                listOf(TextContent(r.arguments?.get("text")?.jsonPrimitive?.content.orEmpty()))
            )
        }
        addTool("big", "size bytes", ToolSchema()) { r ->
            CallToolResult(
                listOf(
                    TextContent(
                        "x".repeat(
                            r.arguments?.get("size")?.jsonPrimitive?.int ?: 0
                        )
                    )
                )
            )
        }
        addTool("hang", "Never returns", ToolSchema()) { _ ->
            try {
                awaitCancellation()
            } finally {
                hangCancelled.complete(Unit)
            }
        }
    }

    private val links = ProviderLinkFactory {
        val pair = ParcelFileDescriptor.createSocketPair()
        val providerEnd = pair[1]
        providerEnds += providerEnd
        val input = ParcelFileDescriptor.AutoCloseInputStream(providerEnd.dup())
        val output = ParcelFileDescriptor.AutoCloseOutputStream(providerEnd.dup())
        scope.launch { McpProviderSession.serve(server(), input, output) }
        ParcelSocketLink(pair[0])
    }

    private fun connection(timeoutMs: Long = 10_000, limits: ToolLimits = ToolLimits.DEFAULT) =
        ExternalProviderConnection(
            providerName = "InProcess",
            linkFactory = links,
            scope = scope,
            clientVersion = "device-test",
            toolLimits = { limits },
            callTimeoutMs = timeoutMs
        )

    private fun CallToolResult.text() = (content.single() as TextContent).text

    @Test
    fun threeMegabytesCrossTheSocket() = runBlocking {
        val connection = connection()
        val text = connection.callTool(
            "big",
            buildJsonObject {
                put("size", 3 * 1024 * 1024)
            },
            empty
        ).text()
        assertEquals(3 * 1024 * 1024, text.length)
        connection.disconnect()
    }

    @Test
    fun overTheCapIsAToolErrorAndTheSocketSurvives() = runBlocking {
        val connection = connection()
        try {
            connection.callTool("big", buildJsonObject { put("size", 5 * 1024 * 1024) }, empty)
            throw AssertionError("over the 4 MiB cap")
        } catch (e: ProviderException.ResponseTooLarge) {
            assertTrue(e.message!!.contains("4194304-byte limit"))
        }
        assertEquals(
            "ok",
            connection.callTool(
                "echo",
                buildJsonObject {
                    put("text", "ok")
                },
                empty
            ).text()
        )
        connection.disconnect()
    }

    @Test
    fun timeoutCancelsTheProviderHandler() = runBlocking {
        val connection = connection(timeoutMs = 1_000)
        try {
            connection.callTool("hang", empty, empty)
            throw AssertionError("must time out")
        } catch (_: ProviderException.TimedOut) {
            // expected
        }
        withTimeout(5_000) { hangCancelled.await() }
        connection.disconnect()
    }

    @Test
    fun providerEofFailsTheCallAndTheNextCallReconnects() = runBlocking {
        val connection = connection()
        val pending = scope.async {
            runCatching { connection.callTool("hang", empty, empty) }
        }
        withTimeout(5_000) { while (providerEnds.isEmpty()) kotlinx.coroutines.delay(10) }
        kotlinx.coroutines.delay(300)
        // The provider side dies: shut its socket down (a closed fd alone would
        // not wake Rouse's blocked reader; the shutdown is what reaches it).
        try {
            Os.shutdown(providerEnds.first().fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (_: ErrnoException) {
        }
        val failure = withTimeout(5_000) { pending.await() }.exceptionOrNull()
        assertTrue("$failure", failure is ProviderException.Stopped)
        assertEquals(
            "next",
            connection.callTool(
                "echo",
                buildJsonObject {
                    put("text", "next")
                },
                empty
            ).text()
        )
        assertEquals(2, providerEnds.size)
        connection.disconnect()
    }
}
