package com.rousecontext.mcp.health

import com.rousecontext.mcp.core.CapHit

/**
 * One `tools/call` as the health numbers see it. No arguments and no result
 * content: only sizes, timing and outcome, plus a short error text for the
 * detail view's "Last errors". Kept in memory on the phone only.
 */
data class CallSample(
    val timestampMs: Long,
    val toolName: String,
    val durationMs: Long,
    val requestBytes: Int,
    val responseBytes: Int,
    val isError: Boolean,
    val capHit: CapHit? = null,
    val providerStopped: Boolean = false,
    val errorMessage: String? = null
) {
    val timedOut: Boolean get() = capHit == CapHit.TIMEOUT
}

/**
 * Numbers over one integration's window (at most [HealthBudgets.WINDOW_SIZE]
 * calls). Percentiles use the nearest-rank method, so with 20 calls p95 is
 * the 19th slowest: "1 in 20 calls takes this long or longer".
 */
data class HealthStats(
    val calls: Int,
    val p50LatencyMs: Long,
    val p95LatencyMs: Long,
    val maxLatencyMs: Long,
    val avgRequestBytes: Long,
    val maxRequestBytes: Long,
    val avgResponseBytes: Long,
    val maxResponseBytes: Long,
    /** Error results that were not timeouts. */
    val errors: Int,
    /** Calls cut off by the hard timeout. */
    val timeouts: Int,
    /** Calls that hit either hard cap. */
    val capHits: Int,
    /** Calls a third-party provider's process stopped in the middle of. */
    val crashes: Int,
    /** Times a third-party provider's process died (binder death) within the window. */
    val binderDeaths: Int,
    /** Newest first, at most [HealthBudgets.RECENT_ERRORS_SHOWN]. */
    val recentErrors: List<CallSample>
) {
    /** What the error-rate budget counts. */
    val errorsOrTimeouts: Int get() = errors + timeouts

    companion object {
        val EMPTY: HealthStats = of(emptyList())

        fun of(samples: List<CallSample>, binderDeaths: Int = 0): HealthStats {
            val latencies = samples.map { it.durationMs }.sorted()
            return HealthStats(
                calls = samples.size,
                p50LatencyMs = nearestRank(latencies, P50),
                p95LatencyMs = nearestRank(latencies, P95),
                maxLatencyMs = latencies.lastOrNull() ?: 0L,
                avgRequestBytes = average(samples) { it.requestBytes },
                maxRequestBytes = samples.maxOfOrNull { it.requestBytes.toLong() } ?: 0L,
                avgResponseBytes = average(samples) { it.responseBytes },
                maxResponseBytes = samples.maxOfOrNull { it.responseBytes.toLong() } ?: 0L,
                errors = samples.count { it.isError && !it.timedOut },
                timeouts = samples.count { it.timedOut },
                capHits = samples.count { it.capHit != null },
                crashes = samples.count { it.providerStopped },
                binderDeaths = binderDeaths,
                recentErrors = samples.filter { it.isError }
                    .asReversed()
                    .take(HealthBudgets.RECENT_ERRORS_SHOWN)
            )
        }

        private const val P50 = 50
        private const val P95 = 95
        private const val HUNDRED = 100

        /** Nearest rank: the ceil(p% * n)-th smallest value. */
        private fun nearestRank(sorted: List<Long>, percent: Int): Long {
            if (sorted.isEmpty()) return 0L
            val rank = (percent * sorted.size + HUNDRED - 1) / HUNDRED
            return sorted[(rank - 1).coerceIn(0, sorted.lastIndex)]
        }

        private fun average(samples: List<CallSample>, size: (CallSample) -> Int): Long =
            if (samples.isEmpty()) 0L else samples.sumOf { size(it).toLong() } / samples.size
    }
}
