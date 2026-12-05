package com.rousecontext.app.health

import com.rousecontext.mcp.core.CapHit
import com.rousecontext.mcp.health.CallSample
import com.rousecontext.mcp.health.IntegrationHealthMonitor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Budgets and the notification-capture state become per-integration warnings (#844). */
class IntegrationHealthRepositoryTest {

    private fun sample(durationMs: Long = 100, responseBytes: Int = 10, isError: Boolean = false) =
        CallSample(
            timestampMs = 0,
            toolName = "t",
            durationMs = durationMs,
            requestBytes = 1,
            responseBytes = responseBytes,
            isError = isError,
            capHit = if (isError) CapHit.TIMEOUT else null
        )

    @Test
    fun `each budget maps to its warning, in budget order`() = runBlocking {
        val monitor = IntegrationHealthMonitor()
        repeat(10) {
            monitor.record(
                "health",
                sample(durationMs = 9_000, responseBytes = 2 * 1024 * 1024, isError = true)
            )
        }
        val repo = IntegrationHealthRepository(monitor)

        val state = repo.states.first().getValue("health")
        assertEquals(
            listOf(HealthWarning.SLOW, HealthWarning.LARGE_RESPONSES, HealthWarning.ERRORS),
            state.warnings
        )
        assertTrue(state.isMisbehaving)
        assertEquals(10, state.stats?.calls)
    }

    @Test
    fun `a healthy integration has numbers but no warning`() = runBlocking {
        val monitor = IntegrationHealthMonitor()
        monitor.record("usage", sample())
        val state = IntegrationHealthRepository(monitor)
            .states.first().getValue("usage")
        assertFalse(state.isMisbehaving)
        assertEquals(1, state.stats?.calls)
    }
}
