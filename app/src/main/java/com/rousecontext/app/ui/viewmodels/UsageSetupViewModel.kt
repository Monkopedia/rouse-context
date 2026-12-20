package com.rousecontext.app.ui.viewmodels

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rousecontext.api.IntegrationStateStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UsageSetupState(val permissionGranted: Boolean = false)

/**
 * Manages the Usage Stats integration setup flow: checks usage access
 * permission and enables the integration in the state store.
 */
class UsageSetupViewModel(
    private val context: Context,
    private val stateStore: IntegrationStateStore
) : ViewModel() {

    private val _state = MutableStateFlow(UsageSetupState())
    val state: StateFlow<UsageSetupState> = _state.asStateFlow()

    /** Re-check permission state (call when user returns from Settings). */
    fun refreshPermission() {
        _state.update { it.copy(permissionGranted = isUsageAccessGranted()) }
    }

    /**
     * Enable the integration. Returns true if the required usage access
     * permission is granted and the integration was enabled.
     */
    fun enable(): Boolean {
        if (!_state.value.permissionGranted) return false
        viewModelScope.launch {
            stateStore.setUserEnabled(INTEGRATION_ID, true)
        }
        return true
    }

    /**
     * Mirrors the platform's own usage-access check: the app-op decides, and
     * MODE_DEFAULT (no explicit user choice) defers to the PACKAGE_USAGE_STATS
     * permission grant.
     */
    private fun isUsageAccessGranted(): Boolean = when (checkUsageStatsOp()) {
        AppOpsManager.MODE_ALLOWED -> true
        AppOpsManager.MODE_DEFAULT ->
            context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) ==
                PackageManager.PERMISSION_GRANTED
        else -> false
    }

    /**
     * `unsafeCheckOpNoThrow` is API 29; minSdk is 24. Below 29 it does not
     * exist (NoSuchMethodError, #959), so use the older spelling there.
     */
    private fun checkUsageStatsOp(): Int {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val uid = Process.myUid()
        val op = AppOpsManager.OPSTR_GET_USAGE_STATS
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(op, uid, context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(op, uid, context.packageName)
        }
    }

    companion object {
        const val INTEGRATION_ID = "usage"
    }
}
