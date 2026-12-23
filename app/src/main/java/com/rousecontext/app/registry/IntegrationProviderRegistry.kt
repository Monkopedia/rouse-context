package com.rousecontext.app.registry

import android.util.Log
import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.McpIntegration
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.mcp.core.ProviderRegistry
import com.rousecontext.mcp.core.ReadinessGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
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
 * A state-store read that fails resolves to "nothing enabled" and still
 * releases the gate (issue #756), so callers get a refusal rather than a hang.
 */
class IntegrationProviderRegistry(
    integrations: List<McpIntegration>,
    stateStore: IntegrationStateStore,
    appScope: CoroutineScope,
    /**
     * Third-party providers (#850). Their ids are their paths (`ext-<hash>`)
     * and cannot collide with a built-in path. Built-ins are resolved first.
     */
    private val external: ExternalIntegrations = ExternalIntegrations.None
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
            stateStore.observeUserEnabled(integration.id)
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
                    // A read that FAILS must refuse by returning, not by never
                    // becoming ready (issue #756, same shape as #751). Nothing
                    // enabled is the deny answer. `Flow.catch` rethrows
                    // cancellation of the collecting scope, so this cannot
                    // swallow a shutdown.
                    .catch { e ->
                        Log.w(TAG, "integration state read failed; treating all as disabled", e)
                        emit(emptySet())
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

    private companion object {
        const val TAG = "IntegrationProviderRegistry"
    }
}
