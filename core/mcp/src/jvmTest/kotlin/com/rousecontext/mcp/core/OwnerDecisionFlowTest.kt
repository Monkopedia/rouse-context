package com.rousecontext.mcp.core

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #774: the idle timer counts only the owner's approve/deny as OAuth activity.
 * Creating a request needs no token, so it must not emit.
 */
class OwnerDecisionFlowTest {

    private fun countEmissions(flow: SharedFlow<Unit>, block: () -> Unit): Int = runBlocking {
        var count = 0
        val job = launch { flow.collect { count++ } }
        yield()
        block()
        yield()
        job.cancel()
        count
    }

    @Test
    fun `device code creation does not emit, approve and deny do`() {
        val manager = DeviceCodeManager()
        assertEquals(
            0,
            countEmissions(manager.ownerDecisions) { manager.authorize("health") }
        )
        val a = manager.authorize("health").userCode
        assertEquals(1, countEmissions(manager.ownerDecisions) { manager.approve(a) })
        val d = manager.authorize("health").userCode
        assertEquals(1, countEmissions(manager.ownerDecisions) { manager.deny(d) })
        assertEquals(
            "an unknown or already-decided code is no decision",
            0,
            countEmissions(manager.ownerDecisions) { manager.approve(a) }
        )
    }

    @Test
    fun `authorization request creation does not emit, approve and deny do`() {
        val manager = AuthorizationCodeManager(tokenStore = InMemoryTokenStore())
        manager.registerClient("c1", "Client 1", listOf("http://localhost/cb"))
        fun create() = manager.createRequest(
            clientId = "c1",
            codeChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            codeChallengeMethod = "S256",
            redirectUri = "http://localhost/cb",
            state = "s",
            integration = "health"
        ).displayCode

        assertEquals(0, countEmissions(manager.ownerDecisions) { create() })
        val a = create()
        assertEquals(1, countEmissions(manager.ownerDecisions) { manager.approve(a) })
        val d = create()
        assertEquals(1, countEmissions(manager.ownerDecisions) { manager.deny(d) })
        assertEquals(0, countEmissions(manager.ownerDecisions) { manager.deny(d) })
    }
}
