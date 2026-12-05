package com.rousecontext.app.health

import androidx.compose.runtime.Immutable
import com.rousecontext.mcp.health.Budget
import com.rousecontext.mcp.health.HealthStats
import com.rousecontext.mcp.health.IntegrationHealthMonitor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Whether Notifications shows "Can't save notification history on this
 * device" (#847/#840) as a Misbehaving reason. PENDING owner approval: this
 * error surface is not in the approved #845 mockups. Set to false to remove
 * it; nothing else reads [HealthWarning.CANT_SAVE_HISTORY].
 */
const val SHOW_NOTIFICATION_CAPTURE_WARNING: Boolean = true

/** Integration id of the built-in Notifications integration. */
const val NOTIFICATIONS_INTEGRATION_ID: String = "notifications"

/** Why an integration shows the "Misbehaving" badge (#844), in display order. */
enum class HealthWarning {
    /** p95 latency over budget. */
    SLOW,

    /** Average response over budget. */
    LARGE_RESPONSES,

    /** Errors or timeouts over budget. */
    ERRORS,

    /** Notifications only: capture can't encrypt, so history isn't being saved (#847/#840). */
    CANT_SAVE_HISTORY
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
 * Joins the per-call budgets from [IntegrationHealthMonitor] with the
 * notification-capture state into one map of integration id to
 * [IntegrationHealthState]. Integrations with nothing to report are absent.
 */
class IntegrationHealthRepository(
    monitor: IntegrationHealthMonitor,
    cantSaveNotificationHistory: Flow<Boolean>,
    private val showCaptureWarning: Boolean = SHOW_NOTIFICATION_CAPTURE_WARNING
) {
    val states: Flow<Map<String, IntegrationHealthState>> =
        combine(monitor.health, cantSaveNotificationHistory) { byId, cantSave ->
            val states = byId.mapValues { (_, health) ->
                IntegrationHealthState(
                    warnings = health.overBudget.map { it.toWarning() },
                    stats = health.stats.takeIf { it.calls > 0 }
                )
            }.toMutableMap()
            if (cantSave && showCaptureWarning) {
                val current = states[NOTIFICATIONS_INTEGRATION_ID] ?: IntegrationHealthState()
                states[NOTIFICATIONS_INTEGRATION_ID] =
                    current.copy(warnings = current.warnings + HealthWarning.CANT_SAVE_HISTORY)
            }
            states
        }

    private fun Budget.toWarning(): HealthWarning = when (this) {
        Budget.LATENCY -> HealthWarning.SLOW
        Budget.RESPONSE_SIZE -> HealthWarning.LARGE_RESPONSES
        Budget.ERROR_RATE -> HealthWarning.ERRORS
    }
}
