package com.rousecontext.app.thirdparty

import com.rousecontext.integrations.external.DiscoveredProvider
import com.rousecontext.integrations.external.ExternalIntegrationIds
import com.rousecontext.integrations.external.ExternalProviderManager
import com.rousecontext.integrations.external.ExternalProviderRecord
import com.rousecontext.integrations.external.PauseReason
import com.rousecontext.integrations.external.SigningIdentity
import com.rousecontext.integrations.external.ToolLimits
import com.rousecontext.mcp.core.ToolCallCaps
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The UI's view of third-party MCP providers (#851): what is installed, what
 * is enabled, and in what condition, with the platform-verified identity
 * (label, icon, install source) every surface labels them with.
 *
 * An interface so view models can be tested without a package manager.
 */
interface ThirdPartyDirectory {

    /** Emits whenever the set of enabled or paused providers changes. */
    val changes: Flow<Unit>

    /** Whether [integrationId] belongs to a third-party provider (enabled or not). */
    fun isThirdParty(integrationId: String): Boolean =
        ExternalIntegrationIds.isExternal(integrationId)

    /**
     * The display name of a provider, or null if it cannot be recovered: the
     * stored name of an enabled or paused one, else (#875) the last name this
     * process saw for it, from a disable or from discovery of a still-installed
     * provider. No package-manager lookup: safe per audit row and on the main
     * thread.
     */
    fun appName(integrationId: String): String?

    /**
     * The app behind an enabled or paused provider, with its install source
     * and icon, or null. The package-manager reads run off the main thread and
     * are cached per package until the package changes.
     */
    suspend fun app(integrationId: String): ThirdPartyApp?

    /** Installed providers that are not enabled: the "From other apps" picker section. */
    suspend fun pickerEntries(): List<ThirdPartyPickerEntry>

    /** What the enable screen shows for [packageName], or null if it is not a provider. */
    suspend fun enableDetails(packageName: String): ThirdPartyEnableDetails?

    /** Every enabled provider, paused ones included. */
    suspend fun enabledProviders(): List<ThirdPartyProvider>

    /** One enabled (or paused) provider, or null. */
    suspend fun provider(integrationId: String): ThirdPartyProvider? =
        enabledProviders().firstOrNull { it.integrationId == integrationId }

    /** The description the provider gave [toolName], if known this process. */
    fun toolDescription(integrationId: String, toolName: String): String?

    /** Enables [packageName], pinning its certificate and checking the blocklist. */
    suspend fun enable(packageName: String, shareClientName: Boolean): ThirdPartyEnableOutcome

    /** Disables and forgets the provider behind [integrationId]. */
    suspend fun disable(integrationId: String)

    suspend fun setShareClientName(integrationId: String, share: Boolean)

    /** No providers: the default for tests and surfaces that don't wire one. */
    object None : ThirdPartyDirectory {
        override val changes: Flow<Unit> = flowOf(Unit)
        override fun appName(integrationId: String): String? = null
        override suspend fun app(integrationId: String): ThirdPartyApp? = null
        override suspend fun pickerEntries(): List<ThirdPartyPickerEntry> = emptyList()
        override suspend fun enableDetails(packageName: String): ThirdPartyEnableDetails? = null
        override suspend fun enabledProviders(): List<ThirdPartyProvider> = emptyList()
        override fun toolDescription(integrationId: String, toolName: String): String? = null
        override suspend fun enable(
            packageName: String,
            shareClientName: Boolean
        ): ThirdPartyEnableOutcome = ThirdPartyEnableOutcome.NotFound
        override suspend fun disable(integrationId: String) = Unit
        override suspend fun setShareClientName(integrationId: String, share: Boolean) = Unit
    }
}

/**
 * How audit surfaces name a third-party provider (#875, #880): by its name
 * when it can be recovered, otherwise as a removed app, never by its id.
 */
sealed interface ThirdPartyLabel {
    data class Named(val name: String) : ThirdPartyLabel

    /** The name is gone: shown as "Removed app". */
    data object Removed : ThirdPartyLabel
}

/**
 * The label an audit row or detail shows next to the "Third-party" chip for
 * [provider], or null for a built-in. A provider whose name cannot be
 * recovered is [ThirdPartyLabel.Removed], never its integration id (#875).
 */
fun ThirdPartyDirectory.auditLabel(provider: String): ThirdPartyLabel? = when {
    !isThirdParty(provider) -> null
    else -> appName(provider)?.let(ThirdPartyLabel::Named) ?: ThirdPartyLabel.Removed
}

/**
 * The platform facts about an installed app that the UI shows. Blocking
 * package-manager reads: call off the main thread.
 */
interface InstalledAppInfo {
    fun installSource(packageName: String): InstallSource
    fun icon(packageName: String): androidx.compose.ui.graphics.ImageBitmap?
}

/**
 * [ThirdPartyDirectory] over the host's [ExternalProviderManager].
 *
 * @param blockReason the relay blocklist's reason for a certificate (lowercase
 *   hex SHA-256): null when not blocked, possibly empty when blocked without a
 *   reason. Backed by `ProviderBlocklist.blockReason`.
 */
