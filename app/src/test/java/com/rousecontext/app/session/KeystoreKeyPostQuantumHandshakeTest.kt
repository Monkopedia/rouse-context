package com.rousecontext.app.session

import com.rousecontext.app.cert.BundledConscrypt
import com.rousecontext.app.cert.CertTestUtil
import com.rousecontext.app.cert.DirectX509KeyManager
import com.rousecontext.bridge.McpSessionFactory
import com.rousecontext.bridge.SessionHandler
import com.rousecontext.tunnel.CertificateStore
import com.rousecontext.tunnel.DeviceKeyManager
import com.rousecontext.tunnel.MuxStream
import com.rousecontext.tunnel.TlsAcceptor
import com.rousecontext.tunnel.TlsStack
import com.rousecontext.tunnel.TlsStackUnavailableException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import java.nio.ByteBuffer
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Provider
import java.security.Security
import java.security.Signature
import java.security.SignatureSpi
import java.security.cert.X509Certificate
import java.security.interfaces.ECKey
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECParameterSpec
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The crux of #865: the device's key is a non-exportable AndroidKeyStore EC
 * P-256 key, and both TLS legs must still sign with it once the bundled
 * Conscrypt runs the handshake.
 *
 * A Keystore key has no encoding (`getEncoded() == null`) and is not a
 * Conscrypt key, so Conscrypt wraps it as a foreign key and, for every
 * handshake signature, upcalls `NONEwithECDSA` on the first non-Conscrypt
 * provider that accepts it (AndroidKeyStore on a phone). This test builds the
 * same shape on the JVM: [OpaqueEcPrivateKey] has no encoding and only
 * [OpaqueKeyProvider] can sign with it. If Conscrypt ever needed the raw key,
 * or skipped the upcall, the handshake would fail or [OpaqueKeyProvider.signatures]
 * would stay at zero.
 *
 * The real AndroidKeyStore version of this test is
 * `app/src/androidTest/.../KeystoreConscryptHandshakeTest` (device-only).
 *
 * Plain JUnit, no Robolectric: the code under test is JCA, and Conscrypt's
 * OpenJDK build stands in for the Android AAR (same API, same BoringSSL).
 */
class KeystoreKeyPostQuantumHandshakeTest {

    private val tlsStack = BundledConscrypt.newStack()
    private val deviceIdentity = CertTestUtil.generateEcIdentity(DEVICE_HOST)
    private val deviceCert = deviceIdentity.second
    private val opaqueKey = OpaqueEcPrivateKey(deviceIdentity.first)

    @Before
    fun installOpaqueKeyProvider() {
        OpaqueKeyProvider.signatures.set(0)
        Security.addProvider(OpaqueKeyProvider)
    }

    @After
    fun removeOpaqueKeyProvider() {
        Security.removeProvider(OpaqueKeyProvider.name)
    }

    @Test
    fun `leg B - server signs with the Keystore-like key and negotiates X25519MLKEM768`() =
        runBlocking {
            val provider = CertStoreTlsCertProvider(
                certStore = certStoreHolding(deviceCert),
                deviceKeyManager = keyManagerHolding(opaqueKey),
                tlsStack = tlsStack
            )
            val serverContext = requireNotNull(provider.serverSslContext())
            // Identity, not just behaviour: once any Robolectric class has run
            // in this JVM, Robolectric's Conscrypt is the default provider and a
            // platform `SSLContext.getInstance("TLS")` would also negotiate
            // MLKEM. Only the provider name tells the bundled stack apart.
            assertEquals(BundledConscrypt.PROVIDER_NAME, serverContext.provider.name)
            val server = serverContext.createSSLEngine().apply {
                useClientMode = false
                BundledConscrypt.advertiseAlpn(this, arrayOf(TlsAcceptor.HTTP_1_1))
            }
            val client = conscryptClient(trusting = deviceCert).apply {
                Conscrypt.setApplicationProtocols(this, arrayOf(TlsAcceptor.HTTP_1_1))
            }

            handshake(client, server)

            assertEquals(MLKEM, Conscrypt.getGroupName(server))
            assertEquals(TlsAcceptor.HTTP_1_1, Conscrypt.getApplicationProtocol(client))
            assertTrue(
                "the server signature must come from the opaque key's provider",
                OpaqueKeyProvider.signatures.get() >= 1
            )
        }

