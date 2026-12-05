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
    fun `stripping ignores case and whitespace around the name`() {
        val out = run(
            injector(),
            "GET / HTTP/1.1\r\nx-internal-sni:evil\r\n X-INTERNAL-SNI : evil2\r\n" +
                "x-internal-token: forged\r\nHost: h\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertFalse(out.contains("forged"), out)
        assertEquals(listOf("real-token"), headerValues(out, "X-Internal-Token"))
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
    fun `a folded continuation of a dropped header is dropped with it`() {
        val out = run(
            injector(),
            "GET / HTTP/1.1\r\nX-Internal-Sni: a\r\n\tevil\r\nHost: h\r\n\r\n"
        )

        assertFalse(out.contains("evil"), out)
        assertTrue(out.contains("Host: h\r\n"), out)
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
}