class ExternalProviderDirectory(
    private val manager: ExternalProviderManager,
    private val appInfo: InstalledAppInfo,
    private val blockReason: suspend (String) -> String?,
    /** Package-manager reads run here. */
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ThirdPartyDirectory {

    override val changes: Flow<Unit> = manager.allRecords.map { }

    /**
     * Names of providers no longer enabled, by integration id (#875): kept at
     * disable and refreshed by discovery, so their past audit rows still name
     * them. Lost with the process; discovery restores installed ones.
     */
    private val pastNames = ConcurrentHashMap<String, String>()

    override fun appName(integrationId: String): String? = manager.allRecords.value
        .firstOrNull { it.integrationId == integrationId }
        ?.displayName
        ?: pastNames[integrationId]

    private fun remember(provider: DiscoveredProvider) {
        pastNames[ExternalIntegrationIds.forPackage(provider.packageName)] = provider.displayName
    }

    override suspend fun app(integrationId: String): ThirdPartyApp? {
        val record = manager.allRecords.value
            .firstOrNull { it.integrationId == integrationId } ?: return null
        return withContext(io) { appFor(record.packageName, record.displayName) }
    }

    override suspend fun pickerEntries(): List<ThirdPartyPickerEntry> = withContext(io) {
        val enabled = manager.allRecords.value.map { it.packageName }.toSet()
        manager.discover()
            .onEach(::remember)
            .filter { it.packageName !in enabled }
            .sortedBy { it.displayName.lowercase() }
            .map { provider ->
                ThirdPartyPickerEntry(
                    app = appFor(provider.packageName, provider.displayName),
                    description = provider.description,
                    condition = availability(provider)
                )
            }
    }

    override suspend fun enableDetails(packageName: String): ThirdPartyEnableDetails? =
        withContext(io) { details(packageName) }

    private suspend fun details(packageName: String): ThirdPartyEnableDetails? {
        val provider = manager.find(packageName) ?: return null
        remember(provider)
        val identity = manager.signingIdentity(packageName) ?: return null
        val limits = provider.toolLimits
        return ThirdPartyEnableDetails(
            app = appFor(packageName, provider.displayName),
            description = provider.description,
            signingCerts = identity.currentSigners.sorted(),
            responseLimitBytes = responseLimit(limits),
            condition = availability(provider, identity)
        )
    }

    override suspend fun enabledProviders(): List<ThirdPartyProvider> = withContext(io) {
        manager.allRecords.value.map { record -> providerFor(record) }
    }

    override fun toolDescription(integrationId: String, toolName: String): String? =
        manager.toolDescription(integrationId, toolName)

    override suspend fun enable(
        packageName: String,
        shareClientName: Boolean
    ): ThirdPartyEnableOutcome = when (val result = manager.enable(packageName, shareClientName)) {
        is ExternalProviderManager.EnableResult.Enabled ->
            ThirdPartyEnableOutcome.Enabled(result.integrationId)
        ExternalProviderManager.EnableResult.Blocked -> ThirdPartyEnableOutcome.Blocked
        is ExternalProviderManager.EnableResult.UnsupportedVersion ->
            ThirdPartyEnableOutcome.NeedsUpdate
        ExternalProviderManager.EnableResult.NotFound -> ThirdPartyEnableOutcome.NotFound
        is ExternalProviderManager.EnableResult.IdCollision -> ThirdPartyEnableOutcome.IdCollision
    }

    override suspend fun disable(integrationId: String) {
        val record = manager.allRecords.value.firstOrNull { it.integrationId == integrationId }
            ?: return
        pastNames[integrationId] = record.displayName
        manager.disable(record.packageName)
    }

    override suspend fun setShareClientName(integrationId: String, share: Boolean) {
        packageOf(integrationId)?.let { manager.setShareClientName(it, share) }
    }

    private fun packageOf(integrationId: String): String? =
        manager.allRecords.value.firstOrNull { it.integrationId == integrationId }?.packageName

    private suspend fun providerFor(record: ExternalProviderRecord): ThirdPartyProvider {
        val identity = manager.signingIdentity(record.packageName)
        val found = manager.find(record.packageName)
        val blocked = identity?.let { blockedReason(it) }
        val condition = when {
            blocked != null -> ThirdPartyCondition.Blocked(blocked.ifBlank { null })
            record.paused == PauseReason.SIGNING_CHANGED ->
                ThirdPartyCondition.SigningChanged(record.pinnedCert, identity?.pin)
            found != null && !found.isDeclaredVersionSupported -> ThirdPartyCondition.NeedsUpdate
            else -> ThirdPartyCondition.Ready
        }
        return ThirdPartyProvider(
            integrationId = record.integrationId,
            app = appFor(record.packageName, found?.displayName ?: record.displayName),
            condition = condition,
            shareClientName = record.shareClientName,
            settingsActivity = found?.settingsActivity,
            responseLimitBytes = found?.let { responseLimit(it.toolLimits) }
                ?: ToolCallCaps.MAX_RESPONSE_BYTES
        )
    }

    private fun responseLimit(limits: ToolLimits): Int =
        (limits.declared.values + limits.defaultLimit).max()

    private suspend fun availability(
        provider: DiscoveredProvider,
        identity: SigningIdentity? = manager.signingIdentity(provider.packageName)
    ): ThirdPartyCondition {
        val blocked = identity?.let { blockedReason(it) }
        return when {
            blocked != null -> ThirdPartyCondition.Blocked(blocked.ifBlank { null })
            !provider.isDeclaredVersionSupported -> ThirdPartyCondition.NeedsUpdate
            else -> ThirdPartyCondition.Ready
        }
    }

    /** The first blocklist reason among [identity]'s digests, or null if none is blocked. */
    private suspend fun blockedReason(identity: SigningIdentity): String? {
        for (digest in identity.allDigests) {
            val reason = try {
                blockReason(digest)
            } catch (_: IllegalArgumentException) {
                null
            }
            if (reason != null) return reason
        }
        return null
    }

    private fun appFor(packageName: String, name: String) = ThirdPartyApp(
        name = name,
        packageName = packageName,
        installSource = appInfo.installSource(packageName),
        icon = appInfo.icon(packageName)
    )
}
