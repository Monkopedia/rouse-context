package com.rousecontext.mcp.health

import com.rousecontext.mcp.core.AuditListener
import com.rousecontext.mcp.core.McpRequestEvent
import com.rousecontext.mcp.core.TokenGrantEvent
import com.rousecontext.mcp.core.ToolCallEvent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One integration's health: its numbers and the budgets they are over. */
data class IntegrationHealth(
    val integrationId: String,
    val stats: HealthStats,
    val overBudget: Set<Budget>
) {
    /** Drives the "Misbehaving" badge; clears when back under every budget. */
    val isMisbehaving: Boolean get() = overBudget.isNotEmpty()
}

/**
 * Rolling per-integration health numbers (#844): the last
 * [HealthBudgets.WINDOW_SIZE] calls of each integration, and the soft budgets
 * they are over.
 *
 * In memory only, on the phone: nothing here is persisted, sent anywhere or
 * aggregated beyond the window. A process restart starts every window empty.
 */
class IntegrationHealthMonitor(private val windowSize: Int = HealthBudgets.WINDOW_SIZE) {

    private class Window(val samples: ArrayDeque<CallSample>, val deaths: ArrayDeque<Long>)

    private val lock = Any()
    private val windows = mutableMapOf<String, Window>()
    private val _health = MutableStateFlow<Map<String, IntegrationHealth>>(emptyMap())

    /** Every integration with at least one call or binder death since the process started. */
    val health: StateFlow<Map<String, IntegrationHealth>> = _health.asStateFlow()

    fun record(integrationId: String, sample: CallSample) = update(integrationId) { window ->
        window.samples.addLast(sample)
        while (window.samples.size > windowSize) window.samples.removeFirst()
    }

    /** A third-party provider's process died (`linkToDeath`), with or without a call in flight. */
    fun recordBinderDeath(integrationId: String, timestampMs: Long) = update(integrationId) {
        it.deaths.addLast(timestampMs)
        while (it.deaths.size > windowSize) it.deaths.removeFirst()
    }

    /** Drops an integration's numbers (it was removed). */
    fun forget(integrationId: String) {
        synchronized(lock) {
            windows.remove(integrationId)
            _health.value = _health.value - integrationId
        }
    }

    private fun update(integrationId: String, change: (Window) -> Unit) {
        synchronized(lock) {
            val window = windows.getOrPut(integrationId) { Window(ArrayDeque(), ArrayDeque()) }
            change(window)
            val samples = window.samples.toList()
            // A death counts while it is no older than the oldest call in a full
            // window: it ages out at the same pace the calls do.
            val since = if (samples.size >=
                windowSize
            ) {
                samples.first().timestampMs
            } else {
                Long.MIN_VALUE
            }
            val stats = HealthStats.of(samples, binderDeaths = window.deaths.count { it >= since })
            _health.value = _health.value +
                (integrationId to IntegrationHealth(integrationId, stats, stats.overBudget()))
        }
    }
}

/**
 * [AuditListener] decorator that feeds every `tools/call` into
 * [IntegrationHealthMonitor], then passes the event on unchanged.
 */
class HealthRecordingAuditListener(
    private val delegate: AuditListener,
    private val monitor: IntegrationHealthMonitor
) : AuditListener {

    override suspend fun onToolCall(event: ToolCallEvent) {
        monitor.record(event.providerId, sampleOf(event))
        delegate.onToolCall(event)
    }

    override fun onTokenGranted(event: TokenGrantEvent) = delegate.onTokenGranted(event)

    override suspend fun onRequest(event: McpRequestEvent) = delegate.onRequest(event)

    private fun sampleOf(event: ToolCallEvent): CallSample {
        val isError = event.result.isError == true
        return CallSample(
            timestampMs = event.timestamp,
            toolName = event.toolName,
            durationMs = event.durationMs,
            requestBytes = event.requestBytes,
            responseBytes = event.responseBytes,
            isError = isError,
            capHit = event.capHit,
            providerStopped = event.providerStopped,
            errorMessage = if (isError) errorText(event) else null
        )
    }

    private fun errorText(event: ToolCallEvent): String? =
        event.result.content.filterIsInstance<TextContent>().firstOrNull()?.text
            ?.take(HealthBudgets.ERROR_MESSAGE_MAX_CHARS)
}
