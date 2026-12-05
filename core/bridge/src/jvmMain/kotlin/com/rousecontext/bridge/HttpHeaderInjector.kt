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
 * loops back to header-scanning for the next request. Body framing mirrors
 * Ktor CIO 3.4.2's `parseHttpBody` and `decodeChunked` exactly, including
 * their refusals: chunked trailers, which Ktor does not support, end the
 * connection (#895).
 *
 * Header lines must end in strict CRLF. Ktor CIO also accepts a bare LF;
 * the injector rejects one instead (and a bare CR), ending the connection,
 * because a header block the two split differently could carry a header the
 * stripper never saw (#895). For the same reason every header name must be
 * RFC 9110 token characters directly followed by the colon, and a request
 * whose body Ktor would read to EOF is refused. See [HttpFramingException].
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
 * throws. It never falls through to forwarding bytes unexamined: that would
 * forward the request without the `X-Internal-Token` header, which merely
 * fails closed at the Ktor guard *after* the bytes have already been consumed
 * and copied -- and, were the framing misread, could forward a client's
 * reserved header unstripped (#895).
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

    private enum class State {
        HEADERS,
        BODY_FIXED,

        /** Reading a chunk-size line, as Ktor's `parseChunkSize` does. */
        CHUNK_SIZE,

        /** Forwarding [chunkRemaining] bytes of chunk data. */
        CHUNK_DATA,

        /** Expecting the strict CRLF after chunk data, or after the last chunk. */
        CHUNK_CRLF,
        FAILED
    }

    private var state: State = State.HEADERS
    private val headerBuf = StringBuilder()

    /** Index in [headerBuf] where the header line currently being read starts. */
    private var headerLineStart = 0
    private var bodyRemaining: Long = 0
    private var chunkRemaining: Long = 0

    /** The chunk-size line read so far; only its length matters (the limit). */
    private var chunkSizeBuf = StringBuilder()
    private var chunkSize = 0L
    private var chunkInExtension = false
    private var chunkInQuotes = false
    private var chunkAfterCr = false

    /** In [State.CHUNK_CRLF]: whether the CR has been seen. */
    private var chunkCrSeen = false

    /** In [State.CHUNK_CRLF]: whether this CRLF ends the last chunk. */
    private var lastChunk = false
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
                State.CHUNK_SIZE -> i = consumeChunkSize(input, i, end, emit)
                State.CHUNK_DATA -> i = consumeChunkData(input, i, end, emit)
                State.CHUNK_CRLF -> i = consumeChunkCrlf(input, i, emit)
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
                line.isNotEmpty() -> {
                    // The first line is the request line; every later one a header.
                    if (headerLineStart != 0) requireTokenHeaderName(line)
                    headerLineStart = headerBuf.length
                }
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
     * degrades to forwarding bytes unexamined. [limit] picks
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
     * Ends the connection unless [line] is `name:value` with a [name] of RFC
     * 9110 token characters only, the colon directly after it (#895).
     *
     * Ktor CIO decodes header lines as UTF-8 and keeps any character that is
     * not a delimiter in a name, so a lone 0xA0 byte (U+FFFD to Ktor, U+00A0
     * to a Latin-1 reader that trims Unicode whitespace) makes a name the two
     * would read differently. On token names they agree exactly. Whitespace
     * before the colon and obs-fold lines, both of which Ktor also refuses,
     * fail here too, so no reserved header can hide behind either.
     */
    private fun requireTokenHeaderName(line: String) {
        val colon = line.indexOf(':')
        if (colon <= 0) failFraming("HTTP header line with no name or no colon")
        for (j in 0 until colon) {
            if (!isTokenChar(line[j])) failFraming("non-token character in an HTTP header name")
        }
    }

    /**
     * Emits one header block: the request line, every header line not named
     * in [stripped], the trusted header lines, then the blank line. Framing is
     * then read from the headers as emitted, which are the ones Ktor sees.
     * Every header name here has already passed [requireTokenHeaderName], so
     * matching is an exact case-insensitive comparison.
     */
    private fun emitBlock(lines: List<String>, emit: (ByteArray, Int, Int) -> Unit) {
        val kept = lines.subList(1, lines.size).filter { headerName(it) !in stripped }
        val block = buildString {
            append(lines[0]).append("\r\n")
            for (line in kept) append(line).append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        emit(block, 0, block.size)
        emit(injectedBytes, 0, injectedBytes.size)
        emit(CRLF, 0, CRLF.size)
        transitionAfterHeaders(lines[0].substringBefore(' '), kept)
    }

    /**
     * Chooses the body framing from [headers] (the header lines as emitted,
     * which are the ones Ktor reads) the way Ktor CIO 3.4.2's `expectHttpBody`
     * and `parseHttpBody` do: the first `Transfer-Encoding` wins if it is
     * chunked, otherwise the first `Content-Length`, otherwise no body. Values
     * Ktor would refuse are refused here too, so the two never frame a body
     * differently.
     *
     * One Ktor branch is refused rather than mirrored: with no length and no
     * chunked coding, Ktor reads the body to EOF when the request carries a
     * non-chunked coding, or `Connection: close` on a method other than GET,
     * HEAD or OPTIONS. Forwarding that unexamined would put later bytes past
     * the stripper; injecting into it would write the trusted headers into the
     * handler's body. No HTTP/1.1 client needs it.
     */
    private fun transitionAfterHeaders(method: String, headers: List<String>) {
        val transferEncoding = firstHeaderValue(headers, "transfer-encoding")
        if (transferEncoding != null && isTransferEncodingChunked(transferEncoding)) {
            state = State.CHUNK_SIZE
            resetChunkSizeLine()
            return
        }
        val contentLength = firstHeaderValue(headers, "content-length")?.let { value ->
            value.takeIf { v ->
                v.isNotEmpty() &&
                    v.length <= MAX_DECIMAL_DIGITS &&
                    v.all { it in '0'..'9' }
            }
                ?.toLong()
                ?: failFraming("unusable Content-Length in an HTTP request")
        }
        if (contentLength == null && readsBodyToEof(method, transferEncoding, headers)) {
            failFraming("HTTP request body delimited only by connection close")
        }
        if (contentLength != null && contentLength > 0) {
            state = State.BODY_FIXED
            bodyRemaining = contentLength
        } else {
            // No body: the next bytes are the next request (or EOF).
            state = State.HEADERS
        }
    }

    /** Whether Ktor would read this length-less, non-chunked request's body to EOF. */
    private fun readsBodyToEof(
        method: String,
        transferEncoding: String?,
        headers: List<String>
    ): Boolean {
        // A non-chunked coding with no length: Ktor expects a body and either
        // reads to EOF or fails the request. Refused either way.
        if (transferEncoding != null) return true
        if (method in BODYLESS_METHODS) return false
        val connection = firstHeaderValue(headers, "connection") ?: return false
        // Ktor's ConnectionOptions.parse: tokens split on space and comma
        // only (a tab is part of a token), each matched case-insensitively.
        return connection.split(' ', ',').any { it.equals("close", ignoreCase = true) }
    }

    /** Ktor's `isTransferEncodingChunked`, failing the connection where Ktor throws. */
    private fun isTransferEncodingChunked(value: String): Boolean {
        if (value.equals("chunked", ignoreCase = true)) return true
        if (value.equals("identity", ignoreCase = true)) return false
        var chunked = false
        for (token in value.split(',')) {
            when (token.trim(' ', '\t').lowercase()) {
                "chunked" -> {
                    if (chunked) failFraming("double-chunked Transfer-Encoding")
                    chunked = true
                }
                "identity" -> Unit
                else -> failFraming("unsupported Transfer-Encoding in an HTTP request")
            }
        }
        return chunked
    }

    private fun consumeFixedBody(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        val take = minOf((end - start).toLong(), bodyRemaining).toInt()
        if (take > 0) {
            emit(input, start, take)
            bodyRemaining -= take
        }
        if (bodyRemaining == 0L) {
            state = State.HEADERS
        }
        return start + take
    }

    private fun resetChunkSizeLine() {
        chunkSizeBuf.setLength(0)
        chunkSize = 0L
        chunkInExtension = false
        chunkInQuotes = false
        chunkAfterCr = false
    }

    /**
     * A port of ktor-http-cio 3.4.2 `parseChunkSize`, one byte at a time:
     * hex digits, an optional `;` extension (ignored, with quoted strings
     * skipped whole), and a line that must end in CRLF. Each byte is forwarded
     * as it is read.
     */
    private fun consumeChunkSize(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        var i = start
        while (i < end) {
            val b = input[i]
            emit(input, i, 1)
            i++
            chunkSizeBuf.append((b.toInt() and 0xFF).toChar())
            val position = chunkSizeBuf.length
            if (position > MAX_CHUNK_SIZE_LINE_BYTES) {
                failFraming(
                    "HTTP chunk-size line exceeded $MAX_CHUNK_SIZE_LINE_BYTES bytes " +
                        "(Ktor CIO's MAX_CHUNK_SIZE_LENGTH)",
                    limit = true
                )
            }
            // Ktor skips a quoted byte before updating its after-CR flag.
            if (chunkInQuotes && b != QUOTE) continue
            if (chunkSizeByte(b, position)) {
                startChunk()
                return i
            }
            chunkAfterCr = b == CR
        }
        return i
    }

    /** One byte of a chunk-size line; true when the line is complete. */
    private fun chunkSizeByte(b: Byte, position: Int): Boolean {
        when (b) {
            CR -> Unit
            LF -> {
                if (!chunkAfterCr) failFraming("bare LF ending an HTTP chunk-size line")
                if (position < MIN_CHUNK_SIZE_LINE) failFraming("empty HTTP chunk size")
                return true
            }
            QUOTE -> chunkInQuotes = !chunkInQuotes
            SEMICOLON -> {
                if (position == 1) failFraming("empty HTTP chunk size")
                chunkInExtension = true
            }
            else -> if (!chunkInExtension) addChunkSizeDigit(b)
        }
        return false
    }

    private fun addChunkSizeDigit(b: Byte) {
        val digit = Character.digit((b.toInt() and 0xFF).toChar(), HEX_RADIX)
        if (digit < 0 || (b.toInt() and 0xFF) > ASCII_MAX) {
            failFraming("invalid character in an HTTP chunk size")
        }
        if (chunkSize and CHUNK_SIZE_OVERFLOW_MASK != 0L) {
            failFraming("HTTP chunk size overflow (Ktor's limit, 60 bits)", limit = true)
        }
        chunkSize = (chunkSize shl HEX_DIGIT_BITS) or digit.toLong()
    }

    private fun startChunk() {
        val size = chunkSize
        resetChunkSizeLine()
        if (size == 0L) {
            // Ktor reads exactly CRLF after the last chunk: no trailers.
            lastChunk = true
            chunkCrSeen = false
            state = State.CHUNK_CRLF
        } else {
            chunkRemaining = size
            state = State.CHUNK_DATA
        }
    }

    private fun consumeChunkData(
        input: ByteArray,
        start: Int,
        end: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        val take = minOf((end - start).toLong(), chunkRemaining).toInt()
        if (take > 0) {
            emit(input, start, take)
            chunkRemaining -= take
        }
        if (chunkRemaining == 0L) {
            lastChunk = false
            chunkCrSeen = false
            state = State.CHUNK_CRLF
        }
        return start + take
    }

    /**
     * Ktor's `skipCrLf`: exactly CR then LF, after chunk data and after the
     * last chunk. Anything else -- trailers included, which Ktor does not
     * support -- ends the connection.
     */
    private fun consumeChunkCrlf(
        input: ByteArray,
        i: Int,
        emit: (ByteArray, Int, Int) -> Unit
    ): Int {
        val b = input[i]
        val expected = if (chunkCrSeen) LF else CR
        if (b != expected) {
            failFraming(
                if (lastChunk) {
                    "HTTP chunked trailers (unsupported by Ktor) or no CRLF after the last chunk"
                } else {
                    "no CRLF after HTTP chunk data"
                }
            )
        }
        emit(input, i, 1)
        if (chunkCrSeen) {
            state = if (lastChunk) State.HEADERS else State.CHUNK_SIZE
        }
        chunkCrSeen = !chunkCrSeen
        return i + 1
    }

    companion object {
        private val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
        private const val QUOTE = '"'.code.toByte()
        private const val SEMICOLON = ';'.code.toByte()
        private const val HEX_RADIX = 16
        private const val HEX_DIGIT_BITS = 4
        private const val ASCII_MAX = 0x7F

        /** Ktor's overflow check: a top hex digit already set. */
        private const val CHUNK_SIZE_OVERFLOW_MASK = -0x1000000000000000L

        /** Ktor's `i < 3` check: at least one byte before the CRLF. */
        private const val MIN_CHUNK_SIZE_LINE = 3

        /** Long.MAX_VALUE has 19 decimal digits. */
        private const val MAX_DECIMAL_DIGITS = 18

        /** ktor-http-cio 3.4.2 `HttpParser.HTTP_LINE_LIMIT`. */
        internal const val MAX_HEADER_LINE_BYTES = 8 * 1024

        /** ktor-http-cio 3.4.2 `ChunkedTransferEncoding.MAX_CHUNK_SIZE_LENGTH`. */
        internal const val MAX_CHUNK_SIZE_LINE_BYTES = 128

        /** No Ktor CIO equivalent -- see the class kdoc. */
        internal const val MAX_HEADER_BLOCK_BYTES = 64 * 1024

        private const val FAILED_STATE_MESSAGE =
            "HTTP framing already rejected on this connection"

        /** Methods for which Ktor's `expectHttpBody` never reads a length-less body. */
        private val BODYLESS_METHODS = setOf("GET", "HEAD", "OPTIONS")

        /** RFC 9110 `tchar`, the only characters allowed in a header name. */
        private const val TOKEN_PUNCTUATION = "!#$%&'*+-.^_`|~"

        private fun isTokenChar(c: Char): Boolean =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in TOKEN_PUNCTUATION

        /**
         * A validated header line's name, lower-cased and untrimmed: only
         * token characters precede the colon, so there is nothing to trim.
         */
        private fun headerName(line: String): String = line.substringBefore(':', "").lowercase()

        /**
         * The value of the first header named [lowerName] (as Ktor's
         * `headers[name]` returns it), trimmed of spaces and tabs only (U+00A0 is
         * not whitespace to Ktor's decoder); `null` if there is none.
         */
        private fun firstHeaderValue(headers: List<String>, lowerName: String): String? =
            headers.firstOrNull { headerName(it) == lowerName }
                ?.substringAfter(':')
                ?.trim(' ', '\t')
    }
}
