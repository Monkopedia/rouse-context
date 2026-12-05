package com.rousecontext.bridge

import com.rousecontext.mcp.core.InMemoryProviderRegistry
import com.rousecontext.mcp.core.InMemoryTokenStore
import com.rousecontext.mcp.core.LogLevel
import com.rousecontext.mcp.core.SniPolicy
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.Timeout

/**
 * #812 end to end through the production bridge: a real TLS handshake whose
 * ClientHello carries an SNI, [SessionHandler] reading it from the accepted
 * session and injecting it, and the routing layer deciding on it.
 *
 * The client here is a JDK `SSLEngine`, not Robolectric's Conscrypt, which
 * strips SNI (#262).
 */
class SessionHandlerSniTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TEST_TIMEOUT_SECONDS)

    private val logs = mutableListOf<Pair<LogLevel, String>>()

    private fun handler(certs: TestCertHelper): SessionHandler {
        val registry = InMemoryProviderRegistry()
        for (id in listOf(HEALTH, NOTIFICATIONS)) {
            registry.register(id, EchoProvider())
            registry.setEnabled(id, true)
        }
        return SessionHandler(
            certProvider = certs,
            mcpSessionFactory = KtorMcpSessionFactory(
                registry = registry,
                tokenStore = InMemoryTokenStore(),
                sniPolicy = SniPolicy { integration -> SECRETS[integration] },
                log = { level, msg -> synchronized(logs) { logs.add(level to msg) } }
            )
        )
    }

    /**
     * Opens one TLS connection carrying [sni] (none when null), sends one
     * request with [host] and any [extraHeaders], and returns the response.
     */
    private suspend fun CoroutineScope.exchange(
        sni: String?,
        host: String,
        path: String = PROTECTED_RESOURCE,
        method: String = "GET",
        extraHeaders: List<String> = emptyList()
    ): Response {
        val certs = TestCertHelper()
        val (serverStream, clientStream) = createMuxPipe(1u)
        launch(Dispatchers.IO) { handler(certs).handleStream(serverStream) }

        val serverNames: List<SNIServerName> =
            if (sni != null) listOf(SNIHostName(sni)) else emptyList()
        val clientIo = CompletableDeferred<Pair<InputStream, OutputStream>>()
        launch(Dispatchers.IO) {
            clientIo.complete(tlsClientHandshake(certs, clientStream, serverNames))
        }
        val (input, output) = withTimeout(IO_TIMEOUT_MS) { clientIo.await() }
        return withTimeout(IO_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                val request = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: $host\r\n")
                    for (h in extraHeaders) append("$h\r\n")
                    if (method == "POST") append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(request.toByteArray(Charsets.ISO_8859_1))
                output.flush()
                readResponse(input)
            }
        }
    }

    @Test
    fun `matching SNI and Host is served`() = runBlocking {
        val response = exchange(sni = HEALTH_HOST, host = HEALTH_HOST)

        assertEquals(200, response.status, response.body)
        assertTrue(response.body.contains("https://$HEALTH_HOST/mcp"), response.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `Host for B over a connection opened with A's SNI is 421`() = runBlocking {
        val response = exchange(sni = HEALTH_HOST, host = NOTIFICATIONS_HOST)

        assertEquals(421, response.status, response.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `B's OAuth and discovery endpoints are unreachable over A's SNI`() = runBlocking {
        val discovery = exchange(
            sni = HEALTH_HOST,
            host = NOTIFICATIONS_HOST,
            path = "/.well-known/oauth-authorization-server"
        )
        val deviceAuthorize = exchange(
            sni = HEALTH_HOST,
            host = NOTIFICATIONS_HOST,
            path = "/device/authorize",
            method = "POST"
        )
        val register = exchange(
            sni = HEALTH_HOST,
            host = NOTIFICATIONS_HOST,
            path = "/register",
            method = "POST"
        )

        assertEquals(421, discovery.status, discovery.body)
        assertEquals(421, deviceAuthorize.status, deviceAuthorize.body)
        assertEquals(421, register.status, register.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a spoofed internal SNI header from the client is ignored`() = runBlocking {
        // The client holds A's URL only, claims B in both Host and the
        // internal header. The bridge's own value, from the handshake, wins.
        val response = exchange(
            sni = HEALTH_HOST,
            host = NOTIFICATIONS_HOST,
            extraHeaders = listOf("X-Internal-Sni: $NOTIFICATIONS_HOST")
        )

        assertEquals(421, response.status, response.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a spoofed internal SNI header cannot stand in for a missing SNI`() = runBlocking {
        val response = exchange(
            sni = null,
            host = HEALTH_HOST,
            extraHeaders = listOf("X-Internal-Sni: $HEALTH_HOST")
        )

        assertEquals(421, response.status, response.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a wrong secret prefix in the SNI is rejected`() = runBlocking {
        val forged = "guess-$HEALTH.abc123.rousecontext.com"
        val response = exchange(sni = forged, host = forged)

        assertEquals(421, response.status, response.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a connection with no SNI fails closed`() = runBlocking {
        val response = exchange(sni = null, host = HEALTH_HOST)

        assertEquals(421, response.status, response.body)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a mismatch is logged with integration names and never the secrets`() = runBlocking {
        exchange(sni = HEALTH_HOST, host = NOTIFICATIONS_HOST)

        val warnings = synchronized(logs) { logs.filter { it.first == LogLevel.WARN } }
        assertEquals(1, warnings.size, "$logs")
        val message = warnings.single().second
        assertTrue(message.contains(HEALTH) && message.contains(NOTIFICATIONS), message)
        assertFalse(message.contains("brave") || message.contains("quiet"), message)
        coroutineContext.cancelChildren()
    }

    /**
     * A stand-in for the local MCP server that answers each connection with
     * the raw header block it received, so a test can see exactly what the
     * bridge forwarded.
     */
    private class HeaderEchoFactory : McpSessionFactory {
        override suspend fun create(): McpSessionHandle {
            val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
            val thread = Thread {
                runCatching {
                    server.accept().use { socket ->
                        val received = StringBuilder()
                        val input = socket.getInputStream()
                        while (!received.endsWith("\r\n\r\n")) {
                            val b = input.read()
                            if (b == -1) break
                            received.append(b.toChar())
                        }
                        val body = received.toString().toByteArray(Charsets.ISO_8859_1)
                        socket.getOutputStream().apply {
                            write(
                                (
                                    "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.ISO_8859_1)
                            )
                            write(body)
                            flush()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            return McpSessionHandle(
                port = server.localPort,
                internalToken = "echo-token",
                stop = {
                    server.close()
                    thread.interrupt()
                }
            )
        }
    }

    private suspend fun CoroutineScope.forwardedHeaders(sni: String?): String {
        val certs = TestCertHelper()
        val (serverStream, clientStream) = createMuxPipe(1u)
        launch(Dispatchers.IO) {
            SessionHandler(certProvider = certs, mcpSessionFactory = HeaderEchoFactory())
                .handleStream(serverStream)
        }
        val serverNames: List<SNIServerName> =
            if (sni != null) listOf(SNIHostName(sni)) else emptyList()
        val clientIo = CompletableDeferred<Pair<InputStream, OutputStream>>()
        launch(Dispatchers.IO) {
            clientIo.complete(tlsClientHandshake(certs, clientStream, serverNames))
        }
        val (input, output) = withTimeout(IO_TIMEOUT_MS) { clientIo.await() }
        return withTimeout(IO_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                output.write(
                    "GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1)
                )
                output.flush()
                readResponse(input).body
            }
        }
    }

    private fun sniValues(headers: String): List<String> = headers.split("\r\n")
        .filter { it.substringBefore(':').equals("X-Internal-Sni", ignoreCase = true) }
        .map { it.substringAfter(':').trim() }

    @Test
    fun `the bridge sends the handshake SNI header`() = runBlocking {
        val headers = forwardedHeaders(sni = HEALTH_HOST)

        assertEquals(listOf(HEALTH_HOST), sniValues(headers), headers)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `the bridge sends an empty SNI header when the handshake carried none`() = runBlocking {
        // #895: always present, so a client copy can never be the only value.
        val headers = forwardedHeaders(sni = null)

        assertEquals(listOf(""), sniValues(headers), headers)
        coroutineContext.cancelChildren()
    }

    private data class Response(val status: Int, val body: String)

    /** Reads one `Connection: close` response to EOF. */
    private fun readResponse(input: InputStream): Response {
        val all = ByteArrayOutputStream()
        val buf = ByteArray(BUF_SIZE)
        var n = input.read(buf)
        while (n != -1) {
            all.write(buf, 0, n)
            n = if (isComplete(all.toString(Charsets.ISO_8859_1))) -1 else input.read(buf)
        }
        val text = all.toString(Charsets.ISO_8859_1)
        val status = text.substringAfter(' ').substringBefore(' ').toIntOrNull()
            ?: error("no status line in: $text")
        return Response(status, text.substringAfter("\r\n\r\n", ""))
    }

    private fun isComplete(text: String): Boolean {
        val headerEnd = text.indexOf("\r\n\r\n")
        if (headerEnd < 0) return false
        val length = Regex("(?i)content-length:\\s*(\\d+)")
            .find(text.substring(0, headerEnd))?.groupValues?.get(1)?.toInt()
            ?: return false
        return text.length - (headerEnd + HEADER_TERMINATOR) >= length
    }

    private companion object {
        const val HEALTH = "health"
        const val NOTIFICATIONS = "notifications"
        const val HEALTH_HOST = "brave-$HEALTH.abc123.rousecontext.com"
        const val NOTIFICATIONS_HOST = "quiet-$NOTIFICATIONS.abc123.rousecontext.com"
        const val PROTECTED_RESOURCE = "/.well-known/oauth-protected-resource/mcp"
        val SECRETS = mapOf(HEALTH to "brave-$HEALTH", NOTIFICATIONS to "quiet-$NOTIFICATIONS")
        const val IO_TIMEOUT_MS = 10_000L
        const val BUF_SIZE = 8192
        const val HEADER_TERMINATOR = 4
    }
}
