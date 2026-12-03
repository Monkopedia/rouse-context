package com.rousecontext.testfixtures.tls

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer

/**
 * The key-exchange part of a TLS ClientHello: what a client offers, in order.
 * Group ids are the IANA TLS Supported Groups codepoints.
 */
data class OfferedGroups(val supportedGroups: List<Int>, val keyShareGroups: List<Int>)

/** IANA TLS Supported Groups codepoints the tests care about. */
object TlsGroups {
    const val X25519 = 0x001D
    const val SECP256R1 = 0x0017
    const val X25519_MLKEM768 = 0x11EC
}

/**
 * A loopback TCP listener that reads the first TLS record a client sends,
 * parses its ClientHello, then hangs up. Lets a test see exactly what a TLS
 * client offers without a server that could influence the offer.
 */
class ClientHelloCapture : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    /** Number of TCP connections that reached this listener. */
    @Volatile
    var acceptedConnections = 0
        private set

    /**
     * Blocks until one client connects, then returns the groups its
     * ClientHello offered and hangs up. Shared by the `:core:tunnel` and
     * `:app` post-quantum TLS tests (#865).
     */
    fun captureOne(): OfferedGroups = server.accept().use { socket ->
        acceptedConnections++
        val input = DataInputStream(socket.getInputStream())
        parseClientHello(readHandshakeMessage(input))
    }

    /**
     * Whether any client connected within [timeoutMs]. Used to prove a
     * fail-closed path made no connection attempt at all.
     */
    fun sawConnectionWithin(timeoutMs: Int): Boolean {
        server.soTimeout = timeoutMs
        return try {
            server.accept().close()
            acceptedConnections++
            true
        } catch (_: java.net.SocketTimeoutException) {
            false
        }
    }

    override fun close() = server.close()

    private fun readHandshakeMessage(input: DataInputStream): ByteArray {
        // A ClientHello can span records (a PQ key share is >1 KB); concatenate
        // handshake-record payloads until the declared message length is in.
        val out = java.io.ByteArrayOutputStream()
        var needed = -1
        while (needed < 0 || out.size() < needed) {
            val contentType = input.readUnsignedByte()
            require(contentType == HANDSHAKE_RECORD) { "Not a TLS handshake record: $contentType" }
            input.readUnsignedShort() // legacy record version
            val length = input.readUnsignedShort()
            val fragment = ByteArray(length)
            input.readFully(fragment)
            out.write(fragment)
            if (needed < 0 && out.size() >= HANDSHAKE_HEADER) {
                val bytes = out.toByteArray()
                require(bytes[0].toInt() == CLIENT_HELLO) { "Not a ClientHello" }
                needed = HANDSHAKE_HEADER + (
                    (bytes[1].toInt() and BYTE) shl 16 or
                        ((bytes[2].toInt() and BYTE) shl 8) or
                        (bytes[3].toInt() and BYTE)
                    )
            }
        }
        return out.toByteArray()
    }

    companion object {
        private const val HANDSHAKE_RECORD = 22
        private const val CLIENT_HELLO = 1
        private const val HANDSHAKE_HEADER = 4
        private const val BYTE = 0xFF
        private const val RANDOM_LENGTH = 32
        private const val EXT_SUPPORTED_GROUPS = 0x000A
        private const val EXT_KEY_SHARE = 0x0033

        fun parseClientHello(message: ByteArray): OfferedGroups {
            val buf = ByteBuffer.wrap(message)
            buf.position(HANDSHAKE_HEADER)
            buf.short // legacy_version
            buf.position(buf.position() + RANDOM_LENGTH)
            skip(buf, buf.get().toInt() and BYTE) // session id
            skip(buf, buf.short.toInt() and 0xFFFF) // cipher suites
            skip(buf, buf.get().toInt() and BYTE) // compression methods
            val extensionsEnd = (buf.short.toInt() and 0xFFFF) + buf.position()
            var supported = emptyList<Int>()
            var keyShares = emptyList<Int>()
            while (buf.position() < extensionsEnd) {
                val type = buf.short.toInt() and 0xFFFF
                val length = buf.short.toInt() and 0xFFFF
                val body = ByteBuffer.wrap(message, buf.position(), length).slice()
                when (type) {
                    EXT_SUPPORTED_GROUPS -> supported = readGroupList(body)
                    EXT_KEY_SHARE -> keyShares = readKeyShares(body)
                }
                skip(buf, length)
            }
            return OfferedGroups(supported, keyShares)
        }

        private fun readGroupList(body: ByteBuffer): List<Int> {
            val count = (body.short.toInt() and 0xFFFF) / 2
            return List(count) { body.short.toInt() and 0xFFFF }
        }

        private fun readKeyShares(body: ByteBuffer): List<Int> {
            val end = (body.short.toInt() and 0xFFFF) + body.position()
            val groups = mutableListOf<Int>()
            while (body.position() < end) {
                groups += body.short.toInt() and 0xFFFF
                skip(body, body.short.toInt() and 0xFFFF)
            }
            return groups
        }

        private fun skip(buf: ByteBuffer, n: Int) {
            buf.position(buf.position() + n)
        }
    }
}
