package com.rousecontext.bridge

import java.io.IOException

/**
 * Raised by [HttpHeaderInjector] when the peer's request exceeds the HTTP/1.1
 * framing limits this layer is willing to buffer.
 *
 * The injector sits on the first plaintext byte after the TLS handshake --
 * ahead of HTTP parsing, ahead of the `X-Internal-Token` guard, ahead of
 * OAuth -- and it holds a request's whole header block in memory until the
 * `\r\n\r\n` terminator arrives. Nothing reaches the local Ktor server until
 * then, so Ktor's own limits cannot fire on a peer that simply never sends the
 * terminator: Ktor receives zero bytes while the buffer grows. The limits in
 * [HttpHeaderInjector] exist to bound that; this exception is how they are
 * reported.
 *
 * Deliberately an [IOException], because
 * `TunnelFailureReporting.classifyTunnelFailure` files an [IOException] as
 * `PeerOrTransport`: a peer sending malformed framing is something the peer
 * did, not a defect in this layer. It is logged at INFO so a *rate* stays
 * visible -- a sudden rise is what this being abused looks like -- without
 * spending a non-fatal crash report per attempt, which would hand a remote
 * caller a crash-report spam channel.
 */
internal class HttpFramingLimitExceededException(message: String) : HttpFramingException(message)

/**
 * Raised by [HttpHeaderInjector] when the peer's bytes are not HTTP/1.1
 * framing the injector can be sure the local Ktor server reads the same way:
 * a bare LF or CR line ending, a malformed chunk, trailers, an unusable
 * `Content-Length` or `Transfer-Encoding`, or a framing limit exceeded
 * ([HttpFramingLimitExceededException]). See #895.
 *
 * Every such case ends the connection rather than degrading to passthrough:
 * if the injector and Ktor disagreed about where a header block starts, a
 * header the stripper never saw could reach the server. An [IOException] for
 * the same reason as [HttpFramingLimitExceededException]: it is something the
 * peer did.
 */
internal open class HttpFramingException(message: String) : IOException(message)
