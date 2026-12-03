package com.rousecontext.tunnel

import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking

/**
 * ALPN across the Android API range (#864).
 *
 * `SSLParameters.setApplicationProtocols` exists on Android only from API 29,
 * while minSdk is 24. On the JVM the method always exists, so these tests
 * simulate an older platform with an [SSLParameters] whose setter throws the
 * same [NoSuchMethodError] ART raises when the method is missing, and drive
 * [TlsAcceptor] through its injected `sdkInt`.
 */
class TlsAcceptorAlpnTest {

    @Test
    fun `accept on API 28 creates the engine without calling the API 29 setter`() = runBlocking {
        val engine = AlpnRecordingEngine(apiLevelOfParameters = 28)

        val session = TlsAcceptor(ScriptedSslContext(engine), sdkInt = 28).accept(SilentStream())

        assertNotNull(session)
        assertNull(engine.advertised, "API 28 must not reach SSLParameters.setApplicationProtocols")
    }

    @Test
    fun `accept on API 24 creates the engine without calling the API 29 setter`() = runBlocking {
        val engine = AlpnRecordingEngine(apiLevelOfParameters = 24)

        val session = TlsAcceptor(ScriptedSslContext(engine), sdkInt = 24).accept(SilentStream())

        assertNotNull(session)
        assertNull(engine.advertised)
    }

    @Test
    fun `accept on API 29 advertises http-1_1 through SSLParameters`() = runBlocking {
        val engine = AlpnRecordingEngine(apiLevelOfParameters = 29)

        TlsAcceptor(ScriptedSslContext(engine), sdkInt = 29).accept(SilentStream())

        assertContentEquals(arrayOf("http/1.1"), engine.advertised)
    }

    @Test
    fun `accept off Android advertises http-1_1 through SSLParameters`() = runBlocking {
        val engine = AlpnRecordingEngine(apiLevelOfParameters = null)

        TlsAcceptor(ScriptedSslContext(engine), sdkInt = null).accept(SilentStream())

        assertContentEquals(arrayOf("http/1.1"), engine.advertised)
    }

    @Test
    fun `below API 29 the platform Conscrypt hook gets the engine and http-1_1`() {
        val engine = AlpnRecordingEngine(apiLevelOfParameters = 28)
        var hookedEngine: SSLEngine? = null
        var hookedProtocols: Array<String>? = null

        val outcome = ServerAlpn.advertise(engine, arrayOf("http/1.1"), sdkInt = 28) { e, p ->
            hookedEngine = e
            hookedProtocols = p
            true
        }

        assertEquals(ServerAlpn.Outcome.PLATFORM_CONSCRYPT, outcome)
        assertEquals(engine, hookedEngine)
        assertContentEquals(arrayOf("http/1.1"), hookedProtocols)
        assertNull(engine.advertised)
    }

    @Test
    fun `below API 29 a failed platform Conscrypt hook leaves ALPN unadvertised`() {
        val engine = AlpnRecordingEngine(apiLevelOfParameters = 26)

        val outcome = ServerAlpn.advertise(engine, arrayOf("http/1.1"), sdkInt = 26) { _, _ ->
            false
        }

        assertEquals(ServerAlpn.Outcome.NOT_ADVERTISED, outcome)
        assertNull(engine.advertised)
    }

    @Test
    fun `the real platform Conscrypt lookup fails gracefully where the class is absent`() {
        // On the JVM there is no com.android.org.conscrypt -- the same shape as
        // API 24-25, where the platform has no static ALPN entry point at all.
        val engine = AlpnRecordingEngine(apiLevelOfParameters = 25)

        val outcome = ServerAlpn.advertise(engine, arrayOf("http/1.1"), sdkInt = 25)

        assertEquals(ServerAlpn.Outcome.NOT_ADVERTISED, outcome)
        assertNull(engine.advertised)
    }

    @Test
    fun `the default sdkInt is null off Android`() {
        assertNull(AndroidSdk.current)
    }

    // ------------------------------------------------------------- fakes

    /**
     * [SSLParameters] as an API [apiLevel] platform presents it: below 29 the
     * ALPN setter does not exist, which ART reports as [NoSuchMethodError].
     */
    private class PlatformSslParameters(
        private val apiLevel: Int?,
        private val onSet: (Array<String>) -> Unit
    ) : SSLParameters() {
        override fun setApplicationProtocols(protocols: Array<String>) {
            if (apiLevel != null && apiLevel < ServerAlpn.FIRST_SDK_WITH_SSL_PARAMETERS_ALPN) {
                throw NoSuchMethodError(
                    "No virtual method setApplicationProtocols([Ljava/lang/String;)V " +
                        "in class Ljavax/net/ssl/SSLParameters; (simulated API $apiLevel)"
                )
            }
            onSet(protocols.copyOf())
            super.setApplicationProtocols(protocols)
        }
    }

    /**
     * Handshake-less engine (`NOT_HANDSHAKING`, so `accept` skips the pump)
     * that records what ALPN list, if any, reached its parameters.
     */
    private class AlpnRecordingEngine(
        private val apiLevelOfParameters: Int?,
        session: SSLSession = nullSession()
    ) : ScriptedSslEngine(session) {

        var advertised: Array<String>? = null
            private set

        override fun getHandshakeStatus(): HandshakeStatus = HandshakeStatus.NOT_HANDSHAKING

        override fun getSSLParameters(): SSLParameters =
            PlatformSslParameters(apiLevelOfParameters) { advertised = it }

        override fun scriptedUnwrap(src: ByteBuffer, dst: ByteBuffer): SSLEngineResult =
            error("ALPN script: the read path is not exercised here")
    }

    private class SilentStream : MuxStream {
        override val id: UInt get() = 1u
        override val incoming: Flow<ByteArray> get() = emptyFlow()
        override val isClosed: Boolean get() = false
        override suspend fun send(data: ByteArray) = Unit
        override suspend fun close() = Unit
        override suspend fun read(): ByteArray = awaitCancellation()
    }
}
