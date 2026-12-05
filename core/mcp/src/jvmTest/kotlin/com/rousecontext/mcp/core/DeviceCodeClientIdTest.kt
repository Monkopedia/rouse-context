package com.rousecontext.mcp.core

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #825: every device-code grant used to share the clientId
 * `device-code-client`, so revoking one device-code client (by clientId, #824)
 * revoked all of them. New grants now each get their own random UUID clientId.
 * Tokens already issued under the shared id are left as they are.
 */
class DeviceCodeClientIdTest {

    private data class Grant(val pair: TokenPair, val clientId: String)

    private suspend fun grant(
        manager: DeviceCodeManager,
        store: TokenStore,
        integration: String = "health"
    ): Grant {
        val auth = manager.authorize(integration)
        manager.approve(auth.userCode)
        val result = manager.poll(auth.deviceCode)
        assertEquals(DeviceCodeStatus.APPROVED, result.status)
        val pair = result.tokenPair!!
        val clientId = store.resolveClientId(integration, pair.accessToken)
        assertNotNull(clientId)
        return Grant(pair, clientId!!)
    }

    @Test
    fun `two device-code grants get distinct uuid client ids`() = runBlocking {
        val store = InMemoryTokenStore()
        val manager = DeviceCodeManager(tokenStore = store)

        val a = grant(manager, store)
        val b = grant(manager, store)

        assertNotEquals(a.clientId, b.clientId)
        listOf(a, b).forEach {
            assertNotEquals(LEGACY_ID, it.clientId)
            // Same shape as dynamic client registration: a random UUID.
            assertEquals(it.clientId, UUID.fromString(it.clientId).toString())
        }
    }

    @Test
    fun `revoking one device-code client leaves the other working`() = runBlocking {
        val store = InMemoryTokenStore()
        val manager = DeviceCodeManager(tokenStore = store)
        val a = grant(manager, store)
        val b = grant(manager, store)

        store.revokeByClientId("health", a.clientId)

        assertFalse(store.validateToken("health", a.pair.accessToken))
        assertNull(store.refreshToken("health", a.pair.refreshToken))
        assertTrue(store.validateToken("health", b.pair.accessToken))
        assertNotNull(store.refreshToken("health", b.pair.refreshToken))
        assertEquals(listOf(b.clientId), store.listTokens("health").map { it.clientId })
    }

    @Test
    fun `refreshed device-code tokens keep their own client id`() = runBlocking {
        val store = InMemoryTokenStore()
        val manager = DeviceCodeManager(tokenStore = store)
        val a = grant(manager, store)
        val b = grant(manager, store)

        val refreshed = store.refreshToken("health", a.pair.refreshToken)!!
        assertEquals(a.clientId, store.resolveClientId("health", refreshed.accessToken))

        store.revokeByClientId("health", a.clientId)
        assertFalse(store.validateToken("health", refreshed.accessToken))
        assertTrue(store.validateToken("health", b.pair.accessToken))
    }

    @Test
    fun `legacy shared-id tokens still validate and still revoke together`() = runBlocking {
        val store = InMemoryTokenStore()
        // Rows issued before #825 carry the shared id. No migration touches them.
        val legacy1 = store.createTokenPair("health", LEGACY_ID)
        val legacy2 = store.createTokenPair("health", LEGACY_ID)
        val manager = DeviceCodeManager(tokenStore = store)
        val fresh = grant(manager, store)

        assertTrue(store.validateToken("health", legacy1.accessToken))
        assertTrue(store.validateToken("health", legacy2.accessToken))
        assertEquals(LEGACY_ID, store.resolveClientId("health", legacy1.accessToken))
        assertEquals(LEGACY_ID, store.resolveClientLabel("health", legacy1.accessToken))

        store.revokeByClientId("health", LEGACY_ID)

        // Known residual: legacy shared-id clients still revoke as one.
        assertFalse(store.validateToken("health", legacy1.accessToken))
        assertFalse(store.validateToken("health", legacy2.accessToken))
        // A new-style grant is not swept up with them.
        assertTrue(store.validateToken("health", fresh.pair.accessToken))
    }

    @Test
    fun `token grant audit event carries the grant's own client id`() = runBlocking {
        val events = mutableListOf<TokenGrantEvent>()
        val listener = object : AuditListener {
            override suspend fun onToolCall(event: ToolCallEvent) = Unit
            override fun onTokenGranted(event: TokenGrantEvent) {
                events += event
            }
        }
        val store = InMemoryTokenStore()
        val manager = DeviceCodeManager(tokenStore = store, auditListener = listener)

        val a = grant(manager, store)
        val b = grant(manager, store)

        assertEquals(listOf(a.clientId, b.clientId), events.map { it.clientId })
        assertTrue(events.all { it.grantType == "device_code" })
    }

    @Test
    fun `each new grant gets its own unknown-client label`() = runBlocking {
        val events = mutableListOf<TokenGrantEvent>()
        val listener = object : AuditListener {
            override suspend fun onToolCall(event: ToolCallEvent) = Unit
            override fun onTokenGranted(event: TokenGrantEvent) {
                events += event
            }
        }
        val store = InMemoryTokenStore()
        val manager = DeviceCodeManager(
            tokenStore = store,
            auditListener = listener,
            unknownClientLabeler = InMemoryLabeler()
        )

        val a = grant(manager, store)
        val b = grant(manager, store)

        // Same as a DCR client that sent no client_name (#345): a stable
        // Unknown (#N) label, so the rows can be told apart.
        assertEquals("Unknown (#1)", store.resolveClientLabel("health", a.pair.accessToken))
        assertEquals("Unknown (#2)", store.resolveClientLabel("health", b.pair.accessToken))
        assertEquals("Unknown (#1)", store.resolveClientName("health", a.pair.accessToken))
        assertEquals(listOf("Unknown (#1)", "Unknown (#2)"), events.map { it.clientName })
    }

    @Test
    fun `pending device code exposes the client id its token is granted under`() = runBlocking {
        val store = InMemoryTokenStore()
        val manager = DeviceCodeManager(tokenStore = store)
        val auth = manager.authorize("health")
        val pendingId = manager.pendingCodesFlow.value.single().clientId

        manager.approve(auth.userCode)
        val pair = manager.poll(auth.deviceCode).tokenPair!!

        assertEquals(pendingId, store.resolveClientId("health", pair.accessToken))
    }

    @Test
    fun `McpSession gives its default device-code manager the unknown-client labeler`() =
        runBlocking {
            val store = InMemoryTokenStore()
            val session = McpSession(
                registry = InMemoryProviderRegistry(),
                tokenStore = store,
                serverVersion = TEST_SERVER_VERSION,
                // Never started, so routing (and SNI) is never reached.
                sniPolicy = null,
                unknownClientLabeler = InMemoryLabeler()
            )

            val a = grant(session.deviceCodeManager, store)

            assertEquals("Unknown (#1)", store.resolveClientLabel("health", a.pair.accessToken))
        }

    private class InMemoryLabeler : UnknownClientLabeler {
        private val map = mutableMapOf<String, String>()
        private var next = 1
        override suspend fun labelFor(clientId: String): String = synchronized(this) {
            map.getOrPut(clientId) { "Unknown (#${next++})" }
        }
    }

    private companion object {
        const val LEGACY_ID = "device-code-client"
    }
}
