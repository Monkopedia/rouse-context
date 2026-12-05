package com.rousecontext.mcp.core

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #812: with an [SniPolicy] installed, the integration a request reaches is
 * the one named by the connection's TLS SNI (which the bridge injects as
 * [INTERNAL_SNI_HEADER]), never the client-chosen `Host` header.
 *
 * These drive the routing layer directly with the header the bridge would
 * inject; the bridge's own injection and stripping, and the real TLS SNI,
 * are covered by `SessionHandlerSniTest` in `:core:bridge`.
 */
class SniRoutingTest {

    private fun stubProvider(id: String): McpServerProvider = object : McpServerProvider {
        override val id = id
        override val displayName = id
        override fun register(server: Server) = Unit
    }

    private val logs = mutableListOf<Pair<LogLevel, String>>()
    private val deviceCodeRequests = mutableListOf<String>()

    private fun ApplicationTestBuilder.installRouting() {
        val registry = InMemoryProviderRegistry()
        for (id in listOf(HEALTH, NOTIFICATIONS)) {
            registry.register(id, stubProvider(id))
            registry.setEnabled(id, true)
        }
        val tokenStore = InMemoryTokenStore()
        val deviceCodeManager = DeviceCodeManager(tokenStore = tokenStore)
        deviceCodeManager.onNewRequest = { _, integration -> deviceCodeRequests.add(integration) }
        application {
            configureMcpRouting(
                registry = registry,
                tokenStore = tokenStore,
                deviceCodeManager = deviceCodeManager,
                hostname = "localhost",
                integration = HEALTH,
                serverVersion = TEST_SERVER_VERSION,
                sniPolicy = SniPolicy { integration -> SECRETS[integration] },
                log = { level, msg -> synchronized(logs) { logs.add(level to msg) } }
            )
        }
    }

    private suspend fun ApplicationTestBuilder.protectedResource(
        sni: String?,
        host: String?,
        vararg extraSni: String
    ): HttpResponse = client.get("/.well-known/oauth-protected-resource/mcp") {
        if (host != null) header("Host", host)
        if (sni != null) header(INTERNAL_SNI_HEADER, sni)
        for (extra in extraSni) header(INTERNAL_SNI_HEADER, extra)
    }

    @Test
    fun `matching SNI and Host reaches the SNI's integration`() = testApplication {
        installRouting()

        val response = protectedResource(sni = HEALTH_HOST, host = HEALTH_HOST)

        assertEquals(HttpStatusCode.OK, response.status)
        val resource = Json.parseToJsonElement(response.bodyAsText())
            .jsonObject["resource"]?.jsonPrimitive?.content
        assertEquals("https://$HEALTH_HOST/mcp", resource)
    }

