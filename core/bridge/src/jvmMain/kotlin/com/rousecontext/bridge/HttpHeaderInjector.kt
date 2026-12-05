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
 * Any deviation from HTTP/1.1 header framing -- for example, a request with
 * neither `Content-Length` nor `Transfer-Encoding: chunked` on a method that
 * may carry a body -- falls through to passthrough, which means the next
 * request on the same connection will be misframed. This is acceptable
 * because the MCP clients we bridge do comply with HTTP/1.1 framing, and the
 * local Ktor server will close the connection on any malformed request.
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

    private val injectedBytes: ByteArray =
        headerLines.joinToString(separator = "") { "$it\r\n" }.toByteArray(Charsets.ISO_8859_1)

    /**
     * Consume [input] of length [length] and emit the transformed stream via
     * [emit]. A single feed may emit zero or more byte chunks.
     */
    @Throws(HttpFramingLimitExceededException::class)
    fun feed(input: ByteArray, offset: Int, length: Int, emit: (ByteArray, Int, Int) -> Unit) {
        if (state == State.FAILED) {
            // Terminal. A caller that ignored the first throw must not be able
            // to get bytes forwarded by feeding more.
            throw HttpFramingLimitExceededException(FAILED_STATE_MESSAGE)
        }
        var i = offset
        val end = offset + length
        while (i < end) {
            when (state) {
                State.FAILED -> throw HttpFramingLimitExceededException(FAILED_STATE_MESSAGE)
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

    private fun consumeHeaderBytes(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        // Scan forward until we either find the \r\n\r\n boundary or run out
        // of bytes in this chunk. Buffer everything seen so far as ASCII.
        var i = start
        while (i < end) {
            val c = (input[i].toInt() and 0xFF).toChar()
            headerBuf.append(c)
            i++
            if (c == '\n') headerLineStart = headerBuf.length
            enforceHeaderLimits()
            val idx = indexOfHeaderEnd(headerBuf)
            if (idx >= 0) {
                // Full header block captured. Emit it with the injected line.
                emitInjectedHeaders(headerBuf.substring(0, idx), emit)
                val rawHeaders = headerBuf.toString()
                transitionAfterHeaders(rawHeaders)
                headerBuf.setLength(0)
                headerLineStart = 0
                return i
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
                    "(Ktor CIO's HTTP_LINE_LIMIT)"
            )
        }
        if (headerBuf.length > MAX_HEADER_BLOCK_BYTES) {
            failFraming(
                "HTTP header block exceeded $MAX_HEADER_BLOCK_BYTES bytes " +
                    "with no \\r\\n\\r\\n terminator"
            )
        }
    }

    /**
     * Enters the terminal [State.FAILED], drops both buffers so the memory is
     * released immediately, and throws. Never returns, and in particular never
     * degrades to [State.PASSTHROUGH].
     */
    private fun failFraming(reason: String): Nothing {
        state = State.FAILED
        headerBuf.setLength(0)
        headerLineStart = 0
        chunkSizeBuf.setLength(0)
        throw HttpFramingLimitExceededException(reason)
    }

    private fun emitInjectedHeaders(fullHeaderBlock: String, emit: (ByteArray, Int, Int) -> Unit) {
        // fullHeaderBlock ends just before the final blank line (i.e. at the
        // second \r\n of the last header). We emit:
        //   <original request line + headers, reserved ones stripped>\r\n
        //   <each injected header>\r\n
        //   \r\n
        val startBytes = stripReserved(fullHeaderBlock).toByteArray(Charsets.ISO_8859_1)
        emit(startBytes, 0, startBytes.size)
        emit(CRLF, 0, CRLF.size)
        emit(injectedBytes, 0, injectedBytes.size)
        emit(CRLF, 0, CRLF.size)
    }

    /**
     * [headerBlock] (request line plus headers, no final line break) with
     * every header named in [stripped] removed.
     *
     * Lines are split on bare LF, not CRLF, because Ktor's parser accepts
     * either ending: a header hidden behind a bare LF is still a header to
     * the server, so it must be one here too. A dropped header's obs-fold
     * continuation lines (leading space or tab) are dropped with it, so they
     * cannot fold onto the line before.
     */
    private fun stripReserved(headerBlock: String): String {
        if (stripped.isEmpty()) return headerBlock
        val lines = headerBlock.split('\n')
        val kept = ArrayList<String>(lines.size)
        var droppingFold = false
        lines.forEachIndexed { index, line ->
            val isContinuation = index > 0 && (line.startsWith(' ') || line.startsWith('\t'))
            val drop = when {
                index == 0 -> false // request line
                isContinuation -> droppingFold
                else -> line.substringBefore(':').trim().lowercase() in stripped
            }
            if (!isContinuation) droppingFold = drop
            if (!drop) kept.add(line)
        }
        // [headerBlock] carries no final line break, so its last line has no
        // CR. If that line was dropped, the new last line still ends in the
        // CR of its old CRLF; left in place, the caller's CRLF would follow
        // it and Ktor would reject the stray CR with a 400.
        return kept.joinToString("\n").removeSuffix("\r")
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
                                "(Ktor CIO's MAX_CHUNK_SIZE_LENGTH)"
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
            "HTTP framing limit already exceeded on this connection"

        /**
         * Return the index of the character just before the `\r\n\r\n`
         * boundary in [buf], or -1 if not yet present.
         */
        private fun indexOfHeaderEnd(buf: StringBuilder): Int {
            if (buf.length < HEADER_TERMINATOR_LEN) return -1
            val last = buf.length - 1
            // Inline substring comparison against "\r\n\r\n" avoids a detekt
            // ComplexCondition flag on the chained `&&` version.
            var ok = true
            for (j in 0 until HEADER_TERMINATOR_LEN) {
                if (buf[last - j] != HEADER_TERMINATOR_REV[j]) {
                    ok = false
                    break
                }
            }
            // Return index excluding the final \r\n so we can splice in the
            // new header BEFORE the blank line.
            return if (ok) last - (HEADER_TERMINATOR_LEN - 1) else -1
        }

        private const val HEADER_TERMINATOR_LEN = 4

        // Reverse order so buf[last - j] matches HEADER_TERMINATOR_REV[j].
        private val HEADER_TERMINATOR_REV = charArrayOf('\n', '\r', '\n', '\r')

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
