package com.rousecontext.tunnel.integration

import com.rousecontext.bridge.McpSessionFactory
import com.rousecontext.bridge.McpSessionHandle
import com.rousecontext.bridge.SessionHandler
import com.rousecontext.bridge.TlsCertProvider
import com.rousecontext.mcp.core.DeviceCodeManager
import com.rousecontext.mcp.core.InMemoryProviderRegistry
import com.rousecontext.mcp.core.InMemoryTokenStore
import com.rousecontext.mcp.core.LogLevel
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.mcp.core.SniPolicy
import com.rousecontext.mcp.core.configureMcpRouting
import com.rousecontext.mcp.core.generateInternalToken
import com.rousecontext.tunnel.TunnelClientImpl
import com.rousecontext.tunnel.TunnelState
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import java.io.File
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * #812 through the real relay: the AI client's TLS SNI, which the relay has
 * already checked against the device's valid secrets, decides which
 * integration a request reaches on the device. The `Host` header no longer
 * does.
 *
 * Data path: AI client (JDK TLS, real SNI) -> relay (SNI passthrough) ->
 * mux WebSocket -> [TunnelClientImpl] -> [SessionHandler] (TLS accept, SNI
 * capture, header injection) -> Ktor routing with an [SniPolicy].
 *
 * Skipped if the relay binary has not been built
 * (`cd relay && cargo build --features test-mode`).
 */