    @Test
    fun `leg A - client cert signs with the Keystore-like key through DirectX509KeyManager`() {
        val (relayKey, relayCert) = CertTestUtil.generateEcIdentity("relay.rousecontext.com")
        val relay = tlsStack.newSslContext().apply {
            init(
                arrayOf(DirectX509KeyManager(relayKey, arrayOf(relayCert))),
                trustManagersFor(deviceCert),
                null
            )
        }.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
        }
        val device = tlsStack.newSslContext().apply {
            init(
                arrayOf(DirectX509KeyManager(opaqueKey, arrayOf(deviceCert))),
                trustManagersFor(relayCert),
                null
            )
        }.createSSLEngine("relay.rousecontext.com", 443).apply { useClientMode = true }

        handshake(device, relay)

        assertEquals(MLKEM, Conscrypt.getGroupName(device))
        assertEquals(deviceCert, relay.session.peerCertificates.first())
        assertTrue(
            "the client CertificateVerify must come from the opaque key's provider",
            OpaqueKeyProvider.signatures.get() >= 1
        )
    }

    @Test
    fun `inbound session is refused before the Keystore is touched when the stack is down`() {
        val deviceKeyManager = mockk<DeviceKeyManager>()
        val provider = CertStoreTlsCertProvider(
            certStore = certStoreHolding(deviceCert),
            deviceKeyManager = deviceKeyManager,
            tlsStack = TlsStack { throw UnsatisfiedLinkError("simulated: no libconscrypt_jni.so") }
        )

        val error = runCatching { runBlocking { provider.serverSslContext() } }.exceptionOrNull()

        assertTrue(
            "expected TlsStackUnavailableException, got $error",
            error is TlsStackUnavailableException
        )
        verify(exactly = 0) { deviceKeyManager.getOrCreateKeyPair() }
    }

    @Test
    fun `inbound mux stream is closed without a session when the stack is down`() = runBlocking {
        val sessions = mockk<McpSessionFactory>()
        val stream = mockk<MuxStream>(relaxed = true)
        val handler = SessionHandler(
            certProvider = CertStoreTlsCertProvider(
                certStore = certStoreHolding(deviceCert),
                deviceKeyManager = keyManagerHolding(opaqueKey),
                tlsStack = TlsStack { throw UnsatisfiedLinkError("simulated") }
            ),
            mcpSessionFactory = sessions,
            tlsAccept = { _, _ -> error("no TLS accept may run without the stack") }
        )

        val error = runCatching { handler.handleStream(stream) }.exceptionOrNull()

        assertTrue(
            "expected TlsStackUnavailableException, got $error",
            error is TlsStackUnavailableException
        )
        coVerify(exactly = 1) { stream.close() }
        coVerify(exactly = 0) { sessions.create() }
    }

    // ------------------------------------------------------------- helpers

    private fun certStoreHolding(cert: X509Certificate): CertificateStore = mockk {
        coEvery { getCertificate() } returns CertTestUtil.derToPem(cert.encoded)
    }

    private fun keyManagerHolding(key: PrivateKey): DeviceKeyManager = object : DeviceKeyManager {
        override fun getOrCreateKeyPair() = KeyPair(deviceCert.publicKey, key)
    }

    /**
     * A client with Conscrypt's default offer (X25519MLKEM768 first). App unit
     * tests compile against android.jar, whose `SSLParameters` has no
     * `namedGroups`; the PQ-only client cases live in `:core:tunnel`'s
     * `TlsAcceptorPostQuantumTest`.
     */
    private fun conscryptClient(trusting: X509Certificate): SSLEngine =
        tlsStack.newSslContext().apply { init(null, trustManagersFor(trusting), null) }
            .createSSLEngine(DEVICE_HOST, 443)
            .apply { useClientMode = true }

    private fun trustManagersFor(cert: X509Certificate) =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("peer", cert)
                }
            )
        }.trustManagers

    /** Drives two engines against each other in memory until both finish. */
    private fun handshake(client: SSLEngine, server: SSLEngine) {
        val clientToServer = ByteBuffer.allocate(BUFFER)
        val serverToClient = ByteBuffer.allocate(BUFFER)
        val sink = ByteBuffer.allocate(BUFFER)
        client.beginHandshake()
        server.beginHandshake()
        repeat(MAX_STEPS) {
            if (done(client) && done(server)) return
            step(client, outbound = clientToServer, inbound = serverToClient, sink)
            step(server, outbound = serverToClient, inbound = clientToServer, sink)
        }
        error(
            "handshake did not finish: client=${client.handshakeStatus} server=${server.handshakeStatus}"
        )
    }

    private fun done(engine: SSLEngine) = engine.handshakeStatus == HandshakeStatus.NOT_HANDSHAKING

    private fun step(
        engine: SSLEngine,
        outbound: ByteBuffer,
        inbound: ByteBuffer,
        sink: ByteBuffer
    ) {
        when (engine.handshakeStatus) {
            HandshakeStatus.NEED_WRAP -> engine.wrap(ByteBuffer.allocate(0), outbound)
            HandshakeStatus.NEED_UNWRAP -> {
                inbound.flip()
                sink.clear()
                engine.unwrap(inbound, sink)
                inbound.compact()
            }
            HandshakeStatus.NEED_TASK -> generateSequence {
                engine.delegatedTask
            }.forEach { it.run() }
            else -> Unit
        }
    }

    private companion object {
        const val MLKEM = "X25519MLKEM768"
        const val DEVICE_HOST = "device.rousecontext.com"
        const val BUFFER = 64 * 1024
        const val MAX_STEPS = 200
    }
}

