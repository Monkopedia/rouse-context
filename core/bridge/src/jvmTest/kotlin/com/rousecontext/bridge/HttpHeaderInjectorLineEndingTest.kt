package com.rousecontext.bridge

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.fail
import org.junit.Rule
import org.junit.rules.Timeout

/**
 * #895: the injector and Ktor must agree on where every header line and
 * every header block ends, or a header the stripper never saw can reach the
 * server. Ktor CIO accepts a bare LF as a line ending; the injector does not
 * try to mirror that. It accepts only the strict CRLF subset, on which the
 * two parsers provably agree, and rejects anything else outright, ending the
 * connection.
 */
class HttpHeaderInjectorLineEndingTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TEST_TIMEOUT_SECONDS)

    private fun injector() = HttpHeaderInjector(
        headerLines = listOf("X-Internal-Token: real-token", "X-Internal-Sni: real-sni"),
        strippedHeaderNames = setOf("X-Internal-Token", "X-Internal-Sni")
    )

    /** Feeds [chunks] one at a time; returns what was emitted before any throw. */
    private fun feedUntilRejected(injector: HttpHeaderInjector, vararg chunks: String): String {
        val out = ByteArrayOutputStream()
        assertFailsWith<HttpFramingException> {
            for (c in chunks) {
                val bytes = c.toByteArray(Charsets.ISO_8859_1)
                injector.feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
            }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun run(injector: HttpHeaderInjector, vararg chunks: String): String {
        val out = ByteArrayOutputStream()
        for (c in chunks) {
            val bytes = c.toByteArray(Charsets.ISO_8859_1)
            injector.feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    @Test
    fun `a bare LF ending a header line is rejected`() {
        val out = feedUntilRejected(
            injector(),
            "GET / HTTP/1.1\r\nHost: h\nX-Internal-Sni: evil\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertFalse(out.contains("real-token"), "no request may be completed: $out")
    }

    @Test
    fun `a bare LF ending the request line is rejected`() {
        feedUntilRejected(injector(), "GET / HTTP/1.1\nHost: h\r\n\r\n")
    }

    @Test
    fun `a bare-LF blank line ending the header block is rejected`() {
        // Ktor would end request 1 at the first LF LF; the old injector kept
        // scanning for CRLF CRLF and took request 2 as part of request 1.
        val out = feedUntilRejected(
            injector(),
            "GET /a HTTP/1.1\r\nHost: h\r\n\nGET /b HTTP/1.1\r\nX-Internal-Sni: evil\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `a bare LF split from its line across feeds is still rejected`() {
        feedUntilRejected(injector(), "GET / HTTP/1.1\r\nHost: h", "\n", "\r\n")
    }

    @Test
    fun `a CRLF split across feeds is accepted`() {
        val out = run(injector(), "GET / HTTP/1.1\r", "\nHost: h\r", "\n\r", "\n")

        assertEquals(
            "GET / HTTP/1.1\r\nHost: h\r\n" +
                "X-Internal-Token: real-token\r\nX-Internal-Sni: real-sni\r\n\r\n",
            out
        )
    }

    @Test
    fun `a bare CR inside a header line is rejected`() {
        // Ktor rejects a CR in a header value; the injector must not let one
        // through either, nor treat it as a line break.
        feedUntilRejected(injector(), "GET / HTTP/1.1\r\nHost: h\rX-Internal-Sni: evil\r\n\r\n")
    }

    @Test
    fun `a bare LF in a later request on a kept-alive connection is rejected`() {
        val injector = injector()
        val first = run(injector, "GET /a HTTP/1.1\r\nHost: h\r\n\r\n")
        assertEquals(1, Regex("real-token").findAll(first).count(), first)

        feedUntilRejected(injector, "GET /b HTTP/1.1\nX-Internal-Sni: evil\n\n")
    }

    @Test
    fun `empty lines before a request line pass through and the request is injected`() {
        // Ktor skips empty lines before a request line; so must the injector,
        // rather than take the first CRLF CRLF for an empty header block.
        val out = run(injector(), "\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\n")

        assertEquals(
            "\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n" +
                "X-Internal-Token: real-token\r\nX-Internal-Sni: real-sni\r\n\r\n",
            out
        )
    }

    @Test
    fun `a rejected injector never forwards another byte`() {
        val injector = injector()
        feedUntilRejected(injector, "GET / HTTP/1.1\nHost: h\n\n")

        val good = "GET / HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<HttpFramingException> {
            injector.feed(good, 0, good.size) { _, _, len ->
                fail("forwarded $len bytes after rejecting the framing")
            }
        }
    }
}
