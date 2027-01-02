package com.rousecontext.app.support

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [RelayCrashSender] against a loopback socket (issue #516). */
@RunWith(RobolectricTestRunner::class)
class RelayCrashSenderTest {

    @Test
    fun `posts the body and nothing that describes the device`() {
        val (outcome, request) = exchange("202 Accepted", """{"a":"é"}""")

        assertEquals(SendOutcome.DONE, outcome)
        assertTrue(request, request.startsWith("POST /crash HTTP/1.1"))
        assertTrue(request, request.endsWith("""{"a":"é"}"""))
        assertTrue(request, request.contains("User-Agent: RouseContext\r\n"))
        assertFalse(request, request.contains("Dalvik"))
    }

    @Test
    fun `server errors and rate limits are retried`() {
        listOf("500 Oops", "503 Busy", "429 Slow down", "408 Timeout", "302 Found").forEach {
            assertEquals(it, SendOutcome.RETRY, exchange(it).first)
        }
    }

    /** The same bytes would be refused again on every launch. */
    @Test
    fun `permanent refusals are not retried`() {
        listOf("400 Bad", "413 Too large").forEach {
            assertEquals(it, SendOutcome.DONE, exchange(it).first)
        }
    }

    @Test
    fun `no connection is retried`() = runBlocking {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

        assertEquals(
            SendOutcome.RETRY,
            RelayCrashSender("http://127.0.0.1:$port/crash").send("{}")
        )
    }

    /** Serve one canned response; returns the outcome and the raw request. */
    private fun exchange(status: String, body: String = "{}"): Pair<SendOutcome, String> {
        val request = CompletableFuture<String>()
        return ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = TIMEOUT_MS
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        request.complete(readRequest(socket.getInputStream()))
                        socket.getOutputStream().write(
                            "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray()
                        )
                    }
                }.onFailure { request.completeExceptionally(it) }
            }
            val outcome = runBlocking {
                RelayCrashSender("http://127.0.0.1:${server.localPort}/crash").send(body)
            }
            outcome to request.get(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        }
    }

    private fun readRequest(input: java.io.InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        var expected = Int.MAX_VALUE
        while (bytes.size() < expected) {
            val b = input.read()
            if (b < 0) break
            bytes.write(b)
            val text = bytes.toString("ISO-8859-1")
            if (expected == Int.MAX_VALUE && text.endsWith("\r\n\r\n")) {
                val length = Regex("(?i)content-length: (\\d+)").find(text)!!.groupValues[1]
                expected = bytes.size() + length.toInt()
            }
        }
        return bytes.toString("UTF-8")
    }

    private companion object {
        const val TIMEOUT_MS = 5_000
    }
}