/**
 * Shaped like an AndroidKeyStore EC private key: an [ECKey] with parameters
 * but no exportable material, which only [OpaqueKeyProvider] can sign with.
 */
internal class OpaqueEcPrivateKey(val backing: ECPrivateKey) :
    PrivateKey,
    ECKey {
    override fun getAlgorithm() = "EC"
    override fun getFormat(): String? = null
    override fun getEncoded(): ByteArray? = null
    override fun getParams(): ECParameterSpec = backing.params
}

/**
 * Stands in for the AndroidKeyStore provider: signs only [OpaqueEcPrivateKey]s.
 * `internal`, not `private`: the JCA instantiates [OpaqueKeySignature] by
 * reflection, which needs a public class in bytecode.
 */
internal object OpaqueKeyProvider : Provider("RouseTestOpaqueKeystore", 1.0, "test-only") {
    val signatures = AtomicInteger()

    init {
        put("Signature.NONEwithECDSA", OpaqueKeySignature::class.java.name)
    }

    class OpaqueKeySignature : SignatureSpi() {
        private lateinit var delegate: Signature

        override fun engineInitSign(privateKey: PrivateKey?) {
            val key = privateKey as? OpaqueEcPrivateKey
                ?: throw InvalidKeyException("only opaque test keys")
            delegate = Signature.getInstance("NONEwithECDSA", "SunEC").apply {
                initSign(key.backing)
            }
        }

        override fun engineInitVerify(publicKey: java.security.PublicKey?) =
            throw InvalidKeyException("sign-only")

        override fun engineUpdate(b: Byte) = delegate.update(b)

        override fun engineUpdate(b: ByteArray, off: Int, len: Int) = delegate.update(b, off, len)

        override fun engineSign(): ByteArray {
            signatures.incrementAndGet()
            return delegate.sign()
        }

        override fun engineVerify(sigBytes: ByteArray?) = throw UnsupportedOperationException()

        @Deprecated("SignatureSpi legacy API")
        override fun engineSetParameter(param: String?, value: Any?) = Unit

        @Deprecated("SignatureSpi legacy API")
        override fun engineGetParameter(param: String?): Any? = null
    }
}
