package com.rousecontext.mcp.health

import com.rousecontext.mcp.core.AuditListener
import com.rousecontext.mcp.core.CapHit
import com.rousecontext.mcp.core.ToolCallEvent
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntegrationHealthMonitorTest {

    private fun sample(durationMs: Long = 100, at: Long = 0, isError: Boolean = false) = CallSample(
        timestampMs = at,
        toolName = "t",
        durationMs = durationMs,
        requestBytes = 1,
        responseBytes = 1,
        isError = isError
    )

    @Test
    fun `window keeps only the last 20 calls per integration`() {
        val monitor = IntegrationHealthMonitor()
        repeat(25) { monitor.record("health", sample(durationMs = it.toLong(), at = it.toLong())) }
        monitor.record("usage", sample())

        val health = monitor.health.value.getValue("health")
        assertEquals(20, health.stats.calls)
        // Calls 5..24 remain.
        assertEquals(24L, health.stats.maxLatencyMs)
        assertEquals(1, monitor.health.value.getValue("usage").stats.calls)
    }

    @Test
    fun `badge trips then clears as good calls push bad ones out of the window`() {
        val monitor = IntegrationHealthMonitor()
        repeat(10) { monitor.record("health", sample(durationMs = 9_000)) }
        assertEquals(setOf(Budget.LATENCY), monitor.health.value.getValue("health").overBudget)
        assertTrue(monitor.health.value.getValue("health").isMisbehaving)

        repeat(19) { monitor.record("health", sample()) }
        assertTrue(monitor.health.value.getValue("health").overBudget.isEmpty())
    }

    @Test
    fun `binder deaths count while they are within the window`() {
        val monitor = IntegrationHealthMonitor()
        monitor.recordBinderDeath("ext-a", timestampMs = 5)
        assertEquals(1, monitor.health.value.getValue("ext-a").stats.binderDeaths)
        // Fill the window with calls after the death: it ages out.
        repeat(20) { monitor.record("ext-a", sample(at = 10L + it)) }
        assertEquals(0, monitor.health.value.getValue("ext-a").stats.binderDeaths)
    }

    @Test
    fun `forget drops an integration`() {
        val monitor = IntegrationHealthMonitor()
        monitor.record("health", sample())
        monitor.forget("health")
        assertNull(monitor.health.value["health"])
    }

    @Test
    fun `the recording audit listener feeds the monitor and still delegates`() = runBlocking {
        val monitor = IntegrationHealthMonitor()
        val seen = mutableListOf<ToolCallEvent>()
        val listener = HealthRecordingAuditListener(
            delegate = object : AuditListener {
                override suspend fun onToolCall(event: ToolCallEvent) {
                    seen += event
                }
            },
            monitor = monitor
        )
        val event = ToolCallEvent(
            sessionId = "s",
            providerId = "health",
            timestamp = 7,
            toolName = "get_steps",
            arguments = emptyMap(),
            result = CallToolResult(content = listOf(TextContent("boom")), isError = true),
            durationMs = 30_000,
            requestBytes = 12,
            responseBytes = 345,
            capHit = CapHit.TIMEOUT
        )
        listener.onToolCall(event)

        assertEquals(listOf(event), seen)
        val stats = monitor.health.value.getValue("health").stats
        assertEquals(1, stats.timeouts)
        assertEquals(345L, stats.maxResponseBytes)
        assertEquals(12L, stats.maxRequestBytes)
        val last = stats.recentErrors.single()
        assertEquals("get_steps", last.toolName)
        assertEquals("boom", last.errorMessage)
        assertEquals(CapHit.TIMEOUT, last.capHit)
    }
}
