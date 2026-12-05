package com.rousecontext.bridge

/**
 * Stateful HTTP/1.1 byte stream processor that inserts a fixed header line
 * into every request's header block as bytes stream through.
 *
 * The bridge receives plaintext HTTP over TLS from the external client and
 * copies it to the local MCP server on loopback. To distinguish legitimate
 * bridge-forwarded traffic from a same-device app dialing loopback directly,
 * we inject a secret `X-Internal-Token` header on each request. The local
 * Ktor server then rejects any request missing the header. See issue #177.
 *
 * The injector sits on the TLS -> socket path and operates entirely on
 * byte buffers: it never parses or mutates request bodies, only headers.
 *
 * HTTP/1.1 persistent connections are handled -- after a request body is
 * fully forwarded (via Content-Length or chunked encoding), the injector
 * loops back to header-scanning for the next request.
 *
 * Header lines must end in strict CRLF. Ktor CIO also accepts a bare LF;
 * the injector rejects one instead (and a bare CR), ending the connection,
 * because a header block the two split differently could carry a header the
 * stripper never saw (#895). See [HttpFramingException].
 *
 * Framing limits (see [HttpFramingLimitExceededException]): because nothing is
 * emitted downstream until the header terminator arrives, the local Ktor
 * server cannot police a header block that never terminates -- it has not
 * received a byte of it. This class therefore enforces its own caps, matched to
 * Ktor CIO 3.4.2's so that nothing this layer accepts is something Ktor would
 * then reject on size:
 *
 *  - [MAX_HEADER_LINE_BYTES] per header line, equal to ktor-http-cio's
 *    `HTTP_LINE_LIMIT` (8192), the limit `parseRequest`/`parseHeaders` pass to
 *    `readLineStrictTo`.
 *  - [MAX_CHUNK_SIZE_LINE_BYTES] per chunk-size line, equal to
 *    ktor-http-cio's `MAX_CHUNK_SIZE_LENGTH` (128), the bound on
 *    `parseChunkSize`'s scan.
 *  - [MAX_HEADER_BLOCK_BYTES] for the whole header block. Ktor CIO has no
 *    block-level cap at all, so this one undercuts rather than matches: the
 *    per-line limit alone bounds nothing when a peer sends limitless
 *    well-formed lines.
 *
 * Exceeding any of them puts the injector in a terminal failed state and
 * throws. It does NOT fall through to [State.PASSTHROUGH]: passthrough would
 * forward the request without the `X-Internal-Token` header, which merely
 * fails closed at the Ktor guard *after* the bytes have already been consumed
 * and copied.
 *
 * Not thread-safe: construct one per connection; feed bytes via [feed] in
 * a single coroutine.
 */
