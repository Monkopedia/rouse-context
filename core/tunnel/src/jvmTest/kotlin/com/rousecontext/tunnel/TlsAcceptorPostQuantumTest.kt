package com.rousecontext.tunnel

import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import org.junit.jupiter.api.Timeout

/**
 * Leg B of #865: the AI client to phone end-to-end TLS that [TlsAcceptor]
 * terminates negotiates X25519MLKEM768.
 *
 * The server runs exactly as production wires it: a [TlsStack] context (here
 * Conscrypt's OpenJDK build, the host stand-in for the bundled Android AAR)
 * with ALPN set through `Conscrypt.setApplicationProtocols`, the hook that works
 * on every Android level. Claude's connector was measured offering
 * `X25519MLKEM768, ..., X25519` with key shares for X25519MLKEM768 and X25519
 * (#865 comment); the client cases bracket that.
 *
 * The negative control shows why the bundle exists: the same client against
 * a platform (SunJSSE) server cannot complete a handshake at all.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TlsAcceptorPostQuantumTest {

    private val identity = EcTestIdentity.create()
    private val stack = TlsStack { Conscrypt.newProvider() }

    private fun conscryptServer(): TlsAcceptor = TlsAcceptor(
        stack.newSslContext().apply { init(identity.keyManagers(), null, null) },
        bundledAlpn = Conscrypt::setApplicationProtocols
    )

    @Test
    fun `a client offering only X25519MLKEM768 handshakes and negotiates it`() = runBlocking {
        val client = handshake(conscryptServer(), clientGroups = arrayOf(MLKEM))

        assertEquals(MLKEM, Conscrypt.getGroupName(client))
        assertEquals(TlsAcceptor.HTTP_1_1, Conscrypt.getApplicationProtocol(client))
    }

    @Test
    fun `a client offering Claude's order negotiates X25519MLKEM768`() = runBlocking {
        val client = handshake(
            conscryptServer(),
            clientGroups = arrayOf(MLKEM, "X25519", "secp256r1", "secp384r1")
        )

        assertEquals(MLKEM, Conscrypt.getGroupName(client))
    }

    @Test
    fun `a classical-only client still connects over X25519`() = runBlocking {
        val client = handshake(conscryptServer(), clientGroups = arrayOf("X25519"))

        assertEquals("X25519", Conscrypt.getGroupName(client))
    }

    @Test
    fun `negative control - a platform JSSE server cannot serve a PQ-only client`(): Unit =
        runBlocking {
            val platformServer = TlsAcceptor(
                SSLContext.getInstance("TLS").apply {
                    init(identity.keyManagers(), null, null)
                }
            )

            val result = runCatching {
                handshake(platformServer, clientGroups = arrayOf(MLKEM))
            }

            assertIs<TunnelError.TlsHandshakeFailed>(result.exceptionOrNull())
        }

    /**
     * Runs [server]'s accept against a Conscrypt client engine restricted to
     * [clientGroups] and returns the client engine once both sides finish.
     */
    private suspend fun handshake(server: TlsAcceptor, clientGroups: Array<String>): SSLEngine =
        kotlinx.coroutines.coroutineScope {
            val toServer = Channel<ByteArray>(Channel.UNLIMITED)
            val toClient = Channel<ByteArray>(Channel.UNLIMITED)
            val serverStream = ChannelMuxStream(1u, readChannel = toServer, writeChannel = toClient)

            // Both sides report through runCatching so a failed handshake
            // surfaces as the server's exception, not as a child failure
            // racing it to cancel the scope.
            val accepted = async(Dispatchers.IO) { runCatching { server.accept(serverStream) } }
            val clientDone = CompletableDeferred<SSLEngine>()
            val clientJob = launch(Dispatchers.IO) {
                clientDone.completeWith(runCatching { runClient(clientGroups, toServer, toClient) })
            }
            try {
                withTimeout(HANDSHAKE_TIMEOUT_MS) { accepted.await() }.getOrThrow()
                withTimeout(HANDSHAKE_TIMEOUT_MS) { clientDone.await() }
            } finally {
                clientJob.cancel()
                toServer.close()
                toClient.close()
                coroutineContext.cancelChildren()
            }
        }

    private suspend fun runClient(
        groups: Array<String>,
        out: Channel<ByteArray>,
        input: Channel<ByteArray>
    ): SSLEngine {
        val context = stack.newSslContext().apply {
            init(null, identity.trustManagers(), null)
        }
        val engine = context.createSSLEngine("device.rousecontext.com", 443)
        engine.useClientMode = true
        val params = engine.sslParameters
        params.namedGroups = groups
        engine.sslParameters = params
        Conscrypt.setApplicationProtocols(engine, arrayOf(TlsAcceptor.HTTP_1_1))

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
     * One unwrap from what is buffered. A chunk can hold several records, so
     * more input is read only when the buffer does not hold a whole record.
     * Returns the result and the (possibly grown) buffer, in write mode.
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
        const val MLKEM = "X25519MLKEM768"
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
    }
}

/**
 * An EC P-256 key and self-signed certificate, the same key type as the
 * device's Keystore key, generated with `keytool` (present in every JDK).
 */
class EcTestIdentity private constructor(
    private val keyStore: KeyStore,
    val certificate: X509Certificate
) {
    val privateKey: java.security.PrivateKey
        get() = keyStore.getKey(ALIAS, PASS) as java.security.PrivateKey

    fun keyManagers(): Array<javax.net.ssl.KeyManager> =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, PASS) }
            .keyManagers

    fun trustManagers(): Array<javax.net.ssl.TrustManager> {
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry(ALIAS, certificate)
        }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trust) }
            .trustManagers
    }

    companion object {
        private const val ALIAS = "device"
        private const val PASS_STR = "test123"
        private val PASS = PASS_STR.toCharArray()

        fun create(): EcTestIdentity {
            val file = File.createTempFile("ec-identity-", ".p12").apply { delete() }
            try {
                val process = ProcessBuilder(
                    // The running JDK's keytool: a stray older one on PATH
                    // may predate the options used here.
                    File(System.getProperty("java.home"), "bin/keytool").path,
                    "-genkeypair",
                    "-alias", ALIAS,
                    "-keyalg", "EC", "-keysize", "256",
                    "-sigalg", "SHA256withECDSA",
                    "-dname", "CN=device.rousecontext.com",
                    "-ext", "san=dns:device.rousecontext.com",
                    "-validity", "30",
                    "-storetype", "PKCS12",
                    "-keystore", file.absolutePath,
                    "-storepass", PASS_STR, "-keypass", PASS_STR
                ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                require(process.waitFor() == 0) { "keytool failed: $output" }
                val keyStore = KeyStore.getInstance("PKCS12").apply {
                    file.inputStream().use { load(it, PASS) }
                }
                return EcTestIdentity(keyStore, keyStore.getCertificate(ALIAS) as X509Certificate)
            } finally {
                file.delete()
            }
        }
    }
}
