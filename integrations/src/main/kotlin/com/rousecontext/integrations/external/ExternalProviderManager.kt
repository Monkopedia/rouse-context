package com.rousecontext.integrations.external

import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.mcp.core.ReadinessGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Owns the third-party providers the user enabled (#850) and exposes each one
 * as an integration: id and URL path `ext-<hash>`, its own relay secret (via
 * [enabledIds], which the secrets sync pushes), its own MCP sessions and audit
 * stream (both keyed by that id), and its tools proxied live.
 *
 * Integrity rules, applied at enable and again before every bind:
 * - the provider's signing certificate is pinned at enable; if the installed
 *   app is later signed by anything else, the provider is PAUSED (dropped from
 *   [enabledIds], so its URL dies) and must be re-added;
 * - a provider whose certificate is on the blocklist cannot be enabled or
 *   bound, and one already bound is torn down;
 * - an uninstalled provider's record is removed, which removes the
 *   integration and kills its URL; [onRemoved] lets the app revoke its tokens.
 *
 * An unsupported protocol version is NOT a reason to disable: the provider
 * stays enabled and its calls return a "needs an update" tool error (#843).
 * Enabling one that already declares an unsupported version is refused, since
 * the enable screen greys it out.
 */
@Suppress("LongParameterList")
class ExternalProviderManager(
    private val store: ExternalProviderRecordStore,
    private val environment: ProviderEnvironment,
    private val scope: CoroutineScope,
    private val clientVersion: String,
    private val blocklist: ProviderBlocklistCheck = ProviderBlocklistCheck.None,
    private val onRemoved: (integrationId: String) -> Unit = {},
    /** A provider's process died (`linkToDeath`), for integration health (#844). */
    private val onBinderDeath: (integrationId: String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val connectionFactory: (
        ExternalProviderRecord,
        ProviderLinkFactory,
        suspend () -> Unit
    ) ->
    ExternalProviderConnection = { record, links, preCheck ->
        ExternalProviderConnection(
            providerName = record.displayName,
            linkFactory = links,
            scope = scope,
            clientVersion = clientVersion,
            toolLimits = { environment.find(record.packageName)?.toolLimits ?: ToolLimits.DEFAULT },
            preCheck = preCheck,
            onProcessDeath = { onBinderDeath(record.integrationId) },
            log = log
        )
    }
) : ExternalIntegrations {

    private class Entry(
        val record: ExternalProviderRecord,
        val connection: ExternalProviderConnection,
        val proxy: ExternalProviderProxy
    )

    private val entries = MutableStateFlow<Map<String, Entry>>(emptyMap())
    private val records = MutableStateFlow<List<ExternalProviderRecord>>(emptyList())
    private val enabled = MutableStateFlow<Set<String>>(emptySet())
    private val readiness = ReadinessGate()

    override val enabledIds: StateFlow<Set<String>> = enabled.asStateFlow()

    /** Every record, paused ones included (for the UI in #851 and the debug tools). */
    val allRecords: StateFlow<List<ExternalProviderRecord>> = records.asStateFlow()

    override fun providerForPath(path: String): McpServerProvider? = entries.value[path]?.proxy

    /** The live connection behind an enabled integration (debug tools and tests). */
    fun connectionFor(integrationId: String): ExternalProviderConnection? =
        entries.value[integrationId]?.connection

    override suspend fun awaitReady() {
        readiness.awaitReady()
    }

    /**
     * Starts observing the store and runs an initial [reconcile], so a provider
     * uninstalled or re-signed while Rouse was not running is caught at startup.
     */
    fun start() {
        scope.launch {
            var first = true
            store.records.collect { latest ->
                apply(latest)
                if (first) {
                    first = false
                    reconcile()
                    readiness.signalReady()
                }
            }
        }
    }

    /** Providers installed on the device, enabled or not. */
    fun discover(): List<DiscoveredProvider> = environment.discover()

    /** [packageName]'s provider service as installed now, or null (for the UI, #851). */
    fun find(packageName: String): DiscoveredProvider? = environment.find(packageName)

    /** [packageName]'s signing identity as installed now, or null if it is not installed. */
    fun signingIdentity(packageName: String): SigningIdentity? =
        environment.signingIdentity(packageName)

    /**
     * The description an enabled provider gave [toolName] in its last tool
     * list in this process, or null if unknown (#851).
     */
    fun toolDescription(integrationId: String, toolName: String): String? =
        entries.value[integrationId]?.proxy?.toolDescription(toolName)

    /** Result of [enable]. */
    sealed interface EnableResult {
        data class Enabled(val integrationId: String) : EnableResult
        data object NotFound : EnableResult
        data object Blocked : EnableResult
        data class UnsupportedVersion(val declared: Int?) : EnableResult

        /**
         * Another enabled package already has this integration id (a 48-bit
         * hash collision). Refused rather than letting one shadow the other.
         */
        data class IdCollision(val integrationId: String, val existingPackage: String) :
            EnableResult
    }

    /**
     * Enables [packageName]'s provider and pins its current signing
     * certificate. Re-enabling a paused provider re-pins (that is the "re-add").
     */
    suspend fun enable(packageName: String, shareClientName: Boolean = false): EnableResult {
        val provider = environment.find(packageName)
        val identity = environment.signingIdentity(packageName)
        val refusal = when {
            provider == null || identity == null -> EnableResult.NotFound
            blocklist.anyBlocked(identity.allDigests) -> EnableResult.Blocked
            !provider.isDeclaredVersionSupported ->
                EnableResult.UnsupportedVersion(provider.declaredProtocolVersion)
            else -> null
        }
        if (refusal != null || provider == null || identity == null) {
            return refusal ?: EnableResult.NotFound
        }
        val record = ExternalProviderRecord(
            packageName = packageName,
            integrationId = provider.integrationId,
            displayName = provider.displayName,
            pinnedCert = identity.pin,
            shareClientName = shareClientName
        )
        var collision: ExternalProviderRecord? = null
        store.update { current ->
            collision = current.firstOrNull {
                it.integrationId == record.integrationId && it.packageName != packageName
            }
            if (collision != null) {
                current
            } else {
                current.filterNot { it.packageName == packageName } + record
            }
        }
        collision?.let {
            log("refused $packageName: id ${record.integrationId} is held by ${it.packageName}")
            return EnableResult.IdCollision(record.integrationId, it.packageName)
        }
        log("enabled ${record.integrationId} ($packageName)")
        return EnableResult.Enabled(record.integrationId)
    }

    /** Disables and forgets [packageName]'s provider. */
    suspend fun disable(packageName: String) {
        removeRecords { it.packageName == packageName }
    }

    /** Sets whether the AI client's display name is passed to this provider. */
    suspend fun setShareClientName(packageName: String, share: Boolean) {
        updateRecord(packageName) { it.copy(shareClientName = share) }
    }

    /**
     * Brings records in line with the device: removes uninstalled providers
     * and pauses any whose signing certificate no longer matches its pin.
     * Called at startup and on package add/replace/remove broadcasts.
     */
    suspend fun reconcile() {
        val current = store.records.first()
        val uninstalled = current.filter { environment.signingIdentity(it.packageName) == null }
            .map { it.packageName }.toSet()
        if (uninstalled.isNotEmpty()) removeRecords { it.packageName in uninstalled }
        current.filter { it.packageName !in uninstalled && it.isActive }.forEach { record ->
            val identity = environment.signingIdentity(record.packageName) ?: return@forEach
            if (!identity.matches(record.pinnedCert)) pause(record.packageName)
        }
    }

    private suspend fun updateRecord(
        packageName: String,
        change: (ExternalProviderRecord) -> ExternalProviderRecord
    ) {
        store.update { current ->
            current.map { record ->
                if (record.packageName ==
                    packageName
                ) {
                    change(record)
                } else {
                    record
                }
            }
        }
    }

    private suspend fun removeRecords(predicate: (ExternalProviderRecord) -> Boolean) {
        var removed: List<ExternalProviderRecord> = emptyList()
        store.update { current ->
            removed = current.filter(predicate)
            current.filterNot(predicate)
        }
        removed.forEach {
            log("removed ${it.integrationId} (${it.packageName})")
            onRemoved(it.integrationId)
        }
    }

    private suspend fun pause(packageName: String) {
        log("pausing $packageName: signing certificate changed")
        updateRecord(packageName) { it.copy(paused = PauseReason.SIGNING_CHANGED) }
    }

    private fun apply(latest: List<ExternalProviderRecord>) {
        records.value = latest
        val active = latest.filter { it.isActive }.associateBy { it.integrationId }
        val before = entries.value
        val after = active.mapValues { (id, record) ->
            before[id]?.takeIf { it.record.pinnedCert == record.pinnedCert }
                ?: newEntry(record)
        }
        entries.value = after
        enabled.value = after.keys
        (before - after.keys).values.forEach { stale ->
            scope.launch { stale.connection.disconnect() }
        }
    }

    private fun newEntry(record: ExternalProviderRecord): Entry {
        val links = ProviderLinkFactory {
            val provider = environment.find(record.packageName)
                ?: throw ProviderException.NotInstalled(record.displayName)
            environment.linkFactory(provider).open()
        }
        val connection = connectionFactory(record, links) { preBindCheck(record) }
        val proxy = ExternalProviderProxy(
            id = record.integrationId,
            displayName = record.displayName,
            connection = connection,
            shareClientName = {
                records.value.firstOrNull { it.integrationId == record.integrationId }
                    ?.shareClientName == true
            },
            log = log
        )
        return Entry(record, connection, proxy)
    }

    /** Runs before every request to the provider, bound or not. */
    private suspend fun preBindCheck(record: ExternalProviderRecord) {
        val identity = environment.signingIdentity(record.packageName)
        val refusal = when {
            identity == null -> {
                scope.launch { reconcile() }
                ProviderException.NotInstalled(record.displayName)
            }
            !identity.matches(record.pinnedCert) -> {
                pause(record.packageName)
                ProviderException.SigningChanged(record.displayName)
            }
            blocklist.anyBlocked(identity.allDigests) ->
                ProviderException.Blocked(record.displayName)
            else -> null
        }
        if (refusal != null) throw refusal
    }
}