@Tag("integration")
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SniRoutingEndToEndTest {

    private lateinit var tempDir: File
    private lateinit var ca: TestCertificateAuthority
    private lateinit var relayManager: TestRelayManager
    private var relayPort: Int = 0

    private val logs = mutableListOf<Pair<LogLevel, String>>()

    @BeforeEach
    fun setUp() {
        val relayBinary = findRelayBinary()
        assumeTrue(
            relayBinary.exists() && relayBinary.canExecute(),
            "Relay binary not found. Build with: cd relay && cargo build --features test-mode"
        )
        tempDir = File.createTempFile("e2e-sni-", "").apply {
            delete()
            mkdirs()
        }
        ca = TestCertificateAuthority(tempDir, RELAY_HOSTNAME, DEVICE_SUBDOMAIN)
        ca.generate()
        relayManager = TestRelayManager(tempDir, RELAY_HOSTNAME, enableTestMode = true)
        relayPort = findFreePort()
        relayManager.start(relayPort)
        // The relay accepts all three labels. ROGUE_LABEL stands for a label
        // the relay still accepts but the phone does not hold -- the #810
        // window, or a rotation the phone has already applied -- so only
        // the phone's own check can turn it away.
        relayManager.seedValidSecrets(
            DEVICE_SUBDOMAIN,
            listOf(ALPHA_LABEL, BETA_LABEL, ROGUE_LABEL)
        )
    }

    @AfterEach
    fun tearDown() {
        if (::relayManager.isInitialized) relayManager.stop()
        if (::tempDir.isInitialized && tempDir.exists()) tempDir.deleteRecursively()
    }

    @Test
    fun `matching SNI and Host reach the SNI's integration`() = withDevice {
        val response = request(sni = ALPHA_HOST, host = ALPHA_HOST)

        assertEquals(200, response.statusCode, response.body)
        assertTrue(response.body.contains("https://$ALPHA_HOST/mcp"), response.body)
    }

    @Test
    fun `Host for B over A's SNI is 421 and B's endpoints stay unreachable`() = withDevice {
        val discovery = request(sni = ALPHA_HOST, host = BETA_HOST)
        val deviceAuthorize = request(
            sni = ALPHA_HOST,
            host = BETA_HOST,
            method = "POST",
            path = "/device/authorize"
        )

        assertEquals(421, discovery.statusCode, discovery.body)
        assertEquals(421, deviceAuthorize.statusCode, deviceAuthorize.body)
        val warnings = synchronized(logs) { logs.filter { it.first == LogLevel.WARN } }
        assertTrue(warnings.isNotEmpty(), "mismatch must be logged: $logs")
        for ((_, message) in warnings) {
            assertTrue(message.contains(ALPHA) && message.contains(BETA), message)
            assertFalse(message.contains(ALPHA_LABEL) || message.contains(BETA_LABEL), message)
        }
    }

    @Test
    fun `a spoofed internal SNI header is ignored`() = withDevice {
        val response = request(
            sni = ALPHA_HOST,
            host = BETA_HOST,
            extraHeaders = listOf("X-Internal-Sni: $BETA_HOST")
        )

        assertEquals(421, response.statusCode, response.body)
    }

    @Test
    fun `an SNI secret the phone does not hold is rejected`() = withDevice {
        val response = request(sni = ROGUE_HOST, host = ROGUE_HOST)

        assertEquals(421, response.statusCode, response.body)
    }

    /**
     * Brings up the device side -- tunnel plus the production bridge over an
     * SNI-enforcing routing layer -- runs [block], and tears it all down.
     */
    private fun withDevice(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val tunnel = TunnelClientImpl(
            scope = integrationScope(Dispatchers.IO),
            webSocketFactory = MtlsWebSocketFactory(
                TestSslContexts.buildMtls(ca.deviceKeyStore, ca.caCert)
            )
        )
        tunnel.connect("wss://$RELAY_HOSTNAME:$relayPort/ws")
        assertEquals(TunnelState.CONNECTED, tunnel.state.value)
        assertTrue(
            relayManager.waitForSessionRegistered(DEVICE_SUBDOMAIN, REGISTRATION_TIMEOUT_MS),
            "relay did not register the mux session"
        )
        val handler = SessionHandler(
            certProvider = object : TlsCertProvider {
                private val context = TestSslContexts.buildDeviceServer(ca.deviceKeyStore)
                override suspend fun serverSslContext(): SSLContext = context
            },
            mcpSessionFactory = SniEnforcingFactory()
        )
        try {
            launch {
                tunnel.incomingSessions.collect { stream ->
                    launch(Dispatchers.IO) { handler.handleStream(stream) }
                }
            }
            block()
        } finally {
            tunnel.disconnect()
            coroutineContext.cancelChildren()
        }
    }

    private inner class SniEnforcingFactory : McpSessionFactory {
        override suspend fun create(): McpSessionHandle {
            val registry = InMemoryProviderRegistry()
            for (id in listOf(ALPHA, BETA)) {
                registry.register(id, StubProvider(id))
                registry.setEnabled(id, true)
            }
            val tokenStore = InMemoryTokenStore()
            val token = generateInternalToken()
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                configureMcpRouting(
                    registry = registry,
                    tokenStore = tokenStore,
                    deviceCodeManager = DeviceCodeManager(tokenStore = tokenStore),
                    hostname = "localhost",
                    integration = ALPHA,
                    internalToken = token,
                    serverVersion = "0.0.0-test",
                    sniPolicy = SniPolicy { integration -> PHONE_SECRETS[integration] },
                    log = { level, msg -> synchronized(logs) { logs.add(level to msg) } }
                )
            }
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().first().port
            return McpSessionHandle(port = port, internalToken = token, stop = { server.stop() })
        }
    }

    private class StubProvider(override val id: String) : McpServerProvider {
        override val displayName = id
        override fun register(server: Server) = Unit
    }

    /** One request on a fresh AI-client TLS connection opened with [sni]. */
    private suspend fun request(
        sni: String,
        host: String,
        method: String = "GET",
        path: String = "/.well-known/oauth-protected-resource/mcp",
        extraHeaders: List<String> = emptyList()
    ): IntegrationHttpSupport.HttpResponse = withTimeout(REQUEST_TIMEOUT_MS) {
        withContext(Dispatchers.IO) {
            connectAiClient(sni).use { socket ->
                val head = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: $host\r\n")
                    for (h in extraHeaders) append("$h\r\n")
                    if (method == "POST") append("Content-Length: 0\r\n")
                    append("\r\n")
                }
                IntegrationHttpSupport.exchange(socket.inputStream, socket.outputStream, head, null)
            }
        }
    }

    private fun connectAiClient(sni: String): SSLSocket {
        val factory = TestSslContexts.buildAiClientSocketFactory(ca.caCert, ca.deviceCert)
        val socket = factory.createSocket("127.0.0.1", relayPort) as SSLSocket
        IntegrationHttpSupport.applyReadTimeout(socket)
        val params = socket.sslParameters
        params.serverNames = listOf(SNIHostName(sni))
        socket.sslParameters = params
        socket.startHandshake()
        return socket
    }

    private companion object {
        const val RELAY_HOSTNAME = "localhost"
        const val DEVICE_SUBDOMAIN = "test-device"
        const val ALPHA = "test"
        const val BETA = "notes"
        const val ALPHA_LABEL = "exact-$ALPHA"
        const val BETA_LABEL = "other-$BETA"
        const val ROGUE_LABEL = "rogue-$ALPHA"
        const val ALPHA_HOST = "$ALPHA_LABEL.$DEVICE_SUBDOMAIN.$RELAY_HOSTNAME"
        const val BETA_HOST = "$BETA_LABEL.$DEVICE_SUBDOMAIN.$RELAY_HOSTNAME"
        const val ROGUE_HOST = "$ROGUE_LABEL.$DEVICE_SUBDOMAIN.$RELAY_HOSTNAME"
        val PHONE_SECRETS = mapOf(ALPHA to ALPHA_LABEL, BETA to BETA_LABEL)
        const val REGISTRATION_TIMEOUT_MS = 10_000L
        const val REQUEST_TIMEOUT_MS = 30_000L
    }
}
