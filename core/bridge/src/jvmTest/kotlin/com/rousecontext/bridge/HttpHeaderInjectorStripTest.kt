package com.rousecontext.bridge

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.Timeout

/**
 * #812: the headers the bridge injects are trusted by the local server, so a
 * client-supplied header of the same name must never reach it. The injector
 * drops every reserved header the client sent before appending its own.
 */
class HttpHeaderInjectorStripTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TEST_TIMEOUT_SECONDS)

    private val reserved = setOf("X-Internal-Token", "X-Internal-Sni")

    private fun injector() = HttpHeaderInjector(
        headerLines = listOf(
            "X-Internal-Token: real-token",
            "X-Internal-Sni: brave-health.abc.rousecontext.com"
        ),
        strippedHeaderNames = reserved
    )

    private fun run(injector: HttpHeaderInjector, vararg chunks: String): String {
        val out = ByteArrayOutputStream()
        for (c in chunks) {
            val bytes = c.toByteArray(Charsets.ISO_8859_1)
            injector.feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun headerValues(output: String, name: String): List<String> = output
        .substringBefore("\r\n\r\n")
        .split("\n")
        .map { it.trimEnd('\r') }
        .filter { it.substringBefore(':').trim().equals(name, ignoreCase = true) }
        .map { it.substringAfter(':').trim() }

    @Test
    fun `injects every configured header line`() {
        val out = run(injector(), "GET / HTTP/1.1\r\nHost: h\r\n\r\n")

        assertEquals(listOf("real-token"), headerValues(out, "X-Internal-Token"))
        assertEquals(
            listOf("brave-health.abc.rousecontext.com"),
            headerValues(out, "X-Internal-Sni")
        )
        assertTrue(out.startsWith("GET / HTTP/1.1\r\nHost: h\r\n"), out)
        assertTrue(out.endsWith("\r\n\r\n"), out)
    }

    @Test
    fun `a client-supplied SNI header is dropped`() {
        val out = run(
            injector(),
            "GET / HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: quiet-notifications.abc\r\nAccept: */*\r\n\r\n"
        )

        assertEquals(
            listOf("brave-health.abc.rousecontext.com"),
            headerValues(out, "X-Internal-Sni")
        )
        assertTrue(out.contains("Accept: */*\r\n"), "other headers survive: $out")
        assertFalse(out.contains("quiet-notifications"), out)
    }

    @Test
    fun `dropping the last header leaves a well-formed header block`() {
        // The block handed to the stripper has no final line break, so the
        // line before a dropped last header must not keep a stray CR.
        val out = run(injector(), "GET / HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: evil\r\n\r\n")

        assertEquals(
            "GET / HTTP/1.1\r\nHost: h\r\n" +
                "X-Internal-Token: real-token\r\n" +
                "X-Internal-Sni: brave-health.abc.rousecontext.com\r\n\r\n",
            out
        )
    }

    @Test
    fun `stripping ignores case`() {
        val out = run(
            injector(),
            "GET / HTTP/1.1\r\nx-internal-sni:evil\r\nX-INTERNAL-SNI: evil2\r\n" +
                "x-internal-token: forged\r\nHost: h\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertFalse(out.contains("forged"), out)
        assertEquals(listOf("real-token"), headerValues(out, "X-Internal-Token"))
    }

    @Test
    fun `whitespace around a reserved name ends the connection before it is forwarded`() {
        // Ktor refuses a header name with whitespace in or around it, and the
        // injector refuses it first (#895 review 6204555500), so no spelling
        // of a reserved name can be read one way here and another by Ktor.
        val out = rejected(
            "GET / HTTP/1.1\r\nx-internal-sni:evil\r\n X-INTERNAL-SNI : evil2\r\n" +
                "x-internal-token: forged\r\nHost: h\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertFalse(out.contains("forged"), out)
    }

    @Test
    fun `a reserved header after a bare LF line ending is never forwarded`() {
        // Ktor's parser also accepts a bare LF as a line ending. The injector
        // rejects one outright (#895), so a header hidden behind it never
        // reaches the server at all.
        val out = ByteArrayOutputStream()
        val bytes = "GET / HTTP/1.1\r\nHost: h\nX-Internal-Sni: evil\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<HttpFramingException> {
            injector().feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        }

        assertFalse(out.toString(Charsets.ISO_8859_1).contains("evil"), out.toString())
    }

    @Test
    fun `a folded continuation of a reserved header is never forwarded`() {
        // Ktor refuses obs-fold; the injector ends the connection on it.
        val out = rejected("GET / HTTP/1.1\r\nX-Internal-Sni: a\r\n\tevil\r\nHost: h\r\n\r\n")

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `stripping applies to every request on a kept-alive connection`() {
        val injector = injector()
        val out = run(
            injector,
            "GET /a HTTP/1.1\r\nHost: h\r\n\r\n",
            "GET /b HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: evil\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertEquals(2, Regex("X-Internal-Sni: brave-health").findAll(out).count(), out)
    }

    @Test
    fun `a header block split across chunks is stripped`() {
        val out = run(
            injector(),
            "GET / HTTP/1.1\r\nX-Inter",
            "nal-Sni: ev",
            "il\r\nHost: h\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
    }

    // -- #895 hardening --------------------------------------------------

    private fun rejected(vararg chunks: String): String {
        val out = ByteArrayOutputStream()
        val injector = injector()
        assertFailsWith<HttpFramingException> {
            for (c in chunks) {
                val bytes = c.toByteArray(Charsets.ISO_8859_1)
                injector.feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
            }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun assertOnlyTrusted(out: String) {
        assertFalse(out.contains("evil"), out)
        assertFalse(out.contains("forged"), out)
        val requests = Regex("(GET|POST) /\\S* HTTP/1\\.1\\r\\n").findAll(out).count()
        assertEquals(
            requests,
            Regex("(?i)x-internal-token:").findAll(out).count(),
            "exactly one token per request: $out"
        )
        assertEquals(
            requests,
            Regex("(?i)x-internal-sni:").findAll(out).count(),
            "exactly one SNI per request: $out"
        )
    }

    @Test
    fun `a reserved name with a leading space is never forwarded`() {
        // First header after the request line: there is no header before it
        // to fold onto, so no fold logic is involved.
        val out = rejected("GET / HTTP/1.1\r\n X-Internal-Sni: evil\r\nHost: h\r\n\r\n")

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `a reserved name with a leading tab after a kept header is never forwarded`() {
        // Fold logic would have kept this as a continuation of Host.
        val out = rejected("GET / HTTP/1.1\r\nHost: h\r\n\tX-Internal-Token: forged\r\n\r\n")

        assertFalse(out.contains("forged"), out)
    }

    @Test
    fun `a reserved name with whitespace before the colon is never forwarded`() {
        for (line in listOf(
            "X-Internal-Sni : evil",
            "X-Internal-Token\t: forged",
            "X-Internal-Sni\u00A0: evil"
        )) {
            val out = rejected("GET / HTTP/1.1\r\nHost: h\r\n$line\r\n\r\n")

            assertFalse(out.contains("evil") || out.contains("forged"), out)
        }
    }

    @Test
    fun `every case variant and every duplicate is dropped`() {
        val out = run(
            injector(),
            "GET / HTTP/1.1\r\n" +
                "X-INTERNAL-SNI: evil1\r\nx-internal-sni: evil2\r\nX-Internal-Sni: evil3\r\n" +
                "x-InTeRnAl-SnI: evil4\r\nHost: h\r\nX-INTERNAL-TOKEN: forged1\r\n" +
                "x-internal-token: forged2\r\nX-Internal-Sni:evil5\r\n\r\n"
        )

        assertOnlyTrusted(out)
        assertEquals(listOf("real-token"), headerValues(out, "X-Internal-Token"))
        assertEquals(
            listOf("brave-health.abc.rousecontext.com"),
            headerValues(out, "X-Internal-Sni")
        )
    }

    @Test
    fun `a similar but different header name is kept`() {
        val out = run(injector(), "GET / HTTP/1.1\r\nX-Internal-Sni-Extra: keep\r\nHost: h\r\n\r\n")

        assertTrue(out.contains("X-Internal-Sni-Extra: keep\r\n"), out)
    }

    @Test
    fun `a kept-alive request after a Content-Length body is stripped and injected`() {
        val body = "{\"jsonrpc\":\"2.0\",\"id\":1}"
        val out = run(
            injector(),
            "POST /a HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: evil\r\nContent-Length: ${body.length}\r\n\r\n",
            body,
            "GET /b HTTP/1.1\r\nHost: h\r\nX-INTERNAL-SNI: evil\r\nx-internal-token: forged\r\n\r\n"
        )

        assertOnlyTrusted(out)
        assertTrue(out.contains(body), "the body is forwarded untouched: $out")
    }

    @Test
    fun `a kept-alive request after a chunked body is stripped and injected`() {
        val out = run(
            injector(),
            "POST /a HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n",
            "4\r\nabcd\r\n",
            "0\r\n\r\n",
            "GET /b HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: evil\r\n\r\n",
            "GET /c HTTP/1.1\r\nx-internal-token: forged\r\nHost: h\r\n\r\n"
        )

        assertOnlyTrusted(out)
        assertEquals(3, Regex("real-token").findAll(out).count(), out)
    }

    @Test
    fun `bare-LF smuggling attempts are rejected before the smuggled header is forwarded`() {
        val attempts = listOf(
            // Header hidden behind a bare LF inside one header block.
            arrayOf("GET / HTTP/1.1\r\nHost: h\nX-Internal-Sni: evil\r\n\r\n"),
            // Bare LF LF ending the block, a second request carrying the header.
            arrayOf("GET /a HTTP/1.1\nHost: h\n\nGET /b HTTP/1.1\nX-Internal-Sni: evil\n\r\n\r\n"),
            // Content-Length hidden behind a bare LF to desync body framing.
            arrayOf(
                "POST /x HTTP/1.1\nHost: h\nContent-Length: 40\n\n",
                "a\r\nContent-Length: 60\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: evil\r\n"
            ),
            // Bare LF after a body on a kept-alive connection.
            arrayOf(
                "POST /a HTTP/1.1\r\nHost: h\r\nContent-Length: 2\r\n\r\nok",
                "GET /b HTTP/1.1\nX-Internal-Sni: evil\n\n"
            ),
            // Bare LF after chunk data.
            arrayOf(
                "POST /a HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n",
                "2\r\nok\n0\r\n\r\nGET /b HTTP/1.1\r\nX-Internal-Sni: evil\r\n\r\n"
            ),
            // Bare LF split from its CR-less line across two feeds.
            arrayOf("GET / HTTP/1.1\r\nHost: h", "\nX-Internal-Sni: evil\r\n\r\n")
        )
        for (chunks in attempts) {
            val out = rejected(*chunks)
            assertFalse(out.contains("evil"), "attempt ${chunks.toList()} forwarded: $out")
        }
    }
}
