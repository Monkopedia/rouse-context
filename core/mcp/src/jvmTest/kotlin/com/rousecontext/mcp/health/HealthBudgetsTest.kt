package com.rousecontext.mcp.health

import com.rousecontext.mcp.core.CapHit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Each soft budget trips and clears (#844; thresholds approved 2026-12-05):
 * p95 latency over 5 s once at least 10 calls are in the window, average
 * response over 1 MB, errors or timeouts over 20% of the window.
 */
class HealthBudgetsTest {

    private fun sample(
        durationMs: Long = 100,
        responseBytes: Int = 1_000,
        isError: Boolean = false,
        capHit: CapHit? = null
    ) = CallSample(
        timestampMs = 0,
        toolName = "tool",
        durationMs = durationMs,
        requestBytes = 10,
        responseBytes = responseBytes,
        isError = isError,
        capHit = capHit
    )

    private fun breaches(samples: List<CallSample>) = HealthStats.of(samples).overBudget()

    @Test
    fun `the approved thresholds are the named constants`() {
        assertEquals(20, HealthBudgets.WINDOW_SIZE)
        assertEquals(5_000L, HealthBudgets.P95_LATENCY_BUDGET_MS)
        assertEquals(10, HealthBudgets.LATENCY_MIN_CALLS)
        assertEquals(1024 * 1024L, HealthBudgets.AVG_RESPONSE_BUDGET_BYTES)
        assertEquals(20, HealthBudgets.ERROR_RATE_BUDGET_PERCENT)
        assertEquals(10, HealthBudgets.ERROR_RATE_MIN_CALLS)
    }

    @Test
    fun `error rate does not trip below 10 calls, however many fail`() {
        // One bad-argument error in a fresh window must not badge the integration.
        assertTrue(breaches(listOf(sample(isError = true))).isEmpty())
        assertTrue(breaches(List(9) { sample(isError = true, capHit = CapHit.TIMEOUT) }).isEmpty())
    }

    @Test
    fun `error rate is judged from the 10th call`() {
        val tenWithThree = List(7) { sample() } + List(3) { sample(isError = true) }
        assertEquals(setOf(Budget.ERROR_RATE), breaches(tenWithThree))
        val tenWithTwo = List(8) { sample() } + List(2) { sample(isError = true) }
        assertTrue(breaches(tenWithTwo).isEmpty())
    }

    @Test
    fun `healthy window has no breach`() {
        assertTrue(breaches(List(20) { sample() }).isEmpty())
    }

    @Test
    fun `latency trips when p95 is over 5 s with 10 or more calls`() {
        // 10 calls, 1 slow: p95 = the 10th (ceil(9.5)), the slow one.
        val samples = List(9) { sample() } + sample(durationMs = 7_800)
        assertEquals(setOf(Budget.LATENCY), breaches(samples))
    }

    @Test
    fun `latency does not trip below 10 calls, however slow`() {
        val samples = List(9) { sample(durationMs = 29_000) }
        assertTrue(breaches(samples).isEmpty())
    }

    @Test
    fun `latency at exactly 5 s is within budget`() {
        assertTrue(breaches(List(20) { sample(durationMs = 5_000) }).isEmpty())
    }

    @Test
    fun `latency clears once the slow calls are a smaller share than 1 in 20`() {
        // 20 calls, 1 slow: p95 is the 19th = fast -> clear.
        val samples = List(19) { sample() } + sample(durationMs = 9_000)
        assertTrue(breaches(samples).isEmpty())
        // 2 slow of 20: p95 is the 19th = slow -> tripped.
        val tripped = List(18) { sample() } + List(2) { sample(durationMs = 9_000) }
        assertEquals(setOf(Budget.LATENCY), breaches(tripped))
    }

    @Test
    fun `response size trips when the average is over 1 MB and clears at or under`() {
        val mb = 1024 * 1024
        val over = listOf(sample(responseBytes = 2 * mb), sample(responseBytes = mb / 2))
        assertEquals(setOf(Budget.RESPONSE_SIZE), breaches(over))
        val exactly = listOf(sample(responseBytes = mb), sample(responseBytes = mb))
        assertTrue(breaches(exactly).isEmpty())
    }

    @Test
    fun `error rate trips over 20 percent, counting timeouts, and clears at 20`() {
        val fourOfTwenty = List(16) { sample() } +
            List(3) { sample(isError = true) } +
            sample(isError = true, capHit = CapHit.TIMEOUT)
        assertTrue(breaches(fourOfTwenty).isEmpty())

        val fiveOfTwenty = List(15) { sample() } +
            List(3) { sample(isError = true) } +
            List(2) { sample(isError = true, capHit = CapHit.TIMEOUT) }
        assertEquals(setOf(Budget.ERROR_RATE), breaches(fiveOfTwenty))
    }

    @Test
    fun `several budgets can be over at once, in a stable order`() {
        val samples = List(10) {
            sample(durationMs = 8_000, responseBytes = 2 * 1024 * 1024, isError = true)
        }
        assertEquals(
            listOf(Budget.LATENCY, Budget.RESPONSE_SIZE, Budget.ERROR_RATE),
            breaches(samples).toList()
        )
    }
}
