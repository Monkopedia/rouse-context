package com.rousecontext.mcp.health

/**
 * Soft budgets for integration health (#844). Warn only: going over one shows
 * the "Misbehaving" badge, nothing is blocked. Thresholds approved by the
 * owner on 2026-12-05; the same for built-in and third-party integrations.
 */
object HealthBudgets {
    /** Every number is over the last this-many calls per integration. */
    const val WINDOW_SIZE: Int = 20

    /** p95 latency budget: over this trips [Budget.LATENCY]. */
    const val P95_LATENCY_BUDGET_MS: Long = 5_000L

    /**
     * The latency budget is judged only once the window holds at least this
     * many calls, so one cold-start call cannot trip it (owner addition,
     * 2026-12-05).
     */
    const val LATENCY_MIN_CALLS: Int = 10

    /** Average response budget, 1 MiB: over this trips [Budget.RESPONSE_SIZE]. */
    const val AVG_RESPONSE_BUDGET_BYTES: Long = 1024L * 1024L

    /** Errors plus timeouts, as a percentage of the window: over this trips [Budget.ERROR_RATE]. */
    const val ERROR_RATE_BUDGET_PERCENT: Int = 20

    /**
     * The error-rate budget is judged only once the window holds at least
     * this many calls, so one bad-argument error in a fresh window cannot
     * trip it. Mirrors [LATENCY_MIN_CALLS] (coordinator's delegated decision,
     * 2026-12-05).
     */
    const val ERROR_RATE_MIN_CALLS: Int = 10

    /** How many of the most recent errors the detail view lists. */
    const val RECENT_ERRORS_SHOWN: Int = 3

    /** Error text kept per call is cut to this many characters. */
    const val ERROR_MESSAGE_MAX_CHARS: Int = 200
}

/** A soft budget, in the order the detail view lists them. */
enum class Budget {
    /** p95 latency over [HealthBudgets.P95_LATENCY_BUDGET_MS]. */
    LATENCY,

    /** Average response over [HealthBudgets.AVG_RESPONSE_BUDGET_BYTES]. */
    RESPONSE_SIZE,

    /** Errors or timeouts over [HealthBudgets.ERROR_RATE_BUDGET_PERCENT] of the window. */
    ERROR_RATE
}

/** The budgets these numbers are over, in [Budget] order; empty when healthy. */
fun HealthStats.overBudget(): Set<Budget> {
    val over = linkedSetOf<Budget>()
    if (calls >= HealthBudgets.LATENCY_MIN_CALLS &&
        p95LatencyMs > HealthBudgets.P95_LATENCY_BUDGET_MS
    ) {
        over += Budget.LATENCY
    }
    if (calls > 0 && avgResponseBytes > HealthBudgets.AVG_RESPONSE_BUDGET_BYTES) {
        over += Budget.RESPONSE_SIZE
    }
    if (calls >= HealthBudgets.ERROR_RATE_MIN_CALLS &&
        errorsOrTimeouts * PERCENT > HealthBudgets.ERROR_RATE_BUDGET_PERCENT * calls
    ) {
        over += Budget.ERROR_RATE
    }
    return over
}

private const val PERCENT = 100
