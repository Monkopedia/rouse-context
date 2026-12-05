package com.rousecontext.app.health

import com.rousecontext.mcp.core.CapHit
import com.rousecontext.mcp.health.CallSample
import com.rousecontext.mcp.health.IntegrationHealthMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        val repo = IntegrationHealthRepository(monitor, MutableStateFlow(false))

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
        val state = IntegrationHealthRepository(monitor, MutableStateFlow(false))
            .states.first().getValue("usage")
        assertFalse(state.isMisbehaving)
        assertEquals(1, state.stats?.calls)
    }

    @Test
    fun `notification capture failure is a warning on Notifications, and clears`() = runBlocking {
        val cantSave = MutableStateFlow(true)
        val repo = IntegrationHealthRepository(IntegrationHealthMonitor(), cantSave)

        val state = repo.states.first().getValue(NOTIFICATIONS_INTEGRATION_ID)
        assertEquals(listOf(HealthWarning.CANT_SAVE_HISTORY), state.warnings)
        assertNull("no calls yet", state.stats)

        cantSave.value = false
        assertNull(repo.states.first()[NOTIFICATIONS_INTEGRATION_ID])
    }

    @Test
    fun `the capture warning is off when its switch is off (pending owner approval)`() =
        runBlocking {
            val repo = IntegrationHealthRepository(
                IntegrationHealthMonitor(),
                MutableStateFlow(true),
                showCaptureWarning = false
            )
            assertNull(repo.states.first()[NOTIFICATIONS_INTEGRATION_ID])
        }
}
