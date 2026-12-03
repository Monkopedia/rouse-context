package com.rousecontext.app.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.thirdparty.ThirdPartyEnableOutcome
import com.rousecontext.app.ui.screens.ThirdPartyEnableError
import com.rousecontext.app.ui.screens.ThirdPartyEnableUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Drives the enable screen for one third-party provider (#851). Enabling goes
 * through the host's enable path, which pins the signing certificate and
 * checks the relay blocklist; a refusal is shown on this screen.
 */
class ThirdPartyEnableViewModel(private val directory: ThirdPartyDirectory) : ViewModel() {

    private val _state = MutableStateFlow<ThirdPartyEnableUiState>(ThirdPartyEnableUiState.Loading)
    val state: StateFlow<ThirdPartyEnableUiState> = _state.asStateFlow()

    private val _enabledIntegrationId = MutableStateFlow<String?>(null)

    /**
     * Set once the provider is enabled: the new integration id to continue
     * setup with. One-shot: the screen calls [consumeEnabledIntegration] once
     * it has navigated on, so coming back to this entry can't re-run setup.
     */
    val enabledIntegrationId: StateFlow<String?> = _enabledIntegrationId.asStateFlow()

    /** Clears [enabledIntegrationId] after the screen has acted on it. */
    fun consumeEnabledIntegration() {
        _enabledIntegrationId.value = null
    }

    private var loadedPackage: String? = null

    fun load(packageName: String) {
        if (loadedPackage == packageName) return
        loadedPackage = packageName
        viewModelScope.launch {
            val details = directory.enableDetails(packageName)
            _state.value = if (details == null) {
                ThirdPartyEnableUiState.NotFound
            } else {
                ThirdPartyEnableUiState.Loaded(details = details)
            }
        }
    }

    fun setShareClientName(share: Boolean) {
        _state.update { current ->
            (current as? ThirdPartyEnableUiState.Loaded)?.copy(shareClientName = share) ?: current
        }
    }

    fun enable() {
        val loaded = _state.value as? ThirdPartyEnableUiState.Loaded ?: return
        if (loaded.enabling) return
        _state.value = loaded.copy(enabling = true, error = null)
        viewModelScope.launch {
            val outcome = directory.enable(
                loaded.details.app.packageName,
                loaded.shareClientName
            )
            if (outcome is ThirdPartyEnableOutcome.Enabled) {
                _enabledIntegrationId.value = outcome.integrationId
                return@launch
            }
            val error = when (outcome) {
                ThirdPartyEnableOutcome.Blocked -> ThirdPartyEnableError.BLOCKED
                ThirdPartyEnableOutcome.NeedsUpdate -> ThirdPartyEnableError.NEEDS_UPDATE
                ThirdPartyEnableOutcome.IdCollision -> ThirdPartyEnableError.ID_COLLISION
                else -> ThirdPartyEnableError.NOT_FOUND
            }
            _state.value = loaded.copy(enabling = false, error = error)
        }
    }
}
