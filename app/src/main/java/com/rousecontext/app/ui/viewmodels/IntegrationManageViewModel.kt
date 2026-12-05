package com.rousecontext.app.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.McpIntegration
import com.rousecontext.api.deriveIntegrationState
import com.rousecontext.app.McpUrlProvider
import com.rousecontext.app.health.IntegrationHealthState
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.thirdparty.auditLabel
import com.rousecontext.app.ui.format.DisplayDateFormat
import com.rousecontext.app.ui.screens.AuthorizedClient
import com.rousecontext.app.ui.screens.IntegrationManageState
import com.rousecontext.app.ui.screens.IntegrationStatus
import com.rousecontext.mcp.core.TokenInfo
import com.rousecontext.mcp.core.TokenStore
import com.rousecontext.notifications.FieldEncryptor
import com.rousecontext.notifications.audit.AuditDao
import com.rousecontext.notifications.audit.AuditEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Manages a specific integration's detail screen: status, recent activity,
 * and authorized clients.
 *
 * State is driven by three reactive sources:
 *  - [IntegrationStateStore.observeChanges] for user-enable flips
 *  - [TokenStore.tokensFlow] for authorized-client updates (new approvals, revokes)
 *  - [AuditDao.observeByDateRange] for live tool-call audit entries
 *
 * When any source emits, [state] recomputes so the screen live-updates without
 * needing the user to leave and re-enter.
 */
@Suppress("OPT_IN_USAGE")
class IntegrationManageViewModel(
    private val integrations: List<McpIntegration>,
    private val stateStore: IntegrationStateStore,
    private val tokenStore: TokenStore,
    private val auditDao: AuditDao,
    private val urlProvider: McpUrlProvider,
    /**
     * Decrypts the `argumentsJson` / `resultJson` columns on audit entries
     * shown in the integration-manage Recent Activity list. Nullable for the
     * same reason as [MainDashboardViewModel.fieldEncryptor]; production MUST
     * pass a real instance so rows are not rendered as ciphertext (#383).
     */
    private val fieldEncryptor: FieldEncryptor? = null,
    /** Third-party providers (#851) share this page with built-ins. */
    private val thirdParty: ThirdPartyDirectory = ThirdPartyDirectory.None,
    /** Integration health by id (#844): the misbehaving details. */
    integrationHealth: Flow<Map<String, IntegrationHealthState>> = flowOf(emptyMap())
) : ViewModel() {

    private val healthFlow = integrationHealth.onStart { emit(emptyMap()) }

    private val integrationId = MutableStateFlow("")

    val state: StateFlow<IntegrationManageState> = integrationId
        .flatMapLatest { id ->
            if (id.isEmpty()) {
                flowOf(IntegrationManageState())
            } else {
                buildStateFlow(id)
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = IntegrationManageState()
        )

    private fun buildStateFlow(id: String): Flow<IntegrationManageState> {
        val integration = integrations.find { it.id == id }
            ?: return if (thirdParty.isThirdParty(id)) {
                buildThirdPartyStateFlow(id)
            } else {
                flowOf(IntegrationManageState())
            }

        val tokens = tokenStore.tokensFlow(id)
        val audit = auditDao.observeByDateRange(
            startMillis = 0L,
            endMillis = Long.MAX_VALUE,
            provider = id
        )
        val changes = stateStore.observeChanges().onStart { emit(Unit) }

        return combine(tokens, audit, changes, healthFlow) { tokenList, auditEntries, _, health ->
            buildState(id, integration, tokenList, auditEntries).copy(health = health[id])
        }
    }

    private fun buildThirdPartyStateFlow(id: String): Flow<IntegrationManageState> {
        val tokens = tokenStore.tokensFlow(id)
        val audit = auditDao.observeByDateRange(
            startMillis = 0L,
            endMillis = Long.MAX_VALUE,
            provider = id
        )
        val changes = thirdParty.changes.onStart { emit(Unit) }
        return combine(tokens, audit, changes, healthFlow) { tokenList, auditEntries, _, health ->
            val provider = thirdParty.provider(id) ?: return@combine IntegrationManageState(
                integrationName = "",
                integrationId = id
            )
            IntegrationManageState(
                integrationName = provider.app.name,
                status = if (tokenList.isNotEmpty()) {
                    IntegrationStatus.ACTIVE
                } else {
                    IntegrationStatus.PENDING
                },
                url = urlProvider.buildUrl(id) ?: "",
                recentActivity = recentFrom(auditEntries),
                authorizedClients = clientsFrom(tokenList),
                integrationId = id,
                thirdParty = provider,
                health = health[id]
            )
        }
    }

    private fun recentFrom(auditEntries: List<AuditEntry>) =
        auditEntries.take(RECENT_LIMIT).map { entry ->
            AuditHistoryViewModel.toHistoryEntry(entry, fieldEncryptor, thirdParty::auditLabel)
        }

    private fun clientsFrom(tokenList: List<TokenInfo>) = tokenList.map { token ->
        AuthorizedClient(
            name = token.label,
            authorizedDate = DisplayDateFormat.shortDateWithYear(token.createdAt),
            lastUsed = DisplayDateFormat.shortDateWithYear(token.lastUsedAt),
            clientId = token.clientId
        )
    }

    private suspend fun buildState(
        id: String,
        integration: McpIntegration,
        tokenList: List<TokenInfo>,
        auditEntries: List<AuditEntry>
    ): IntegrationManageState {
        val derived = deriveIntegrationState(
            userEnabled = stateStore.isUserEnabled(id),
            wasEverEnabled = stateStore.wasEverEnabled(id),
            isAvailable = integration.isAvailable(),
            hasTokens = tokenList.isNotEmpty()
        )

        val recent = recentFrom(auditEntries)
        val clients = clientsFrom(tokenList)

        return IntegrationManageState(
            integrationName = integration.displayName,
            status = if (derived == com.rousecontext.api.IntegrationState.Active) {
                IntegrationStatus.ACTIVE
            } else {
                IntegrationStatus.PENDING
            },
            url = urlProvider.buildUrl(integration.id) ?: "",
            recentActivity = recent,
            authorizedClients = clients,
            integrationId = id
        )
    }

    fun loadIntegration(id: String) {
        integrationId.value = id
    }

    fun disable() {
        val id = integrationId.value
        if (id.isNotEmpty()) {
            viewModelScope.launch {
                if (thirdParty.isThirdParty(id)) {
                    // Forgets the record: its URL secret and tokens go with it.
                    thirdParty.disable(id)
                } else {
                    stateStore.setUserEnabled(id, false)
                }
            }
        }
    }

    /** Whether the AI client's display name is passed to this third-party provider. */
    fun setShareClientName(share: Boolean) {
        val id = integrationId.value
        if (id.isNotEmpty() && thirdParty.isThirdParty(id)) {
            viewModelScope.launch { thirdParty.setShareClientName(id, share) }
        }
    }

    /**
     * Revokes every token issued to [clientId] on the loaded integration.
     *
     * Takes the row's stable client id rather than its display label, which is
     * not unique (#784). An unknown id is a no-op.
     */
    fun revokeClient(clientId: String) {
        val id = integrationId.value
        if (id.isNotEmpty()) {
            tokenStore.revokeByClientId(id, clientId)
        }
    }

    /**
     * Kept for API compatibility with callers. Underlying flows are reactive,
     * so explicit refresh is no longer needed.
     */
    fun refresh() {
        // No-op: state recomputes automatically when tokens, audit entries,
        // or integration-state changes are emitted.
    }

    companion object {
        private const val RECENT_LIMIT = 5
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