internal class HttpHeaderInjector(
    headerLines: List<String>,
    /**
     * Header names (case-insensitive) dropped from every client request
     * before [headerLines] are appended. The injected headers are trusted by
     * the local server, so a client must not be able to supply its own copy:
     * Ktor would hand the first of two values to a plain lookup. See #812.
     */
    strippedHeaderNames: Set<String> = emptySet()
) {
    /** A single injected line and nothing stripped -- the #177 shape. */
    constructor(headerLine: String) : this(listOf(headerLine))

    private val stripped: Set<String> = strippedHeaderNames.map { it.lowercase() }.toSet()

    private enum class State { HEADERS, BODY_FIXED, BODY_CHUNKED, PASSTHROUGH, FAILED }

    private var state: State = State.HEADERS
    private val headerBuf = StringBuilder()

    /** Index in [headerBuf] where the header line currently being read starts. */
    private var headerLineStart = 0
    private var bodyRemaining: Long = 0
    private var chunkRemaining: Long = -1
    private var chunkSizeBuf = StringBuilder()
    private var failedOnLimit = false

    private val injectedBytes: ByteArray =
        headerLines.joinToString(separator = "") { "$it\r\n" }.toByteArray(Charsets.ISO_8859_1)

    /**
     * Consume [input] of length [length] and emit the transformed stream via
     * [emit]. A single feed may emit zero or more byte chunks.
     */
    @Throws(HttpFramingException::class)
    fun feed(input: ByteArray, offset: Int, length: Int, emit: (ByteArray, Int, Int) -> Unit) {
        if (state == State.FAILED) {
            // Terminal. A caller that ignored the first throw must not be able
            // to get bytes forwarded by feeding more.
            throw framingException(FAILED_STATE_MESSAGE)
        }
        var i = offset
        val end = offset + length
        while (i < end) {
            when (state) {
                State.FAILED -> throw framingException(FAILED_STATE_MESSAGE)
                State.HEADERS -> i = consumeHeaderBytes(input, i, end, emit)
                State.BODY_FIXED -> i = consumeFixedBody(input, i, end, emit)
                State.BODY_CHUNKED -> i = consumeChunkedBody(input, i, end, emit)
                State.PASSTHROUGH -> {
                    emit(input, i, end - i)
                    i = end
                }
            }
        }
    }

    /**
     * Buffers header bytes and acts on each line as its CRLF arrives. Leading
     * empty lines before a request line are forwarded at once, as Ktor skips
     * them. The blank line that ends a non-empty block emits the whole block,
     * reserved headers stripped and trusted headers appended.
     *
     * Only strict CRLF is accepted (#895). Ktor also takes a bare LF as a line
     * ending; rather than mirror that, any LF not preceded by CR, and any CR
     * not followed by LF, ends the connection. On the CRLF-only subset this
     * accepts, the injector and Ktor split lines and blocks identically.
     */
    private fun consumeHeaderBytes(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        var i = start
        while (i < end) {
            val c = (input[i].toInt() and 0xFF).toChar()
            headerBuf.append(c)
            i++
            enforceHeaderLimits()
            if (c != '\n') continue
            val lineEnd = headerBuf.length - 1
            if (lineEnd == headerLineStart || headerBuf[lineEnd - 1] != '\r') {
                failFraming("bare LF line ending in an HTTP header block")
            }
            val line = headerBuf.substring(headerLineStart, lineEnd - 1)
            if (line.indexOf('\r') >= 0) {
                failFraming("bare CR in an HTTP header line")
            }
            when {
                line.isNotEmpty() -> headerLineStart = headerBuf.length
                headerLineStart == 0 -> {
                    // An empty line before any request line: Ktor skips it.
                    emit(CRLF, 0, CRLF.size)
                    headerBuf.setLength(0)
                }
                else -> {
                    // headerBuf is now "<request line>CRLF(<header>CRLF)*CRLF".
                    val lines = headerBuf.substring(0, headerLineStart - CRLF.size)
                        .split("\r\n")
                    headerBuf.setLength(0)
                    headerLineStart = 0
                    emitBlock(lines, emit)
                    return i
                }
            }
        }
        return i
    }

    /**
     * Enforced after every appended byte rather than once per line, so a peer
     * that sends one endless line is stopped at the limit instead of at the
     * next `\n` it never sends.
     */
    private fun enforceHeaderLimits() {
        if (headerBuf.length - headerLineStart > MAX_HEADER_LINE_BYTES) {
            failFraming(
                "HTTP header line exceeded $MAX_HEADER_LINE_BYTES bytes " +
                    "(Ktor CIO's HTTP_LINE_LIMIT)",
                limit = true
            )
        }
        if (headerBuf.length > MAX_HEADER_BLOCK_BYTES) {
            failFraming(
                "HTTP header block exceeded $MAX_HEADER_BLOCK_BYTES bytes " +
                    "with no \\r\\n\\r\\n terminator",
                limit = true
            )
        }
    }

    /**
     * Enters the terminal [State.FAILED], drops both buffers so the memory is
     * released immediately, and throws. Never returns, and in particular never
     * degrades to [State.PASSTHROUGH]. [limit] picks
     * [HttpFramingLimitExceededException] over the general
     * [HttpFramingException]; every later [feed] throws the same kind.
     */
    private fun failFraming(reason: String, limit: Boolean = false): Nothing {
        state = State.FAILED
        failedOnLimit = limit
        headerBuf.setLength(0)
        headerLineStart = 0
        chunkSizeBuf.setLength(0)
        throw framingException(reason)
    }

    private fun framingException(reason: String): HttpFramingException = if (failedOnLimit) {
        HttpFramingLimitExceededException(reason)
    } else {
        HttpFramingException(reason)
    }

    /**
     * Emits one header block: the request line, every header line not named
     * in [stripped], the trusted header lines, then the blank line. Framing is
     * then read from the headers as emitted, which are the ones Ktor sees.
     *
     * A header is dropped when its name, trimmed and case-folded, is reserved
     * -- whatever surrounds it, so dropping never depends on fold handling.
     * An obs-fold continuation (leading space or tab) of a dropped header is
     * dropped with it, so it cannot fold onto the line before. (Ktor rejects
     * folding outright; this only keeps a folded copy from reaching it.)
     */
    private fun emitBlock(lines: List<String>, emit: (ByteArray, Int, Int) -> Unit) {
        val kept = ArrayList<String>(lines.size)
        var droppingFold = false
        for (index in 1 until lines.size) {
            val line = lines[index]
            val isContinuation = line.startsWith(' ') || line.startsWith('\t')
            val drop = headerName(line) in stripped || (isContinuation && droppingFold)
            if (!isContinuation) droppingFold = drop
            if (!drop) kept.add(line)
        }
        val block = buildString {
            append(lines[0]).append("\r\n")
            for (line in kept) append(line).append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        emit(block, 0, block.size)
        emit(injectedBytes, 0, injectedBytes.size)
        emit(CRLF, 0, CRLF.size)
        transitionAfterHeaders(kept.joinToString("\r\n"))
    }

    private fun transitionAfterHeaders(rawHeaders: String) {
        val contentLength = parseContentLength(rawHeaders)
        val chunked = isChunked(rawHeaders)
        when {
            chunked -> {
                state = State.BODY_CHUNKED
                chunkRemaining = -1
                chunkSizeBuf.setLength(0)
            }
            contentLength != null && contentLength > 0 -> {
                state = State.BODY_FIXED
                bodyRemaining = contentLength
            }
            else -> {
                // Zero-length body or missing framing: the next thing on the
                // wire will be the next request's start line (or connection
                // close). Go straight back to HEADERS.
                state = State.HEADERS
            }
        }
    }

    private fun consumeFixedBody(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        val available = (end - start).toLong()
        val take = minOf(available, bodyRemaining).toInt()
        if (take > 0) {
            emit(input, start, take)
            bodyRemaining -= take
        }
        if (bodyRemaining == 0L) {
            state = State.HEADERS
        }
        return start + take
    }

    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount")
    private fun consumeChunkedBody(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        var i = start
        while (i < end) {
            if (chunkRemaining < 0) {
                // Read chunk size line.
                val b = input[i]
                emit(input, i, 1)
                i++
                if (b == '\n'.code.toByte()) {
                    val line = chunkSizeBuf.toString().trim()
                    chunkSizeBuf.setLength(0)
                    val sizeStr = line.substringBefore(';').trim()
                    val size = runCatching { sizeStr.toLong(HEX_RADIX) }.getOrNull()
                    if (size == null) {
                        // Malformed framing; fall through to passthrough so we
                        // don't silently drop data. The local Ktor server will
                        // reject the request.
                        state = State.PASSTHROUGH
                        return i
                    }
                    if (size == 0L) {
                        // Last chunk. Trailer may follow; simplest is to switch
                        // to HEADERS-scanning, which will pick up the trailing
                        // CRLF and then the next request line.
                        chunkRemaining = TRAILER_MODE
                    } else {
                        chunkRemaining = size
                    }
                } else if (b != '\r'.code.toByte()) {
                    chunkSizeBuf.append((b.toInt() and 0xFF).toChar())
                    if (chunkSizeBuf.length > MAX_CHUNK_SIZE_LINE_BYTES) {
                        failFraming(
                            "HTTP chunk-size line exceeded $MAX_CHUNK_SIZE_LINE_BYTES bytes " +
                                "(Ktor CIO's MAX_CHUNK_SIZE_LENGTH)",
                            limit = true
                        )
                    }
                }
            } else if (chunkRemaining == TRAILER_MODE) {
                // We've seen size=0; consume any trailer headers + the final
                // CRLF until we see \r\n\r\n, then reset to HEADERS. Cheap
                // implementation: reuse the header scanner.
                state = State.HEADERS
                // Push the remaining bytes back through by returning i so the
                // outer loop dispatches to HEADERS.
                return i
            } else {
                val available = (end - i).toLong()
                val take = minOf(available, chunkRemaining).toInt()
                if (take > 0) {
                    emit(input, i, take)
                    chunkRemaining -= take
                    i += take
                }
                if (chunkRemaining == 0L) {
                    // CRLF terminator after chunk data.
                    chunkRemaining = -1
                }
            }
        }
        return i
    }

    companion object {
        private val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        private const val HEX_RADIX = 16
        private const val TRAILER_MODE = Long.MIN_VALUE

        /** ktor-http-cio 3.4.2 `HttpParser.HTTP_LINE_LIMIT`. */
        internal const val MAX_HEADER_LINE_BYTES = 8 * 1024

        /** ktor-http-cio 3.4.2 `ChunkedTransferEncoding.MAX_CHUNK_SIZE_LENGTH`. */
        internal const val MAX_CHUNK_SIZE_LINE_BYTES = 128

        /** No Ktor CIO equivalent -- see the class kdoc. */
        internal const val MAX_HEADER_BLOCK_BYTES = 64 * 1024

        private const val FAILED_STATE_MESSAGE =
            "HTTP framing already rejected on this connection"

        /** A header line's name, trimmed and lower-cased; `""` if it has no colon. */
        private fun headerName(line: String): String {
            val colon = line.indexOf(':')
            return if (colon < 0) "" else line.substring(0, colon).trim().lowercase()
        }

        private fun parseContentLength(headers: String): Long? {
            for (line in headers.split("\r\n")) {
                val colon = line.indexOf(':')
                if (colon > 0 &&
                    line.substring(0, colon).trim()
                        .equals("Content-Length", ignoreCase = true)
                ) {
                    return runCatching {
                        line.substring(colon + 1).trim().toLong()
                    }.getOrNull()
                }
            }
            return null
        }

        private fun isChunked(headers: String): Boolean {
            for (line in headers.split("\r\n")) {
                val colon = line.indexOf(':')
                if (colon > 0 &&
                    line.substring(0, colon).trim()
                        .equals("Transfer-Encoding", ignoreCase = true)
                ) {
                    val v = line.substring(colon + 1).trim().lowercase()
                    if (v.contains("chunked")) return true
                }
            }
            return false
        }
    }
}
