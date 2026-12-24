package com.rousecontext.app.registry

import android.util.Log
import com.rousecontext.api.CrashReporter
import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.McpIntegration
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.mcp.core.ProviderRegistry
import com.rousecontext.mcp.core.ReadinessGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch

/**
 * [ProviderRegistry] backed by [McpIntegration] list and [IntegrationStateStore].
 *
 * Resolves path prefixes to providers at request time, respecting the current
 * user-enabled state. Changes take effect immediately without session reconstruction.
 *
 * This registry keeps its own always-on [StateFlow] of enabled IDs so that
 * synchronous callers (FCM receiver, TunnelForegroundService) get up-to-date
 * reads without blocking. The flow is launched eagerly in the provided [appScope].
 *
 * ### Cold-start readiness (issue #414)
 *
 * The [IntegrationStateStore] is DataStore-backed and emits its first value
 * asynchronously. Between construction and the first emission, [enabledPaths]
 * returns `emptySet()` — which historically caused FCM wakes during cold-start
 * to be silently dropped. Callers that gate behavior on the snapshot MUST
 * [awaitReady] (or [awaitReadyBlocking]) first.
 *
 * ### Failed reads (issues #756, #976)
 *
 * Each integration's state is read independently. A source whose read fails
 * reads as disabled (fail closed) and still counts as loaded for readiness, so
 * callers get a refusal rather than a hang. The failure is scoped to that one
 * source: healthy integrations keep their real state and keep tracking
 * toggles, and the failed source is re-read after a capped backoff until it
 * succeeds. The first failure of each streak is reported as a non-fatal.
 */
class IntegrationProviderRegistry(
    integrations: List<McpIntegration>,
    stateStore: IntegrationStateStore,
    appScope: CoroutineScope,
    /**
     * Third-party providers (#850). Their ids are their paths (`ext-<hash>`)
     * and cannot collide with a built-in path. Built-ins are resolved first.
     */
    private val external: ExternalIntegrations = ExternalIntegrations.None,
    private val crashReporter: CrashReporter = CrashReporter.NoOp,
    /** Delay before re-reading a failed source, given its consecutive failures (>= 1). */
    private val retryDelayMs: (failures: Int) -> Long = ::defaultRetryDelayMs
) : ProviderRegistry {

    private val integrationsByPath: Map<String, McpIntegration> =
        integrations.associateBy { it.path.removePrefix("/") }

    private val _enabledIds = MutableStateFlow<Set<String>>(emptySet())

    /** Live snapshot of enabled integration IDs. Exposed for tests and UI. */
    val enabledIds: StateFlow<Set<String>> = _enabledIds.asStateFlow()

    private val readinessGate = ReadinessGate()

    private val builtInsLoaded = CompletableDeferred<Unit>()

    init {
        val flows = integrations.map { integration ->
            stateStore.observeUserEnabled(integration.id).failClosed(integration.id)
        }
        if (flows.isEmpty()) {
            // No built-ins to load.
            builtInsLoaded.complete(Unit)
        } else {
            appScope.launch {
                combine(flows) { values ->
                    integrations
                        .mapIndexedNotNull { index, integration ->
                            if (values[index]) integration.id else null
                        }
                        .toSet()
                }
                    .onEach { _enabledIds.value = it }
                    .collect { builtInsLoaded.complete(Unit) }
            }
        }
        // Ready once BOTH the built-ins' state and the external providers have
        // loaded, so a cold-start wake whose only enabled integration is a
        // third-party provider is not dropped as "nothing enabled".
        appScope.launch {
            builtInsLoaded.await()
            external.awaitReady()
            readinessGate.signalReady()
        }
    }

    override fun providerForPath(path: String): McpServerProvider? {
        val integration = integrationsByPath[path] ?: return external.providerForPath(path)
        if (integration.id !in _enabledIds.value) return null
        return integration.provider
    }

    override fun enabledPaths(): Set<String> = integrationsByPath.entries
        .filter { it.value.id in _enabledIds.value }
        .map { it.key }
        .toSet() + external.enabledIds.value

    override suspend fun awaitReady() {
        readinessGate.awaitReady()
    }

    override fun awaitReadyBlocking(timeoutMs: Long): Boolean =
        readinessGate.awaitReadyBlocking(timeoutMs)

    /**
     * Keeps one integration's state flow alive across read failures (#976).
     *
     * A failure emits `false` (the deny answer, which also satisfies
     * `combine`'s first-value wait, #756), then re-collects after
     * [retryDelayMs]. A successful emission resets the failure streak.
     * The first failure of each streak is reported, at most
     * [MAX_REPORTS_PER_SOURCE] times per source, so a source that loads and
     * then fails over and over cannot flood the crash pipeline.
     * Cancellation is never retried: `retryWhen` does not see cancellation of
     * the collecting scope, and an upstream [CancellationException] is
     * rethrown rather than treated as a failed read (#674).
     */
    private fun Flow<Boolean>.failClosed(integrationId: String): Flow<Boolean> = flow {
        var failures = 0
        var reports = 0
        emitAll(
            this@failClosed.onEach { failures = 0 }
                .retryWhen { cause, _ ->
                    if (cause is CancellationException) return@retryWhen false
                    if (failures == 0 && reports < MAX_REPORTS_PER_SOURCE) {
                        reports++
                        Log.w(
                            TAG,
                            "state read failed for $integrationId; treating as disabled",
                            cause
                        )
                        crashReporter.logCaughtException(cause)
                    }
                    failures++
                    emit(false)
                    delay(retryDelayMs(failures))
                    true
                }
        )
    }

    private companion object {
        const val TAG = "IntegrationProviderRegistry"
        const val RETRY_BASE_MS = 1_000L
        const val RETRY_MAX_MS = 60_000L
        const val RETRY_MAX_SHIFT = 6
        const val MAX_REPORTS_PER_SOURCE = 3

        /** 1s, 2s, 4s ... capped at [RETRY_MAX_MS]. */
        fun defaultRetryDelayMs(failures: Int): Long {
            val shift = (failures - 1).coerceIn(0, RETRY_MAX_SHIFT)
            return (RETRY_BASE_MS shl shift).coerceAtMost(RETRY_MAX_MS)
        }
    }
}
