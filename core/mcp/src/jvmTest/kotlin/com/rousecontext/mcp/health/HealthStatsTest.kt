package com.rousecontext.mcp.health

import com.rousecontext.mcp.core.CapHit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rolling-window arithmetic behind the #844 budgets. */
class HealthStatsTest {

    @Suppress("LongParameterList")
    private fun sample(
        durationMs: Long = 100,
        responseBytes: Int = 1_000,
        requestBytes: Int = 100,
        isError: Boolean = false,
        capHit: CapHit? = null,
        providerStopped: Boolean = false,
        at: Long = 0,
        error: String? = null
    ) = CallSample(
        timestampMs = at,
        toolName = "tool",
        durationMs = durationMs,
        requestBytes = requestBytes,
        responseBytes = responseBytes,
        isError = isError,
        capHit = capHit,
        providerStopped = providerStopped,
        errorMessage = error
    )

    @Test
    fun `empty window has zero calls and no numbers`() {
        val stats = HealthStats.of(emptyList())
        assertEquals(0, stats.calls)
        assertEquals(0L, stats.p95LatencyMs)
        assertEquals(0L, stats.maxLatencyMs)
        assertEquals(0L, stats.avgResponseBytes)
        assertEquals(0, stats.errorsOrTimeouts)
    }

    @Test
    fun `p95 is the nearest-rank 19th of 20, so 1 in 20 calls is at or over it`() {
        // 1..20 seconds.
        val samples = (1..20).map { sample(durationMs = it * 1_000L) }
        val stats = HealthStats.of(samples)
        assertEquals(19_000L, stats.p95LatencyMs)
        assertEquals(10_000L, stats.p50LatencyMs)
        assertEquals(20_000L, stats.maxLatencyMs)
    }

    @Test
    fun `p95 of a short window uses nearest rank`() {
        val stats = HealthStats.of(listOf(sample(durationMs = 300), sample(durationMs = 100)))
        // ceil(0.95 * 2) = 2 -> the larger.
        assertEquals(300L, stats.p95LatencyMs)
        assertEquals(100L, stats.p50LatencyMs)
    }

    @Test
    fun `sizes are averaged and maxed`() {
        val stats = HealthStats.of(
            listOf(
                sample(responseBytes = 1_000, requestBytes = 10),
                sample(responseBytes = 3_000, requestBytes = 30)
            )
        )
        assertEquals(2_000L, stats.avgResponseBytes)
        assertEquals(3_000L, stats.maxResponseBytes)
        assertEquals(20L, stats.avgRequestBytes)
        assertEquals(30L, stats.maxRequestBytes)
    }

    @Test
    fun `errors and timeouts are counted separately and together`() {
        val stats = HealthStats.of(
            listOf(
                sample(isError = true),
                sample(isError = true, capHit = CapHit.TIMEOUT),
                sample(isError = true, capHit = CapHit.RESPONSE_TOO_LARGE),
                sample(isError = true, providerStopped = true),
                sample()
            )
        )
        assertEquals(5, stats.calls)
        assertEquals(1, stats.timeouts)
        assertEquals(3, stats.errors)
        assertEquals(4, stats.errorsOrTimeouts)
        assertEquals(1, stats.crashes)
        assertEquals(1, stats.capHits - stats.timeouts)
    }

    @Test
    fun `recent errors are newest first and capped`() {
        val samples = (1..6).map { sample(isError = true, at = it.toLong(), error = "e$it") }
        val stats = HealthStats.of(samples)
        assertEquals(listOf("e6", "e5", "e4"), stats.recentErrors.map { it.errorMessage })
    }

    @Test
    fun `binder deaths pass through`() {
        val stats = HealthStats.of(listOf(sample()), binderDeaths = 2)
        assertEquals(2, stats.binderDeaths)
        assertTrue(stats.calls == 1)
    }
}
