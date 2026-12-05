package com.rousecontext.app.health

import androidx.compose.runtime.Immutable
import com.rousecontext.mcp.health.Budget
import com.rousecontext.mcp.health.HealthStats
import com.rousecontext.mcp.health.IntegrationHealthMonitor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Why an integration shows the "Misbehaving" badge (#844), in display order. */
enum class HealthWarning {
    /** p95 latency over budget. */
    SLOW,

    /** Average response over budget. */
    LARGE_RESPONSES,

    /** Errors or timeouts over budget. */
    ERRORS
}

/**
 * One integration's health as the UI shows it: the warnings behind the
 * "Misbehaving" badge, and the window's numbers when it has any calls.
 */
@Immutable
data class IntegrationHealthState(
    val warnings: List<HealthWarning> = emptyList(),
    val stats: HealthStats? = null
) {
    val isMisbehaving: Boolean get() = warnings.isNotEmpty()
}

/**
 * The per-call budgets from [IntegrationHealthMonitor] as one map of
 * integration id to [IntegrationHealthState].
 */
class IntegrationHealthRepository(monitor: IntegrationHealthMonitor) {
    val states: Flow<Map<String, IntegrationHealthState>> =
        monitor.health.map { byId ->
            byId.mapValues { (_, health) ->
                IntegrationHealthState(
                    warnings = health.overBudget.map { it.toWarning() },
                    stats = health.stats.takeIf { it.calls > 0 }
                )
            }
        }

    private fun Budget.toWarning(): HealthWarning = when (this) {
        Budget.LATENCY -> HealthWarning.SLOW
        Budget.RESPONSE_SIZE -> HealthWarning.LARGE_RESPONSES
        Budget.ERROR_RATE -> HealthWarning.ERRORS
    }
}