    @Test
    fun `Host naming another integration over this SNI is 421`() = testApplication {
        installRouting()

        val response = protectedResource(sni = HEALTH_HOST, host = NOTIFICATIONS_HOST)

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `B's OAuth endpoints are unreachable over A's SNI`() = testApplication {
        installRouting()

        val authorize = client.post("/device/authorize") {
            header("Host", NOTIFICATIONS_HOST)
            header(INTERNAL_SNI_HEADER, HEALTH_HOST)
        }
        val metadata = client.get("/.well-known/oauth-authorization-server") {
            header("Host", NOTIFICATIONS_HOST)
            header(INTERNAL_SNI_HEADER, HEALTH_HOST)
        }

        assertEquals(MISDIRECTED_REQUEST, authorize.status)
        assertEquals(MISDIRECTED_REQUEST, metadata.status)
        assertTrue(
            "no device-code request may be raised for another integration: $deviceCodeRequests",
            deviceCodeRequests.isEmpty()
        )
    }

    @Test
    fun `the request is routed by SNI not by Host`() = testApplication {
        installRouting()

        val response = client.post("/device/authorize") {
            header("Host", HEALTH_HOST)
            header(INTERNAL_SNI_HEADER, HEALTH_HOST)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(HEALTH), deviceCodeRequests)
    }

    @Test
    fun `mismatch is logged at WARN with both integration names and no secrets`() =
        testApplication {
            installRouting()

            protectedResource(sni = HEALTH_HOST, host = NOTIFICATIONS_HOST)

            val warnings = synchronized(logs) { logs.filter { it.first == LogLevel.WARN } }
            assertEquals("exactly one WARN: $logs", 1, warnings.size)
            val message = warnings.single().second
            assertTrue(message, message.contains(HEALTH))
            assertTrue(message, message.contains(NOTIFICATIONS))
            for (secret in listOf("brave", "quiet", HEALTH_SECRET, NOTIFICATIONS_SECRET)) {
                assertFalse("log leaked secret '$secret': $message", message.contains(secret))
            }
        }

    @Test
    fun `missing SNI fails closed`() = testApplication {
        installRouting()

        val response = protectedResource(sni = null, host = HEALTH_HOST)

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `empty SNI fails closed`() = testApplication {
        installRouting()

        val response = protectedResource(sni = "", host = HEALTH_HOST)

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `an empty bridge SNI plus a client-supplied one fails closed`() = testApplication {
        // #895: the bridge always sends the header, empty without an SNI, so a
        // client copy that slipped past the stripper is a second value and
        // can never stand in for the missing one.
        installRouting()

        val emptyFirst = protectedResource(sni = "", host = HEALTH_HOST, HEALTH_HOST)
        val clientFirst = protectedResource(sni = HEALTH_HOST, host = HEALTH_HOST, "")

        assertEquals(MISDIRECTED_REQUEST, emptyFirst.status)
        assertEquals(MISDIRECTED_REQUEST, clientFirst.status)
    }

    @Test
    fun `whitespace-only SNI fails closed`() = testApplication {
        installRouting()

        val response = protectedResource(sni = " ", host = HEALTH_HOST)

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `more than one SNI value fails closed`() = testApplication {
        installRouting()

        val response = protectedResource(
            sni = NOTIFICATIONS_HOST,
            host = HEALTH_HOST,
            HEALTH_HOST
        )

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `a wrong secret prefix in the SNI is rejected`() = testApplication {
        installRouting()

        val forged = "guess-health.abc123.rousecontext.com"
        val response = protectedResource(sni = forged, host = forged)

        assertEquals(MISDIRECTED_REQUEST, response.status)
        val warnings = synchronized(logs) { logs.filter { it.first == LogLevel.WARN } }
        assertTrue("wrong secret must be logged at WARN: $logs", warnings.isNotEmpty())
        assertFalse(warnings.joinToString { it.second }.contains("guess"))
    }

    @Test
    fun `an SNI for an integration with no stored secret is rejected`() = testApplication {
        installRouting()

        val unknown = "brave-outreach.abc123.rousecontext.com"
        val response = protectedResource(sni = unknown, host = unknown)

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `an SNI label with no integration part is rejected`() = testApplication {
        installRouting()

        val bare = "abc123.rousecontext.com"
        val response = protectedResource(sni = bare, host = bare)

        assertEquals(MISDIRECTED_REQUEST, response.status)
    }

    @Test
    fun `Host comparison ignores case, port and a trailing dot`() = testApplication {
        installRouting()

        val response = protectedResource(
            sni = HEALTH_HOST,
            host = HEALTH_HOST.uppercase() + ".:443"
        )

        assertEquals(HttpStatusCode.OK, response.status)
    }

    private companion object {
        const val HEALTH = "health"
        const val NOTIFICATIONS = "notifications"
        const val HEALTH_SECRET = "brave-health"
        const val NOTIFICATIONS_SECRET = "quiet-notifications"
        const val HEALTH_HOST = "$HEALTH_SECRET.abc123.rousecontext.com"
        const val NOTIFICATIONS_HOST = "$NOTIFICATIONS_SECRET.abc123.rousecontext.com"
        val SECRETS = mapOf(HEALTH to HEALTH_SECRET, NOTIFICATIONS to NOTIFICATIONS_SECRET)
    }
}
