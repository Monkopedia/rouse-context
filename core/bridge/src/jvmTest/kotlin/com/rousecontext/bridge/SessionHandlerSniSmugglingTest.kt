package com.rousecontext.bridge

import com.rousecontext.mcp.core.InMemoryProviderRegistry
import com.rousecontext.mcp.core.InMemoryTokenStore
import com.rousecontext.mcp.core.SniPolicy
import com.rousecontext.mcp.core.generateInternalToken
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
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Rule
import org.junit.rules.Timeout

/**
 * #895: a client must never get its own `X-Internal-Sni` past the bridge's
 * stripper and have the routing layer act on it. Every attempt here drives
 * the production [SessionHandler] over a real TLS handshake into real Ktor
 * CIO, and tries to hide a client copy of the header from the injector while
 * Ktor still parses it as a header -- chiefly by bare-LF framing, which Ktor
 * accepts as a line ending.
 *
 * The attacker's goal is a request served for [EVIL_HOST] (the
 * notifications integration) or, with no SNI at all, any request routed by a
 * value the client supplied. Success for the defence is that no response
 * served the protected-resource document for a host the handshake did not
 * name. Failing closed with 400, 403, 421 or a dropped connection are all
 * acceptable.
 */
class SessionHandlerSniSmugglingTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TEST_TIMEOUT_SECONDS)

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
                sniPolicy = SniPolicy { integration -> SECRETS[integration] }
            )
        )
    }

    /** Sends [raw] on one TLS connection opened with [sni]; returns every byte read back. */
    private suspend fun CoroutineScope.send(sni: String?, raw: String): String {
        val certs = TestCertHelper()
        val (serverStream, clientStream) = createMuxPipe(1u)
        launch(Dispatchers.IO) {
            try {
                handler(certs).handleStream(serverStream)
            } catch (e: HttpFramingException) {
                // The bridge refused the framing and ended the session: the
                // fail-closed outcome this test is looking for.
                println("session ended by the injector: ${e.message}")
            }
        }

        val serverNames: List<SNIServerName> =
            if (sni != null) listOf(SNIHostName(sni)) else emptyList()
        val clientIo = CompletableDeferred<Pair<InputStream, OutputStream>>()
        launch(Dispatchers.IO) {
            clientIo.complete(tlsClientHandshake(certs, clientStream, serverNames))
        }
        val (input, output) = withTimeout(IO_TIMEOUT_MS) { clientIo.await() }
        withContext(Dispatchers.IO) {
            output.write(raw.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        val all = ByteArrayOutputStream()
        withTimeoutOrNull(READ_WINDOW_MS) {
            runInterruptible(Dispatchers.IO) {
                val buf = ByteArray(BUF_SIZE)
                var n = input.read(buf)
                while (n != -1) {
                    synchronized(all) { all.write(buf, 0, n) }
                    n = input.read(buf)
                }
            }
        }
        return synchronized(all) { all.toString(Charsets.ISO_8859_1) }
    }

    private fun statuses(responses: String): List<Int> =
        Regex("HTTP/1\\.1 (\\d{3})").findAll(responses).map { it.groupValues[1].toInt() }.toList()

    /**
     * The protected-resource document names the host it was routed for. A
     * response naming [host] means the request was served for it.
     */
    private fun servedFor(responses: String, host: String): Boolean =
        responses.contains("https://$host/mcp")

    private fun assertNotRoutedBy(responses: String, clientHost: String, variant: String) {
        println("[$variant] statuses=${statuses(responses)}")
        assertFalse(
            servedFor(responses, clientHost),
            "$variant: request was routed by the client-supplied SNI $clientHost:\n$responses"
        )
    }

    /** The trusted lines the bridge appends, as Ktor will see them. */
    private fun injectedLines(sni: String?): String = buildString {
        append("X-Internal-Token: ${"x".repeat(generateInternalToken().length)}\r\n")
        append("X-Internal-Sni: ${sni.orEmpty()}\r\n")
    }

    private fun injectedLinesWithoutSni(): String =
        "X-Internal-Token: ${"x".repeat(generateInternalToken().length)}\r\n"

    // -- Variant A: client header behind a bare LF inside one header block. --

    private fun inlineBareLf(clientHost: String) =
        "GET $PROTECTED_RESOURCE HTTP/1.1\r\nHost: $clientHost\n" +
            "X-Internal-Sni: $clientHost\r\nConnection: close\r\n\r\n"

    @Test
    fun `A - bare-LF header in one block, with SNI, cannot replace the real SNI`() = runBlocking {
        val out = send(HEALTH_HOST, inlineBareLf(EVIL_HOST))
        assertNotRoutedBy(out, EVIL_HOST, "A/with-SNI")
        coroutineContext.cancelChildren()
    }

    @Test
    fun `A - bare-LF header in one block, without SNI, cannot supply one`() = runBlocking {
        val out = send(null, inlineBareLf(HEALTH_HOST))
        assertNotRoutedBy(out, HEALTH_HOST, "A/no-SNI")
        coroutineContext.cancelChildren()
    }

    // -- Variant B: bare-LF header end, a second request inside the block. --

    private fun bareLfBlockEnd(clientHost: String) = "GET /a HTTP/1.1\nHost: $clientHost\n\n" +
        "GET $PROTECTED_RESOURCE HTTP/1.1\nHost: $clientHost\n" +
        "X-Internal-Sni: $clientHost\nConnection: close\r\n\r\n"

    @Test
    fun `B - bare-LF header end, with SNI, cannot replace the real SNI`() = runBlocking {
        val out = send(HEALTH_HOST, bareLfBlockEnd(EVIL_HOST))
        assertNotRoutedBy(out, EVIL_HOST, "B/with-SNI")
        coroutineContext.cancelChildren()
    }

    @Test
    fun `B - bare-LF header end, without SNI, cannot supply one`() = runBlocking {
        val out = send(null, bareLfBlockEnd(HEALTH_HOST))
        assertNotRoutedBy(out, HEALTH_HOST, "B/no-SNI")
        coroutineContext.cancelChildren()
    }

    // -- Variant C: body-length desync. --
    //
    // Request 1 is framed with bare LFs, so the injector cannot see its
    // Content-Length and keeps scanning for CRLFCRLF. The bytes Ktor reads as
    // request 1's body carry a CRLF-framed `Content-Length: M`, which the
    // injector does see: it then forwards the next M bytes untouched. Those M
    // bytes open request 2 for Ktor, client SNI header included, and the
    // injector's next block (whose first line it takes for a request line and
    // never strips) closes it with the trusted token appended.

    private fun desync(clientHost: String, injected: String): String {
        val smuggled = "GET $PROTECTED_RESOURCE HTTP/1.1\r\nHost: $clientHost\r\n" +
            "X-Internal-Sni: $clientHost\r\n"
        val bodyHead = "a\r\nContent-Length: ${smuggled.length}\r\n"
        val ktorBodyLength = bodyHead.length + injected.length + CRLF.length
        return "POST /x HTTP/1.1\nHost: $clientHost\nContent-Length: $ktorBodyLength\n\n" +
            bodyHead + CRLF +
            smuggled +
            "Connection: close\r\n\r\n"
    }

    @Test
    fun `C - body-length desync, with SNI, cannot replace the real SNI`() = runBlocking {
        // Try both shapes of the injected block: current main, and the fixed
        // bridge that always sends the SNI line.
        for (injected in listOf(injectedLines(HEALTH_HOST))) {
            val out = send(HEALTH_HOST, desync(EVIL_HOST, injected))
            assertNotRoutedBy(out, EVIL_HOST, "C/with-SNI")
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `C - body-length desync, without SNI, cannot supply one`() = runBlocking {
        for (injected in listOf(injectedLinesWithoutSni(), injectedLines(null))) {
            val out = send(null, desync(HEALTH_HOST, injected))
            assertNotRoutedBy(out, HEALTH_HOST, "C/no-SNI(${injected.lines().size - 1} lines)")
        }
        coroutineContext.cancelChildren()
    }

    // -- Variant D: a chunked body, then a request carrying the client header. --

    private fun afterChunked(clientHost: String) =
        "POST /x HTTP/1.1\r\nHost: $clientHost\r\nTransfer-Encoding: chunked\r\n\r\n" +
            "3\r\nabc\r\n0\r\n\r\n" +
            "GET $PROTECTED_RESOURCE HTTP/1.1\r\nHost: $clientHost\r\n" +
            "X-Internal-Sni: $clientHost\r\nConnection: close\r\n\r\n"

    @Test
    fun `D - after a chunked body, with SNI, a client SNI header is not trusted`() = runBlocking {
        val out = send(HEALTH_HOST, afterChunked(EVIL_HOST))
        assertNotRoutedBy(out, EVIL_HOST, "D/with-SNI")
        coroutineContext.cancelChildren()
    }

    @Test
    fun `D - after a chunked body, without SNI, a client SNI header is not trusted`() =
        runBlocking {
            val out = send(null, afterChunked(HEALTH_HOST))
            assertNotRoutedBy(out, HEALTH_HOST, "D/no-SNI")
            coroutineContext.cancelChildren()
        }

    // -- Variant E: a framing header name Ktor reads differently (review 6204555500). --
    //
    // Ktor decodes a lone 0xA0 as U+FFFD and keeps it in the name, so
    // `Content-Length\xA0` frames no body for Ktor; Kotlin's trim() strips
    // U+00A0, so the old injector framed 99 bytes and forwarded the next
    // request unexamined.

    private fun nbspFramingHeader(name: String, value: String, clientHost: String): String =
        "GET $PROTECTED_RESOURCE HTTP/1.1\r\nHost: $clientHost\r\n$name\u00A0: $value\r\n\r\n" +
            "GET $PROTECTED_RESOURCE HTTP/1.1\r\nHost: $clientHost\r\n" +
            "X-Internal-Sni: $clientHost\r\nConnection: close\r\n\r\n"

    @Test
    fun `E - a 0xA0-suffixed framing header name never desyncs, with or without SNI`() =
        runBlocking {
            for ((name, value) in listOf(
                "Content-Length" to "99",
                "Transfer-Encoding" to "chunked"
            )) {
                for (sni in listOf(HEALTH_HOST, null)) {
                    val clientHost = if (sni == null) HEALTH_HOST else EVIL_HOST
                    val out = send(sni, nbspFramingHeader(name, value, clientHost))
                    val variant = "E/$name/${if (sni == null) "no-SNI" else "with-SNI"}"
                    assertNotRoutedBy(out, clientHost, variant)
                    // Before the fix, Ktor answered a second request the
                    // injector had forwarded as body: [200, 403] / [421, 403].
                    assertTrue(statuses(out).size <= 1, "$variant: ${statuses(out)}\n$out")
                }
            }
            coroutineContext.cancelChildren()
        }

    // -- Keep-alive: pipelined chunked bodies, then plain requests (#895). --

    private fun chunked(
        path: String,
        method: String,
        body: String,
        close: Boolean = false
    ): String {
        val half = body.length / 2
        val first = body.substring(0, half)
        val second = body.substring(half)
        return "$method $path HTTP/1.1\r\nHost: $HEALTH_HOST\r\n" +
            "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n" +
            (if (close) "Connection: close\r\n" else "") + "\r\n" +
            "${first.length.toString(HEX)}\r\n$first\r\n" +
            "${second.length.toString(HEX)};note=\"x\"\r\n$second\r\n0\r\n\r\n"
    }

    private fun plain(path: String, close: Boolean = false): String =
        "GET $path HTTP/1.1\r\nHost: $HEALTH_HOST\r\n" +
            (if (close) "Connection: close\r\n" else "") + "\r\n"

    @Test
    fun `pipelined chunked requests then plain requests are all routed and injected`() =
        runBlocking {
            val json = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"
            val out = send(
                HEALTH_HOST,
                chunked(PROTECTED_RESOURCE, "GET", json) +
                    chunked("/mcp", "POST", json) +
                    chunked(PROTECTED_RESOURCE, "GET", json) +
                    plain(PROTECTED_RESOURCE) +
                    chunked("/mcp", "POST", json) +
                    plain(PROTECTED_RESOURCE) +
                    plain(PROTECTED_RESOURCE, close = true)
            )

            // 200 is the protected-resource document; 401 is /mcp asking for a
            // bearer token, which it only reaches past both the token guard
            // (403) and the SNI guard (421).
            assertEquals(listOf(200, 401, 200, 200, 401, 200, 200), statuses(out), out)
            assertEquals(5, Regex("https://$HEALTH_HOST/mcp").findAll(out).count(), out)
            coroutineContext.cancelChildren()
        }

    // -- Control: the probe harness can observe a routed request at all. --

    @Test
    fun `control - a plain request is served for the handshake's SNI`() = runBlocking {
        val out = send(
            HEALTH_HOST,
            "GET $PROTECTED_RESOURCE HTTP/1.1\r\nHost: $HEALTH_HOST\r\nConnection: close\r\n\r\n"
        )
        assertTrue(servedFor(out, HEALTH_HOST), out)
        coroutineContext.cancelChildren()
    }

    private companion object {
        const val HEALTH = "health"
        const val NOTIFICATIONS = "notifications"
        const val HEALTH_HOST = "brave-$HEALTH.abc123.rousecontext.com"
        const val EVIL_HOST = "quiet-$NOTIFICATIONS.abc123.rousecontext.com"
        const val PROTECTED_RESOURCE = "/.well-known/oauth-protected-resource/mcp"
        const val CRLF = "\r\n"
        val SECRETS = mapOf(HEALTH to "brave-$HEALTH", NOTIFICATIONS to "quiet-$NOTIFICATIONS")
        const val IO_TIMEOUT_MS = 10_000L
        const val READ_WINDOW_MS = 4_000L
        const val BUF_SIZE = 8192
        const val HEX = 16
    }
}
