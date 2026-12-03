package com.rousecontext.integrations.external

import com.rousecontext.provider.McpProviderSession
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

/**
 * An in-process stand-in for a provider app: each [open] makes a real pair of
 * loopback TCP sockets (the JVM stand-in for `createSocketPair()`), serves a
 * fresh SDK [Server] on one end with the library's [McpProviderSession], and
 * hands Rouse the other end as a [ProviderLink]. [crash] kills the "process":
 * the provider end is closed abruptly and the death callbacks run.
 *
 * Tools mirror `:sample-provider`: echo, echo_meta, slow_count, big, fail,
 * hang, crash.
 */
class FakeProvider(private val scope: CoroutineScope) : ProviderLinkFactory {

    val opens = AtomicInteger(0)
    val closes = AtomicInteger(0)
    val hangCancelled = CompletableDeferred<Unit>()
    val hangStarted = CompletableDeferred<Unit>()

    /** When set, [open] throws it instead of connecting (e.g. an unsupported version). */
    @Volatile
    var failOpenWith: ProviderException? = null

    private val links = CopyOnWriteArrayList<FakeLink>()

    override suspend fun open(): ProviderLink {
        failOpenWith?.let { throw it }
        opens.incrementAndGet()
        val (rouseEnd, providerEnd) = loopbackPair()
        val link = FakeLink(rouseEnd, providerEnd)
        links += link
        scope.launch(Dispatchers.IO) {
            try {
                McpProviderSession.serve(
                    server(),
                    providerEnd.getInputStream(),
                    providerEnd.getOutputStream()
                )
            } finally {
                providerEnd.close()
            }
        }
        return link
    }

    /** Simulates the provider process dying. */
    fun crash() {
        links.forEach { it.die() }
    }

    private fun server(): Server {
        val server = Server(
            Implementation("fake-provider", "1.0"),
            ServerOptions(
                capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(false))
            )
        )
        server.addTool("echo", "Echo", ToolSchema()) { request ->
            text(request.arguments?.get("text")?.jsonPrimitive?.content.orEmpty())
        }
        server.addTool("echo_meta", "Returns the request _meta", ToolSchema()) { request ->
            text(request.meta?.json?.toString() ?: "{}")
        }
        server.addTool("slow_count", "Counts with progress", ToolSchema()) { request ->
            val count = request.arguments?.get("count")?.jsonPrimitive?.int ?: 3
            val token = request.meta?.progressToken
            for (i in 1..count) {
                delay(TICK_MS)
                if (token != null) {
                    notification(
                        ProgressNotification(
                            ProgressNotificationParams(token, i.toDouble(), count.toDouble())
                        )
                    )
                }
            }
            text("Counted to $count.")
        }
        server.addTool("big", "Returns `size` bytes of text", ToolSchema()) { request ->
            text("b".repeat(request.arguments?.get("size")?.jsonPrimitive?.int ?: 0))
        }
        server.addTool("fail", "Tool error", ToolSchema()) { _ ->
            CallToolResult(content = listOf(TextContent("failed on purpose")), isError = true)
        }
        server.addTool("hang", "Never returns", ToolSchema()) { _ ->
            hangStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                hangCancelled.complete(Unit)
            }
        }
        server.addTool("crash", "Kills the provider mid-call", ToolSchema()) { _ ->
            crash()
            awaitCancellation()
        }
        return server
    }

    private fun text(value: String) = CallToolResult(content = listOf(TextContent(value)))

    private inner class FakeLink(private val rouseEnd: Socket, private val providerEnd: Socket) :
        ProviderLink {
        @Volatile
        private var deathCallback: (() -> Unit)? = null

        override val input: InputStream = object : InputStream() {
            private val delegate = rouseEnd.getInputStream()
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
            override fun close() {
                // Like Os.shutdown on the device: wakes a blocked read.
                rouseEnd.close()
            }
        }
        override val output: OutputStream = rouseEnd.getOutputStream()

        override fun onDeath(block: () -> Unit) {
            deathCallback = block
        }

        fun die() {
            providerEnd.close()
            deathCallback?.invoke()
        }

        override fun close() {
            closes.incrementAndGet()
            rouseEnd.close()
        }
    }

    companion object {
        const val TICK_MS = 20L

        fun loopbackPair(): Pair<Socket, Socket> =
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use {
                val client = Socket(InetAddress.getLoopbackAddress(), it.localPort)
                client to it.accept()
            }
    }
}
