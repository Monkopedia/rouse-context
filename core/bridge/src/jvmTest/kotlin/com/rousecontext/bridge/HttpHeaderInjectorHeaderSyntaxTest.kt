package com.rousecontext.bridge

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.Rule
import org.junit.rules.Timeout

/**
 * #895 review 6204555500: the injector must read header names exactly as Ktor
 * CIO does, or the two frame bodies differently. Ktor decodes header lines as
 * UTF-8 and keeps any non-delimiter character in a name -- a lone 0xA0 byte
 * becomes U+FFFD, so `Content-Length\xA0` is a different header to Ktor --
 * while Kotlin's `trim()` strips U+00A0 and read it as `Content-Length`.
 *
 * Rather than mirror Ktor's decoding, the injector accepts only header names
 * made of RFC 9110 token characters followed directly by the colon, and ends
 * the connection on anything else. Ktor agrees with that subset exactly.
 *
 * It also refuses requests Ktor would read to EOF as a body (no
 * Content-Length, no chunked coding, and `Connection: close` or a
 * non-chunked coding): the injector could not tell where such a body ends.
 */
class HttpHeaderInjectorHeaderSyntaxTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TEST_TIMEOUT_SECONDS)

    private fun injector() = HttpHeaderInjector(
        headerLines = listOf(INJECTED_TOKEN, INJECTED_SNI),
        strippedHeaderNames = setOf("X-Internal-Token", "X-Internal-Sni")
    )

    private fun run(raw: String): String {
        val out = ByteArrayOutputStream()
        val bytes = raw.toByteArray(Charsets.ISO_8859_1)
        injector().feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun rejects(raw: String): String {
        val out = ByteArrayOutputStream()
        val bytes = raw.toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<HttpFramingException>("expected rejection of: $raw") {
            injector().feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun injected(head: String) = "$head\r\n$INJECTED_TOKEN\r\n$INJECTED_SNI\r\n\r\n"

    private val next = "GET /next HTTP/1.1\r\nHost: h\r\nX-Internal-Sni: evil\r\n\r\n"

    // -- Header names --

    @Test
    fun `a Content-Length name ending in 0xA0 is rejected`() {
        // The reviewer's repro: the old injector framed 99 body bytes that Ktor
        // parsed as the next request, unstripped.
        val out = rejects("GET / HTTP/1.1\r\nHost: h\r\nContent-Length : 99\r\n\r\n$next")

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `a Transfer-Encoding name ending in 0xA0 is rejected`() {
        val out = rejects(
            "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding : chunked\r\n\r\n" +
                "5\r\nhello\r\n0\r\n\r\n$next"
        )

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `a reserved name ending in 0xA0 is rejected, not forwarded as a different header`() {
        val out = rejects("GET / HTTP/1.1\r\nHost: h\r\nX-Internal-Sni : evil\r\n\r\n")

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `header names that are not RFC 9110 tokens are rejected`() {
        val bad = listOf(
            "Content-Length : 5", // space before the colon
            "Content-Length\t: 5", // tab before the colon
            " Content-Length: 5", // leading space (obs-fold)
            "\tX-Pad: 1", // leading tab (obs-fold)
            ": 5", // empty name
            "No-Colon-Here", // no colon
            "Bad/Name: 1", // delimiter
            "Bad@Name: 1", // delimiter
            "Bad\"Name: 1", // delimiter
            "Café: 1", // non-ASCII
            "Nul\u0000: 1" // control
        )
        for (line in bad) {
            rejects("GET / HTTP/1.1\r\nHost: h\r\n$line\r\n\r\n")
        }
    }

    @Test
    fun `every RFC 9110 token character is accepted in a name`() {
        val head = "GET / HTTP/1.1\r\nHost: h\r\nX-a1!#\$%&'*+.^_`|~Z: v"
        assertEquals(injected(head), run("$head\r\n\r\n"))
    }

    @Test
    fun `framing header values are trimmed of spaces and tabs only`() {
        val head = "POST / HTTP/1.1\r\nHost: h\r\nContent-Length:\t 5 \t"
        assertEquals(
            injected(head) + "hello" + injected("GET /b HTTP/1.1\r\nHost: h"),
            run("$head\r\n\r\nhelloGET /b HTTP/1.1\r\nHost: h\r\n\r\n")
        )
    }

    @Test
    fun `a Content-Length value with a 0xA0 byte is rejected`() {
        rejects("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 5 \r\n\r\nhello")
    }

    // -- Bodies Ktor reads to EOF --

    @Test
    fun `a POST with Connection close and no length is rejected`() {
        val out = rejects("POST /echo HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n$next")

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `close as one token of a Connection list is recognised`() {
        rejects("PUT /x HTTP/1.1\r\nHost: h\r\nConnection: keep-alive, Close\r\n\r\n")
    }

    @Test
    fun `close separated by spaces alone is recognised, as Ktor splits on space`() {
        // Review 6206686365: Ktor's ConnectionOptions.parseSlow splits on ' '
        // and ',' only, so these are read-to-EOF requests to Ktor.
        for (value in listOf(
            "keep-alive close",
            "foo close",
            "close foo",
            "  CLOSE ",
            "a,, close"
        )) {
            rejects("POST /x HTTP/1.1\r\nHost: h\r\nConnection: $value\r\n\r\n")
        }
    }

    @Test
    fun `close separated only by a tab is not close, as in Ktor`() {
        // A tab is not a separator to Ktor: "keep-alive\tclose" is one unknown
        // token, so Ktor reads no body and parses the next request.
        val head = "POST /x HTTP/1.1\r\nHost: h\r\nConnection: keep-alive\tclose"
        assertEquals(
            injected(head) + injected("GET /b HTTP/1.1\r\nHost: h"),
            run("$head\r\n\r\nGET /b HTTP/1.1\r\nHost: h\r\n\r\n")
        )
    }

    @Test
    fun `a Connection token that only contains close is not close`() {
        val head = "POST /x HTTP/1.1\r\nHost: h\r\nConnection: closed, x-close"
        assertEquals(injected(head), run("$head\r\n\r\n"))
    }

    @Test
    fun `a non-chunked Transfer-Encoding with no length is rejected`() {
        rejects("POST /x HTTP/1.0\r\nHost: h\r\nTransfer-Encoding: identity\r\n\r\nbody")
        rejects("POST /x HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: identity\r\n\r\nbody")
    }

    @Test
    fun `requests Ktor reads no body for are still accepted with Connection close`() {
        for (method in listOf("GET", "HEAD", "OPTIONS")) {
            val head = "$method / HTTP/1.1\r\nHost: h\r\nConnection: close"
            assertEquals(injected(head), run("$head\r\n\r\n"))
        }
    }

    @Test
    fun `a POST with Connection close and a length is accepted`() {
        val head = "POST / HTTP/1.1\r\nHost: h\r\nConnection: close\r\nContent-Length: 2"
        assertEquals(injected(head) + "ok", run("$head\r\n\r\nok"))
    }

    @Test
    fun `a POST with no length and no Connection close has no body, as in Ktor`() {
        val head = "POST / HTTP/1.1\r\nHost: h"
        assertEquals(
            injected(head) + injected("GET /b HTTP/1.1\r\nHost: h"),
            run("$head\r\n\r\nGET /b HTTP/1.1\r\nHost: h\r\n\r\n")
        )
    }

    private companion object {
        const val INJECTED_TOKEN = "X-Internal-Token: real-token"
        const val INJECTED_SNI = "X-Internal-Sni: real-sni"
    }
}
