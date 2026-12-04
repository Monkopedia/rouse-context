package com.rousecontext.app.cert

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rousecontext.tunnel.TlsStack
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.TrustManagerFactory
import org.conscrypt.Conscrypt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #865 on a real device: the bundled Conscrypt completes TLS handshakes that
 * sign with a non-exportable AndroidKeyStore EC P-256 key, on both legs, and
 * negotiates X25519MLKEM768.
 *
 * The keys mirror [AndroidKeystoreDeviceKeyManager]'s spec (EC P-256,
 * SIGN|VERIFY, digests SHA-256 + NONE) under throwaway aliases, so running
 * this never touches the app's real device key. Conscrypt treats these keys as
 * foreign and upcalls NONEwithECDSA on AndroidKeyStore for each signature; the
 * JVM twin of this test (`KeystoreKeyPostQuantumHandshakeTest`) can only fake
 * that provider.
 *
 * Device-only (`connectedAndroidTest`). Not yet run: written for adolin
 * (Pixel 6 Pro, StrongBox), which covers both the TEE and StrongBox cases.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreConscryptHandshakeTest {

    private val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    private val stack: TlsStack = BundledConscrypt.newStack()

    @After
    fun deleteTestKeys() {
        listOf(DEVICE_ALIAS, PEER_ALIAS).forEach { keyStore.deleteEntry(it) }
    }

    @Test
    fun bundledConscryptLoadsOnThisAbi() {
        assertNull(
            "native library failed to load: ${(stack.status as? TlsStack.Status.Unavailable)?.cause}",
            (stack.status as? TlsStack.Status.Unavailable)?.cause
        )
    }

    @Test
    fun legBServerSignsWithTeeKeystoreKeyOverMlkem() {
        val (key, cert) = keystoreKey(DEVICE_ALIAS, strongBox = false)
        assertServerHandshake(key, cert)
    }

    @Test
    fun legBServerSignsWithStrongBoxKeystoreKeyOverMlkem() {
        // setIsStrongBoxBacked is API 28+; below that the spec would silently
        // produce a TEE key and this would not be a StrongBox test at all.
        assumeTrue(
            "StrongBox needs API 28+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        )
        val identity = try {
            keystoreKey(DEVICE_ALIAS, strongBox = true)
        } catch (_: StrongBoxUnavailableException) {
            null
        }
        assumeTrue("no StrongBox on this device", identity != null)
        assertServerHandshake(identity!!.first, identity.second)
    }

    @Test
    fun legAClientCertSignsWithKeystoreKeyOverMlkem() {
        val (deviceKey, deviceCert) = keystoreKey(DEVICE_ALIAS, strongBox = false)
        val (relayKey, relayCert) = keystoreKey(PEER_ALIAS, strongBox = false)
        val relay = stack.newSslContext().apply {
            init(
                arrayOf(DirectX509KeyManager(relayKey, arrayOf(relayCert))),
                trustManagersFor(deviceCert),
                null
            )
        }.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
        }
        val device = stack.newSslContext().apply {
            init(
                arrayOf(DirectX509KeyManager(deviceKey, arrayOf(deviceCert))),
                trustManagersFor(relayCert),
                null
            )
        }.createSSLEngine("relay.rousecontext.com", 443).apply { useClientMode = true }

        handshake(device, relay)

        assertEquals(MLKEM, Conscrypt.getGroupName(device))
        assertEquals(deviceCert, relay.session.peerCertificates.first())
    }

    private fun assertServerHandshake(key: PrivateKey, cert: X509Certificate) {
        val server = stack.newSslContext().apply {
            init(arrayOf(DirectX509KeyManager(key, arrayOf(cert))), null, null)
        }.createSSLEngine().apply {
            useClientMode = false
            BundledConscrypt.advertiseAlpn(this, arrayOf(HTTP_1_1))
        }
        val client = stack.newSslContext().apply {
            init(null, trustManagersFor(cert), null)
        }.createSSLEngine("device.rousecontext.com", 443).apply {
            useClientMode = true
            Conscrypt.setApplicationProtocols(this, arrayOf(HTTP_1_1))
        }

        handshake(client, server)

        assertEquals(MLKEM, Conscrypt.getGroupName(server))
        assertEquals(HTTP_1_1, Conscrypt.getApplicationProtocol(client))
    }

    private fun keystoreKey(alias: String, strongBox: Boolean): Pair<PrivateKey, X509Certificate> {
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
            .apply {
                // Callers skip the StrongBox case below API 28 (assumeTrue).
                if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setIsStrongBoxBacked(true)
                }
            }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
        val entry = keyStore.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        return entry.privateKey to (entry.certificate as X509Certificate)
    }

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
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEVICE_ALIAS = "rouse_865_test_device_key"
        const val PEER_ALIAS = "rouse_865_test_peer_key"
        const val MLKEM = "X25519MLKEM768"
        const val HTTP_1_1 = "http/1.1"
        const val BUFFER = 64 * 1024
        const val MAX_STEPS = 200
    }
}
