package com.rousecontext.tunnel

import com.rousecontext.testfixtures.tls.ClientHelloCapture
import com.rousecontext.testfixtures.tls.OfferedGroups
import com.rousecontext.testfixtures.tls.TlsGroups
import io.ktor.client.request.get
import java.util.concurrent.TimeUnit
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.conscrypt.Conscrypt
import org.junit.jupiter.api.Timeout

/**
 * Leg A of #865: the phone-to-relay client TLS offers X25519MLKEM768 first.
 *
 * Both relay paths -- REST ([createMtlsRelayHttpClient]) and the mux WebSocket
 * (OkHttp built with [tlsFrom], as `MtlsWebSocketFactory` does) -- are pointed
 * at a listener that records the ClientHello. The [TlsStack] here loads
 * Conscrypt's OpenJDK build, the host-side stand-in for the Android AAR the
 * app bundles; both run the same BoringSSL defaults.
 *
 * Fail-closed half: with the stack unavailable, neither path reaches the
 * network at all.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RelayTlsPostQuantumTest {

    private val conscryptStack = TlsStack { Conscrypt.newProvider() }
    private val brokenStack = TlsStack {
        throw UnsatisfiedLinkError("simulated: libconscrypt_jni.so not found")
    }

    @Test
    fun `REST client offers X25519MLKEM768 first with a key share for it`() = runBlocking {
        ClientHelloCapture().use { capture ->
            val offered = async(Dispatchers.IO) { capture.captureOne() }
            val client = createMtlsRelayHttpClient(
                certSource = { null },
                tlsStack = conscryptStack,
                trustManagers = systemTrustManagers()
            )
            val call = async(Dispatchers.IO) { runCatching { client.get(url(capture)) } }

            val groups = withTimeout(TIMEOUT_MS) { offered.await() }
            call.await()
            client.close()

            assertPostQuantumFirst(groups)
        }
    }

    @Test
    fun `WebSocket client offers X25519MLKEM768 first with a key share for it`() = runBlocking {
        ClientHelloCapture().use { capture ->
            val offered = async(Dispatchers.IO) { capture.captureOne() }
            val client = OkHttpClient.Builder()
                .tlsFrom(conscryptStack, keyManagers = null, systemTrustManagers())
                .build()
            client.newWebSocket(
                Request.Builder().url("wss://127.0.0.1:${capture.port}/ws").build(),
                object : WebSocketListener() {}
            )

            val groups = withTimeout(TIMEOUT_MS) { offered.await() }
            client.dispatcher.executorService.shutdownNow()

            assertPostQuantumFirst(groups)
        }
    }

    @Test
    fun `REST client with the stack unavailable fails closed without connecting`() = runBlocking {
        ClientHelloCapture().use { capture ->
            val client = createMtlsRelayHttpClient(
                certSource = { null },
                tlsStack = brokenStack,
                trustManagers = systemTrustManagers()
            )

            val result = runCatching { client.get(url(capture)) }
            client.close()

            assertIs<TlsStackUnavailableException>(result.exceptionOrNull())
            assertFalse(capture.sawConnectionWithin(NO_CONNECTION_WINDOW_MS))
        }
    }

    @Test
    fun `WebSocket client with the stack unavailable fails closed without connecting`() =
        runBlocking {
            ClientHelloCapture().use { capture ->
                val failure = CompletableDeferred<Throwable>()
                val client = OkHttpClient.Builder()
                    .tlsFrom(brokenStack, keyManagers = null, systemTrustManagers())
                    .build()
                client.newWebSocket(
                    Request.Builder().url("wss://127.0.0.1:${capture.port}/ws").build(),
                    object : WebSocketListener() {
                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?
                        ) {
                            failure.complete(t)
                        }
                    }
                )

                val error = withTimeout(TIMEOUT_MS) { failure.await() }
                client.dispatcher.executorService.shutdownNow()

                assertIs<TlsStackUnavailableException>(error)
                assertFalse(capture.sawConnectionWithin(NO_CONNECTION_WINDOW_MS))
                coroutineContext.cancelChildren()
            }
        }

    private fun assertPostQuantumFirst(groups: OfferedGroups) {
        assertEquals(
            TlsGroups.X25519_MLKEM768,
            groups.supportedGroups.first(),
            "supported_groups must lead with X25519MLKEM768, got ${hex(groups.supportedGroups)}"
        )
        assertEquals(
            TlsGroups.X25519_MLKEM768,
            groups.keyShareGroups.first(),
            "key_share must lead with X25519MLKEM768, got ${hex(groups.keyShareGroups)}"
        )
        // Classical X25519 stays on offer, so a relay or peer without PQ
        // support still completes the handshake.
        assertTrue(TlsGroups.X25519 in groups.supportedGroups)
    }

    private fun url(capture: ClientHelloCapture) = "https://127.0.0.1:${capture.port}/"

    private fun hex(groups: List<Int>) = groups.joinToString { "0x%04x".format(it) }

    private fun systemTrustManagers(): Array<X509TrustManager> =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as java.security.KeyStore?) }
            .trustManagers
            .filterIsInstance<X509TrustManager>()
            .toTypedArray()

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val NO_CONNECTION_WINDOW_MS = 500
    }
}
