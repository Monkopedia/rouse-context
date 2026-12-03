package com.rousecontext.app.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rousecontext.api.IntegrationState
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.McpIntegration
import com.rousecontext.api.deriveIntegrationState
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.thirdparty.ThirdPartyPickerEntry
import com.rousecontext.app.ui.screens.PickerIntegration
import com.rousecontext.app.ui.screens.PickerIntegrationState
import com.rousecontext.mcp.core.TokenStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Lists available integrations for the Add Integration picker,
 * mapping each to the correct [PickerIntegrationState].
 */
class AddIntegrationViewModel(
    private val integrations: List<McpIntegration>,
    private val stateStore: IntegrationStateStore,
    private val tokenStore: TokenStore,
    /** Installed third-party providers for the "From other apps" section (#851). */
    private val thirdParty: ThirdPartyDirectory = ThirdPartyDirectory.None
) : ViewModel() {

    private val refreshTrigger = MutableStateFlow(0)

    val pickerIntegrations: StateFlow<List<PickerIntegration>> = refreshTrigger
        .map {
            integrations.mapNotNull { integration ->
                val derived = deriveIntegrationState(
                    userEnabled = stateStore.isUserEnabled(integration.id),
                    wasEverEnabled = stateStore.wasEverEnabled(integration.id),
                    isAvailable = integration.isAvailable(),
                    hasTokens = tokenStore.hasTokens(integration.id)
                )
                // Only show integrations that can actually be set up
                when (derived) {
                    IntegrationState.Available,
                    IntegrationState.Disabled -> Unit
                    // Unavailable, Active, and Pending integrations are hidden
                    IntegrationState.Unavailable,
                    IntegrationState.Active,
                    IntegrationState.Pending -> return@mapNotNull null
                }
                PickerIntegration(
                    id = integration.id,
                    name = integration.displayName,
                    description = integration.description,
                    state = PickerIntegrationState.AVAILABLE
                )
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList()
        )

    /**
     * Installed providers that aren't enabled yet, including greyed-out ones
     * (needs an update, blocked). Re-read on [refresh] and whenever a
     * provider is enabled, paused or removed.
     */
    val thirdPartyEntries: StateFlow<List<ThirdPartyPickerEntry>> = combine(
        refreshTrigger,
        thirdParty.changes.onStart { emit(Unit) }
    ) { _, _ -> thirdParty.pickerEntries() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList()
        )

    fun refresh() {
        viewModelScope.launch {
            refreshTrigger.value++
        }
    }

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
