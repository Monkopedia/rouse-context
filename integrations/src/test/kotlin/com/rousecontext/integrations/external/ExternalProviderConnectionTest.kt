package com.rousecontext.integrations.external

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The host side of one provider over real loopback sockets, against a real
 * provider session (the library's [com.rousecontext.provider.McpProviderSession]).
 */
class ExternalProviderConnectionTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val empty = JsonObject(emptyMap())

    private fun CoroutineScope.connection(
        provider: ProviderLinkFactory,
        limits: ToolLimits = ToolLimits.DEFAULT,
        preCheck: suspend () -> Unit = {},
        callTimeoutMs: Long = 5_000,
        idleUnbindMs: Long = 60_000,
        maxMessageBytes: Int = ExternalProviderPolicy.HOST_MAX_MESSAGE_BYTES,
        maxToolListBytes: Int = ExternalProviderPolicy.MAX_TOOL_LIST_BYTES
    ) = ExternalProviderConnection(
        providerName = "Fake",
        linkFactory = provider,
        scope = this,
        clientVersion = "test",
        toolLimits = { limits },
        preCheck = preCheck,
        callTimeoutMs = callTimeoutMs,
        idleUnbindMs = idleUnbindMs,
        maxMessageBytes = maxMessageBytes,
        maxToolListBytes = maxToolListBytes
    )

    private fun CallToolResult.text() = (content.single() as TextContent).text

    private fun args(vararg pairs: Pair<String, Any>) = buildJsonObject {
        pairs.forEach { (k, v) ->
            when (v) {
                is Int -> put(k, v)
                else -> put(k, v.toString())
            }
        }
    }

    @Test
    fun `binds on demand, lists tools live and forwards a call`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider)
        assertEquals(0, provider.opens.get())

        val tools = connection.listTools().map { it.name }
        assertTrue(tools.containsAll(listOf("echo", "slow_count", "hang", "crash")))
        assertEquals(1, provider.opens.get())

        val result = connection.callTool("echo", args("text" to "hi"), empty)
        assertEquals("hi", result.text())
        assertEquals("one binding serves every call", 1, provider.opens.get())

        connection.disconnect()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `the caller meta reaches the provider and progress is routed back`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider)
        val meta = CallerInfo("abc", null).toMeta()
        val echoed = connection.callTool("echo_meta", empty, meta).text()
        assertTrue(echoed, echoed.contains("\"com.rousecontext/caller\""))
        assertTrue(echoed, echoed.contains("\"client_id\":\"abc\""))
        assertFalse(echoed, echoed.contains("client_name"))

        val progress = CopyOnWriteArrayList<ProgressNotificationParams>()
        val counted = connection.callTool("slow_count", args("count" to 3), empty) {
            progress += it
        }
        assertEquals("Counted to 3.", counted.text())
        assertEquals(listOf(1.0, 2.0, 3.0), progress.map { it.progress })

        connection.disconnect()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a provider tool error is passed through as a tool error`() = runBlocking {
        val provider = FakeProvider(this)
        val result = connection(provider).callTool("fail", empty, empty)
        assertEquals(true, result.isError)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a call past the timeout fails and the provider is told to cancel`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider, callTimeoutMs = 300)
        try {
            connection.callTool("hang", empty, empty)
            fail("hang must time out")
        } catch (e: ProviderException.TimedOut) {
            assertTrue(e.message!!.contains("Fake"))
        }
        withTimeout(5_000) { provider.hangCancelled.await() }
        // The session survives: the next call works on the same binding.
        assertEquals("ok", connection.callTool("echo", args("text" to "ok"), empty).text())
        assertEquals(1, provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `cancelling the caller sends a cancel to the provider`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider)
        val call = async { connection.callTool("hang", empty, empty) }
        withTimeout(5_000) { provider.hangStarted.await() }
        call.cancelAndJoin()
        withTimeout(5_000) { provider.hangCancelled.await() }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a response over the tool's limit becomes an error`() = runBlocking {
        val provider = FakeProvider(this)
        val limits = ToolLimits.parse(listOf("big=1000"))
        val connection = connection(provider, limits = limits)
        assertEquals(500, connection.callTool("big", args("size" to 500), empty).text().length)
        try {
            connection.callTool("big", args("size" to 2_000), empty)
            fail("over the limit")
        } catch (e: ProviderException.ResponseTooLarge) {
            assertTrue(e.message!!, e.message!!.contains("1000-byte limit"))
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a 5 MiB response is refused by the 4 MiB ceiling`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider)
        try {
            connection.callTool("big", args("size" to 5 * 1024 * 1024), empty)
            fail("over the ceiling")
        } catch (e: ProviderException.ResponseTooLarge) {
            assertTrue(e.message!!, e.message!!.contains("4194304-byte limit"))
        }
        // Refusing one response does not cost the connection.
        assertEquals("still", connection.callTool("echo", args("text" to "still"), empty).text())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a message over the framing limit resets only this connection`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider, maxMessageBytes = 64 * 1024)
        try {
            connection.callTool("big", args("size" to 100_000), empty)
            fail("over the framing limit")
        } catch (e: ProviderException.MessageTooLarge) {
            assertTrue(e.message!!.contains("Fake"))
        }
        assertEquals("again", connection.callTool("echo", args("text" to "again"), empty).text())
        assertEquals("a fresh binding after the reset", 2, provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a crash mid-call is a Stopped error and the next call rebinds`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider)
        try {
            connection.callTool("crash", empty, empty)
            fail("crash must fail the call")
        } catch (e: ProviderException.Stopped) {
            assertTrue(e.message!!.contains("Fake stopped"))
        }
        assertEquals("back", connection.callTool("echo", args("text" to "back"), empty).text())
        assertEquals(2, provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `an unsupported protocol version is reported and never connects`() = runBlocking {
        val provider = FakeProvider(this)
        provider.failOpenWith = ProviderException.UnsupportedProtocol("Fake", 0)
        try {
            connection(provider).callTool("echo", empty, empty)
            fail("must refuse")
        } catch (e: ProviderException.UnsupportedProtocol) {
            assertTrue(e.message!!, e.message!!.contains("Fake needs an update"))
        }
        assertEquals(0, provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a provider blocked while bound is torn down and refused`() = runBlocking {
        val provider = FakeProvider(this)
        var blocked = false
        val connection = connection(
            provider,
            preCheck = { if (blocked) throw ProviderException.Blocked("Fake") }
        )
        connection.callTool("echo", args("text" to "x"), empty)
        assertTrue(connection.isConnected)

        blocked = true
        try {
            connection.callTool("echo", args("text" to "x"), empty)
            fail("blocked")
        } catch (e: ProviderException.Blocked) {
            assertTrue(e.message!!.contains("blocked"))
        }
        assertFalse(connection.isConnected)
        assertEquals(1, provider.closes.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `an idle connection is unbound and the next call rebinds`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider, idleUnbindMs = 100)
        connection.callTool("echo", args("text" to "1"), empty)
        withTimeout(5_000) {
            while (provider.closes.get() == 0) delay(10)
        }
        assertFalse(connection.isConnected)
        assertEquals("2", connection.callTool("echo", args("text" to "2"), empty).text())
        assertEquals(2, provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `calls run concurrently over one socket`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider)
        val hang = async { runCatching { connection.callTool("hang", empty, empty) } }
        withTimeout(5_000) { provider.hangStarted.await() }
        // A hung call does not block others on the same connection.
        assertEquals("free", connection.callTool("echo", args("text" to "free"), empty).text())
        hang.cancelAndJoin()
        coroutineContext.cancelChildren()
    }

    @Test
    fun `the host framing limit is 8 MiB, under the library's 32 MiB`() = runBlocking {
        assertEquals(8 * 1024 * 1024, ExternalProviderPolicy.HOST_MAX_MESSAGE_BYTES)
        // The default connection uses it: a 9 MiB response is cut off in framing.
        val provider = FakeProvider(this)
        val connection = connection(provider)
        try {
            connection.callTool("big", args("size" to 9 * 1024 * 1024), empty)
            fail("over the framing limit")
        } catch (e: ProviderException.MessageTooLarge) {
            assertTrue(e.message!!, e.message!!.contains("8388608-byte limit"))
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a tool list over the total byte cap fails this integration`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider, maxToolListBytes = 300)
        try {
            connection.listTools()
            fail("over the tool-list cap")
        } catch (e: ProviderException.ToolListTooLarge) {
            assertTrue(e.message!!, e.message!!.contains("over 300 bytes"))
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `the byte cap is summed across pages`() = runBlocking {
        // Each page is small on its own; together they pass the cap.
        val tool = """{"name":"t","description":"${"d".repeat(
            200
        )}","inputSchema":{"type":"object"}}"""
        val provider = RawProvider(this) { cursor ->
            val next = (cursor?.toInt() ?: 0) + 1
            """{"tools":[$tool],"nextCursor":"$next"}"""
        }
        val connection = connection(provider, maxToolListBytes = 1_000)
        try {
            connection.listTools()
            fail("over the tool-list cap")
        } catch (e: ProviderException.ToolListTooLarge) {
            assertTrue(e.message!!, e.message!!.contains("over 1000 bytes"))
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `endless tools-list pages stop at the page cap`() = runBlocking {
        val provider = RawProvider(this) { cursor ->
            """{"tools":[],"nextCursor":"${(cursor?.toInt() ?: 0) + 1}"}"""
        }
        try {
            connection(provider).listTools()
            fail("endless pages")
        } catch (e: ProviderException.ToolListTooLarge) {
            assertTrue(
                e.message!!,
                e.message!!.contains("more than ${ExternalProviderPolicy.MAX_TOOL_PAGES} pages")
            )
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a provider that stops reading cannot block a call past the timeout`() = runBlocking {
        val provider = RawProvider(this, stopReadingAfterToolsList = true)
        val connection = connection(provider, callTimeoutMs = 1_000)
        connection.listTools() // answered; from now on nothing is read
        val started = System.nanoTime()
        try {
            // Far more than the socket buffers hold, so the write blocks.
            connection.callTool("echo", args("text" to "x".repeat(4 * 1024 * 1024)), empty)
            fail("the blocked write must time out")
        } catch (e: ProviderException.TimedOut) {
            assertTrue(e.message!!.contains("Fake"))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $elapsedMs ms", elapsedMs < 5_000)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a connect that never finishes is bounded by the call timeout`() = runBlocking {
        val hung = ProviderLinkFactory { kotlinx.coroutines.awaitCancellation() }
        val connection = connection(hung, callTimeoutMs = 500)
        val started = System.nanoTime()
        try {
            connection.callTool("echo", empty, empty)
            fail("must time out")
        } catch (e: ProviderException) {
            assertTrue(
                "${e.javaClass}",
                e is ProviderException.TimedOut || e is ProviderException.StartFailed
            )
        }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `an outer timeout is not swallowed as a provider timeout`() = runBlocking {
        val provider = FakeProvider(this)
        val connection = connection(provider, callTimeoutMs = 10_000)
        // The CALLER's timeout must surface as the caller's own cancellation,
        // not be turned into this provider's TimedOut error.
        val result = withTimeoutOrNull(300) { connection.callTool("hang", empty, empty) }
        assertEquals(null, result)
        withTimeout(5_000) { provider.hangCancelled.await() }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `calls racing the idle unbind never lose their connection`() = runBlocking {
        // Multi-threaded, with an idle timeout of zero: every call that ends
        // with nothing else in flight schedules an immediate unbind, which
        // races the next call between getting the connection and starting.
        val provider = FakeProvider(this)
        val workers = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val connection = workers.connection(provider, idleUnbindMs = 0)
        val calls = (1..4).map { worker ->
            workers.async {
                repeat(100) { i ->
                    val text = "$worker-$i"
                    assertEquals(
                        text,
                        connection.callTool("echo", args("text" to text), empty).text()
                    )
                }
            }
        }
        try {
            calls.forEach { it.await() }
        } finally {
            workers.cancel()
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `caller info only carries the client name when shared`() {
        val hidden = CallerInfo.of("ext-1", "client", "Claude", shareClientName = false)
        val shown = CallerInfo.of("ext-1", "client", "Claude", shareClientName = true)
        assertEquals(null, hidden.clientName)
        assertEquals("Claude", shown.clientName)
        assertEquals(hidden.clientId, shown.clientId)
        val meta = shown.toMeta()[ExternalProviderPolicy.CALLER_META_KEY]!!.jsonObject
        assertEquals(JsonPrimitive("Claude"), meta["client_name"])
        assertFalse("the raw client id never leaves Rouse", meta.toString().contains("\"client\""))
        // Per provider: the same client looks unrelated to two providers.
        val other = CallerInfo.of("ext-2", "client", null, shareClientName = false)
        assertTrue(other.clientId != shown.clientId)
        assertEquals(32, shown.clientId!!.length)
        assertEquals(shown.clientId, meta["client_id"]!!.jsonPrimitive.content)
    }
}
