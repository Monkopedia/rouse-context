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
    fun `the bundled provider hook advertises on API 24 without touching SSLParameters`() =
        runBlocking {
            // #865: production passes Conscrypt.setApplicationProtocols, which
            // works on every level -- the version branch must not be taken.
            val engine = AlpnRecordingEngine(apiLevelOfParameters = 24)
            var hookedEngine: SSLEngine? = null
            var hookedProtocols: Array<String>? = null

            val session = TlsAcceptor(
                ScriptedSslContext(engine),
                sdkInt = 24,
                bundledAlpn = { e, p ->
                    hookedEngine = e
                    hookedProtocols = p
                }
            ).accept(SilentStream())

            assertNotNull(session)
            assertEquals(engine, hookedEngine)
            assertContentEquals(arrayOf("http/1.1"), hookedProtocols)
            assertNull(engine.advertised, "SSLParameters must not be touched below API 29")
        }

    @Test
    fun `the bundled provider hook wins on every level`() {
        listOf(24, 28, 29, null).forEach { level ->
            val engine = AlpnRecordingEngine(apiLevelOfParameters = level)
            var calls = 0

            val outcome = ServerAlpn.advertise(engine, arrayOf("http/1.1"), sdkInt = level) {
                    _,
                    _
                ->
                calls++
            }

            assertEquals(ServerAlpn.Outcome.BUNDLED_PROVIDER, outcome, "level $level")
            assertEquals(1, calls, "level $level")
            assertNull(engine.advertised, "level $level")
        }
    }

    @Test
    fun `without a hook below API 29 ALPN is left unadvertised`() {
        listOf(24, 25, 26, 28).forEach { level ->
            val engine = AlpnRecordingEngine(apiLevelOfParameters = level)

            val outcome = ServerAlpn.advertise(engine, arrayOf("http/1.1"), sdkInt = level)

            assertEquals(ServerAlpn.Outcome.NOT_ADVERTISED, outcome, "level $level")
            assertNull(engine.advertised)
        }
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
