package com.rousecontext.sampleprovider

import com.rousecontext.provider.McpProviderSession
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Progress
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.util.Base64
import java.util.Collections
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Drives every sample tool through the real provider session path
 * ([McpProviderSession] over real sockets) with the SDK's stdio client.
 */
class SampleToolsTest {

    /** A regression in teardown must fail here, not hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val crashed = CompletableDeferred<Unit>()
    private val hangCancelled = CompletableDeferred<Unit>()
    private val tools = SampleTools(
        tick = 50.milliseconds,
        crash = { crashed.complete(Unit) },
        onHangCancelled = { hangCancelled.complete(Unit) }
    )

    private suspend fun CoroutineScope.client(): Client {
        val (providerEnd, rouseEnd) = LoopbackSockets.pair()
        launch(Dispatchers.IO) {
            McpProviderSession.serve(
                SampleProviderServer.create(tools),
                providerEnd.getInputStream(),
                providerEnd.getOutputStream()
            )
        }
        return Client(Implementation("test-rouse", "1.0")).apply {
            connect(
                StdioClientTransport(
                    input = rouseEnd.getInputStream().asSource().buffered(),
                    output = rouseEnd.getOutputStream().asSink().buffered()
                )
            )
        }
    }

    private fun CallToolResult.text(): String = (content.single() as TextContent).text!!

    private fun test(block: suspend CoroutineScope.(Client) -> Unit) = runBlocking {
        val client = client()
        withTimeout(30_000) { block(client) }
        client.close()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `lists all eight tools`() = test { client ->
        assertEquals(
            setOf(
                "echo",
                "slow_count",
                "get_image",
                "read_big_text",
                "fail",
                "hang",
                "oversize",
                "crash"
            ),
            client.listTools().tools.map { it.name }.toSet()
        )
    }

    @Test
    fun `echo returns its text`() = test { client ->
        assertEquals("héllo", client.callTool("echo", mapOf("text" to "héllo")).text())
    }

    @Test
    fun `slow_count reports progress once per tick`() = test { client ->
        val progress = Collections.synchronizedList(mutableListOf<Progress>())
        val result = client.callTool(
            name = "slow_count",
            arguments = mapOf("seconds" to 3),
            options = RequestOptions(onProgress = { progress += it })
        )
        assertEquals("Counted to 3.", result.text())
        assertEquals(listOf(1.0, 2.0, 3.0), progress.map { it.progress })
        assertTrue(progress.all { it.total == 3.0 })
    }

    @Test
    fun `get_image returns a valid PNG`() = test { client ->
        val result = client.callTool("get_image", mapOf("size" to 64))
        val image = result.content.single() as ImageContent
        assertEquals("image/png", image.mimeType)
        val bytes = Base64.getDecoder().decode(image.data)
        val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        assertArrayEquals(signature, bytes.copyOfRange(0, 8))
        val header = java.nio.ByteBuffer.wrap(bytes)
        assertEquals("IHDR", String(bytes, 12, 4, Charsets.US_ASCII))
        assertEquals(64, header.getInt(16))
        assertEquals(64, header.getInt(20))
        // IDAT inflates to one filter byte + 64 RGB pixels per row.
        val idatLength = header.getInt(33)
        assertEquals("IDAT", String(bytes, 37, 4, Charsets.US_ASCII))
        val inflater = java.util.zip.Inflater().apply { setInput(bytes, 41, idatLength) }
        val raw = ByteArray(64 * (1 + 64 * 3) + 1)
        assertEquals(64 * (1 + 64 * 3), inflater.inflate(raw))
        assertTrue(inflater.finished())
    }

    @Test
    fun `read_big_text serves consistent ranges`() = test { client ->
        val head = client.callTool("read_big_text", mapOf("offset" to 0, "length" to 200))
        val meta = Json.parseToJsonElement(head.text()).jsonObject
        val total = meta["total_length"]!!.jsonPrimitive.int
        assertTrue("about 10 MB of text", total > 10_000_000)
        val first = meta["text"]!!.jsonPrimitive.content
        assertEquals(200, first.length)
        assertEquals(200, meta["next_offset"]!!.jsonPrimitive.int)

        // Overlapping read agrees with the first one.
        val overlap = Json.parseToJsonElement(
            client.callTool("read_big_text", mapOf("offset" to 100, "length" to 100)).text()
        ).jsonObject["text"]!!.jsonPrimitive.content
        assertEquals(first.substring(100, 200), overlap)

        // Reading past the end is clamped.
        val tail = Json.parseToJsonElement(
            client.callTool("read_big_text", mapOf("offset" to total - 10, "length" to 100))
                .text()
        ).jsonObject
        assertEquals(10, tail["text"]!!.jsonPrimitive.content.length)
    }

    @Test
    fun `fail returns a tool error`() = test { client ->
        val result = client.callTool("fail", emptyMap())
        assertEquals(true, result.isError)
    }

    @Test
    fun `hang honours cancellation`() = test { client ->
        runCatching { withTimeout(500) { client.callTool("hang", emptyMap()) } }
        withTimeout(5_000) { hangCancelled.await() }
    }

    @Test
    fun `oversize returns more than 4 MB`() = test { client ->
        val text = client.callTool("oversize", emptyMap()).text()
        assertTrue(text.toByteArray().size > 4 * 1024 * 1024)
    }

    @Test
    fun `crash invokes the process killer`() = test { client ->
        launch { runCatching { client.callTool("crash", emptyMap()) } }
        withTimeout(5_000) { crashed.await() }
    }
}
