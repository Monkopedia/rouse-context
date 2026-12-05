package com.rousecontext.tunnel

import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import org.junit.jupiter.api.Timeout

/**
 * #812: [TlsAcceptor] must report the SNI the client put in its ClientHello,
 * read from the handshake itself, so routing can use it instead of the
 * client-chosen HTTP `Host` header.
 *
 * Real handshakes on the JVM, against both the bundled provider (Conscrypt's
 * OpenJDK build, the host stand-in for the Android AAR production uses) and
 * the platform provider. Robolectric's Conscrypt strips SNI (#262), so this
 * deliberately stays a plain JVM test.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TlsAcceptorSniTest {

    private val identity = EcTestIdentity.create()
    private val stack = TlsStack { Conscrypt.newProvider() }

    private fun conscryptServer(): TlsAcceptor = TlsAcceptor(
        stack.newSslContext().apply { init(identity.keyManagers(), null, null) },
        bundledAlpn = Conscrypt::setApplicationProtocols
    )

    private fun platformServer(): TlsAcceptor = TlsAcceptor(
        SSLContext.getInstance("TLS").apply { init(identity.keyManagers(), null, null) }
    )

    private fun platformClientContext(): SSLContext =
        SSLContext.getInstance("TLS").apply { init(null, identity.trustManagers(), null) }

    private fun conscryptClientContext(): SSLContext =
        stack.newSslContext().apply { init(null, identity.trustManagers(), null) }

    @Test
    fun `bundled provider reports the SNI the client sent`() = runBlocking {
        val session = handshake(conscryptServer(), conscryptClientContext(), sni = SNI_A)

        assertEquals(SNI_A, session.sniHostName)
    }

    @Test
    fun `bundled provider reports the SNI a platform client sent`() = runBlocking {
        val session = handshake(conscryptServer(), platformClientContext(), sni = SNI_B)

        assertEquals(SNI_B, session.sniHostName)
    }

    @Test
    fun `platform provider reports the SNI the client sent`() = runBlocking {
        val session = handshake(platformServer(), platformClientContext(), sni = SNI_A)

        assertEquals(SNI_A, session.sniHostName)
    }

    @Test
    fun `bundled provider reports null when the client sent no SNI`() = runBlocking {
        val session = handshake(conscryptServer(), conscryptClientContext(), sni = null)

        assertNull(session.sniHostName)
    }

    @Test
    fun `platform provider reports null when the client sent no SNI`() = runBlocking {
        val session = handshake(platformServer(), platformClientContext(), sni = null)

        assertNull(session.sniHostName)
    }

    /**
     * Runs [server]'s accept against a client engine from [clientContext]
     * that sends [sni] (or no SNI at all when null) and returns the server's
     * session once both sides have finished the handshake.
     */
    private suspend fun handshake(
        server: TlsAcceptor,
        clientContext: SSLContext,
        sni: String?
    ): TlsAcceptor.TlsSession = coroutineScope {
        val toServer = Channel<ByteArray>(Channel.UNLIMITED)
        val toClient = Channel<ByteArray>(Channel.UNLIMITED)
        val serverStream = ChannelMuxStream(1u, readChannel = toServer, writeChannel = toClient)

        val accepted = async(Dispatchers.IO) { runCatching { server.accept(serverStream) } }
        val clientDone = CompletableDeferred<SSLEngine>()
        val clientJob = launch(Dispatchers.IO) {
            clientDone.completeWith(
                runCatching {
                    runClient(clientContext, sni, toServer, toClient)
                }
            )
        }
        try {
            val session = withTimeout(HANDSHAKE_TIMEOUT_MS) { accepted.await() }.getOrThrow()
            withTimeout(HANDSHAKE_TIMEOUT_MS) { clientDone.await() }
            session
        } finally {
            clientJob.cancel()
            toServer.close()
            toClient.close()
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun runClient(
        context: SSLContext,
        sni: String?,
        out: Channel<ByteArray>,
        input: Channel<ByteArray>
    ): SSLEngine {
        // No peer host: neither provider may infer an SNI from it, so the
        // only SNI on the wire is the one set explicitly below.
        val engine = context.createSSLEngine()
        engine.useClientMode = true
        val params = engine.sslParameters
        params.serverNames = if (sni != null) listOf(SNIHostName(sni)) else emptyList()
        engine.sslParameters = params

        var netIn = ByteBuffer.allocate(engine.session.packetBufferSize)
        val netOut = ByteBuffer.allocate(engine.session.packetBufferSize)
        val app = ByteBuffer.allocate(engine.session.applicationBufferSize)
        engine.beginHandshake()
        var status = engine.handshakeStatus
        while (status != HandshakeStatus.FINISHED && status != HandshakeStatus.NOT_HANDSHAKING) {
            status = when (status) {
                HandshakeStatus.NEED_WRAP -> {
                    netOut.clear()
                    val result = engine.wrap(ByteBuffer.allocate(0), netOut)
                    netOut.flip()
                    if (netOut.hasRemaining()) {
                        out.send(ByteArray(netOut.remaining()).also { netOut.get(it) })
                    }
                    result.handshakeStatus
                }
                HandshakeStatus.NEED_UNWRAP -> {
                    val (result, grown) = unwrapOnce(engine, netIn, app, input)
                    netIn = grown
                    result.handshakeStatus
                }
                HandshakeStatus.NEED_TASK -> {
                    generateSequence { engine.delegatedTask }.forEach { it.run() }
                    engine.handshakeStatus
                }
                else -> error("unexpected handshake status $status")
            }
        }
        return engine
    }

    /**
     * One unwrap from what is buffered, reading more input only when the
     * buffer does not hold a whole record. Returns the result and the
     * (possibly grown) buffer, in write mode.
     */
    private suspend fun unwrapOnce(
        engine: SSLEngine,
        buffered: ByteBuffer,
        app: ByteBuffer,
        input: Channel<ByteArray>
    ): Pair<SSLEngineResult, ByteBuffer> {
        var netIn = buffered
        netIn.flip()
        val result = engine.unwrap(netIn, app)
        netIn.compact()
        if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
            val chunk = input.receive()
            if (netIn.remaining() < chunk.size) {
                netIn = ByteBuffer.allocate(netIn.position() + chunk.size).put(netIn.flip())
            }
            netIn.put(chunk)
        }
        return result to netIn
    }

    private companion object {
        const val SNI_A = "brave-health.abc123.rousecontext.com"
        const val SNI_B = "quiet-notifications.abc123.rousecontext.com"
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
    }
}
