package com.rousecontext.bridge

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.Rule
import org.junit.rules.Timeout

/**
 * #895: after a request with a chunked body, the injector must find the next
 * request on the kept-alive connection exactly where Ktor CIO 3.4.2 does, and
 * keep injecting. Ktor's `decodeChunked` takes strict CRLF after chunk data
 * and after the last chunk, and does not support trailers; the injector
 * rejects whatever Ktor would, rather than guessing.
 */
class HttpHeaderInjectorChunkedTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TEST_TIMEOUT_SECONDS)

    private fun injector() = HttpHeaderInjector(
        headerLines = listOf(INJECTED_TOKEN, INJECTED_SNI),
        strippedHeaderNames = setOf("X-Internal-Token", "X-Internal-Sni")
    )

    private fun run(injector: HttpHeaderInjector, vararg chunks: String): String {
        val out = ByteArrayOutputStream()
        for (c in chunks) {
            val bytes = c.toByteArray(Charsets.ISO_8859_1)
            injector.feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    /** Feeds [raw] one byte per call, the worst case for any state machine. */
    private fun runBytewise(injector: HttpHeaderInjector, raw: String): String =
        run(injector, *raw.map { it.toString() }.toTypedArray())

    private fun rejects(injector: HttpHeaderInjector, raw: String): String {
        val out = ByteArrayOutputStream()
        val bytes = raw.toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<HttpFramingException> {
            injector.feed(bytes, 0, bytes.size) { buf, off, len -> out.write(buf, off, len) }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    /** What the injector should emit for a request with headers [head] (no blank line). */
    private fun injected(head: String) = "$head\r\n$INJECTED_TOKEN\r\n$INJECTED_SNI\r\n\r\n"

    private val chunkedHead =
        "POST /mcp HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked"
    private val chunkedBody = "5\r\nhello\r\n6;ext=\"a;b\"\r\n world\r\n0\r\n\r\n"
    private val nextHead = "GET /next HTTP/1.1\r\nHost: h"

    @Test
    fun `the request after a chunked body is injected`() {
        val out = run(injector(), "$chunkedHead\r\n\r\n$chunkedBody$nextHead\r\n\r\n")

        assertEquals(injected(chunkedHead) + chunkedBody + injected(nextHead), out)
    }

    @Test
    fun `the request after a chunked body is injected when fed a byte at a time`() {
        val out = runBytewise(injector(), "$chunkedHead\r\n\r\n$chunkedBody$nextHead\r\n\r\n")

        assertEquals(injected(chunkedHead) + chunkedBody + injected(nextHead), out)
    }

    @Test
    fun `a reserved header in the request after a chunked body is stripped`() {
        val out = run(
            injector(),
            "$chunkedHead\r\n\r\n$chunkedBody$nextHead\r\nX-Internal-Sni: evil\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertEquals(injected(chunkedHead) + chunkedBody + injected(nextHead), out)
    }

    @Test
    fun `several chunked requests in a row keep injecting`() {
        val one = "$chunkedHead\r\n\r\n$chunkedBody"
        val out = run(injector(), one + one + one + "$nextHead\r\n\r\n")

        val expectedOne = injected(chunkedHead) + chunkedBody
        assertEquals(expectedOne + expectedOne + expectedOne + injected(nextHead), out)
    }

    @Test
    fun `chunk data containing CRLF CRLF and header-like bytes is passed through as data`() {
        val data = "\r\n\r\nX-Internal-Sni: data\r\n"
        val body = "${data.length.toString(HEX)}\r\n$data\r\n0\r\n\r\n"
        val out = run(injector(), "$chunkedHead\r\n\r\n$body$nextHead\r\n\r\n")

        assertEquals(injected(chunkedHead) + body + injected(nextHead), out)
    }

    @Test
    fun `an upper-case chunk size and a large chunk are framed`() {
        val data = "x".repeat(0x1A2B)
        val body = "1A2B\r\n$data\r\n0\r\n\r\n"
        val out = run(injector(), "$chunkedHead\r\n\r\n$body$nextHead\r\n\r\n")

        assertEquals(injected(chunkedHead) + body + injected(nextHead), out)
    }

    @Test
    fun `trailers are rejected as Ktor rejects them`() {
        val out = rejects(
            injector(),
            "$chunkedHead\r\n\r\n5\r\nhello\r\n0\r\nX-Internal-Sni: evil\r\n\r\n$nextHead\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `chunk data not followed by CRLF is rejected`() {
        rejects(injector(), "$chunkedHead\r\n\r\n5\r\nhelloX\r\n0\r\n\r\n")
    }

    @Test
    fun `a bare LF after chunk data is rejected`() {
        rejects(injector(), "$chunkedHead\r\n\r\n5\r\nhello\n0\r\n\r\n")
    }

    @Test
    fun `a bare LF ending a chunk-size line is rejected`() {
        rejects(injector(), "$chunkedHead\r\n\r\n5\nhello\r\n0\r\n\r\n")
    }

    @Test
    fun `a non-hex chunk size is rejected, not passed through`() {
        val out = rejects(
            injector(),
            "$chunkedHead\r\n\r\nzz\r\nhello\r\n0\r\n\r\n$nextHead\r\nX-Internal-Sni: evil\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
    }

    @Test
    fun `an empty chunk-size line is rejected`() {
        rejects(injector(), "$chunkedHead\r\n\r\n\r\nhello\r\n0\r\n\r\n")
    }

    @Test
    fun `Transfer-Encoding chunked wins over Content-Length, as in Ktor`() {
        val head = "$chunkedHead\r\nContent-Length: 3"
        val out = run(injector(), "$head\r\n\r\n$chunkedBody$nextHead\r\n\r\n")

        assertEquals(injected(head) + chunkedBody + injected(nextHead), out)
    }

    @Test
    fun `only the first Transfer-Encoding header counts, as in Ktor`() {
        // Ktor reads headers["Transfer-Encoding"], the first value: identity,
        // so the body is framed by Content-Length, not chunked.
        val head = "POST /mcp HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: identity\r\n" +
            "Transfer-Encoding: chunked\r\nContent-Length: 5"
        val out = run(injector(), "$head\r\n\r\nhello$nextHead\r\n\r\n")

        assertEquals(injected(head) + "hello" + injected(nextHead), out)
    }

    @Test
    fun `a transfer coding Ktor does not support is rejected`() {
        rejects(
            injector(),
            "POST /mcp HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n"
        )
    }

    @Test
    fun `a malformed Content-Length is rejected`() {
        rejects(injector(), "POST /mcp HTTP/1.1\r\nHost: h\r\nContent-Length: 5x\r\n\r\nhello")
    }

    @Test
    fun `the request after a Content-Length body is injected`() {
        val head = "POST /mcp HTTP/1.1\r\nHost: h\r\nContent-Length: 5"
        val out = runBytewise(injector(), "$head\r\n\r\nhello$nextHead\r\n\r\n")

        assertEquals(injected(head) + "hello" + injected(nextHead), out)
    }

    private companion object {
        const val INJECTED_TOKEN = "X-Internal-Token: real-token"
        const val INJECTED_SNI = "X-Internal-Sni: real-sni"
        const val HEX = 16
    }
}
