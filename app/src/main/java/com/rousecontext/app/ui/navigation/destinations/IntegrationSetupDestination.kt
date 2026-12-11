package com.rousecontext.app.ui.navigation.destinations

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import com.rousecontext.app.R
import com.rousecontext.app.ui.navigation.ConfigureNavBar
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.screens.SettingUpContent
import com.rousecontext.app.ui.screens.SettingUpState
import com.rousecontext.app.ui.screens.SettingUpVariant
import com.rousecontext.app.ui.viewmodels.IntegrationSetupState
import com.rousecontext.app.ui.viewmodels.IntegrationSetupViewModel
import org.koin.androidx.compose.koinViewModel

@Suppress("LongMethod")
fun NavGraphBuilder.integrationSetupDestination(navController: NavController) {
    composable(
        route = Routes.INTEGRATION_SETUP,
        arguments = listOf(
            navArgument("integrationId") {
                type = NavType.StringType
            }
        )
    ) { backStackEntry ->
        ConfigureNavBar(
            title = stringResource(R.string.destination_title_integration_setup),
            showBackButton = true,
            onBackPressed = { navController.popBackStack() }
        )
        val integrationId = backStackEntry.arguments
            ?.getString("integrationId")
            ?: return@composable
        val viewModel: IntegrationSetupViewModel =
            koinViewModel()
        LaunchedEffect(integrationId) {
            viewModel.startSetup(integrationId)
        }
        val state by viewModel.state.collectAsState()
        when (state) {
            is IntegrationSetupState.Complete -> {
                AdvanceToIntegrationEnabledEffect(
                    navController = navController,
                    setupEntry = backStackEntry,
                    integrationId = integrationId
                )
            }
            is IntegrationSetupState.Provisioning -> {
                SettingUpContent(
                    state = (
                        state as
                            IntegrationSetupState.Provisioning
                        ).settingUpState,
                    onCancel = {
                        navController.navigate(
                            Routes.integrationManage(
                                integrationId
                            )
                        ) {
                            popUpTo(Routes.HOME)
                        }
                    }
                )
            }
            is IntegrationSetupState.Failed -> {
                SettingUpContent(
                    state = SettingUpState(
                        variant = SettingUpVariant.Failed(
                            (
                                state as
                                    IntegrationSetupState.Failed
                                ).message
                        )
                    ),
                    // #76: integration may not be registered
                    // if provisioning failed pre-Complete, so
                    // avoid IntegrationManage and pop to HOME.
                    onCancel = {
                        navController.popBackStack(
                            Routes.HOME,
                            inclusive = false
                        )
                    },
                    // #108: explicit Retry re-runs the failed step
                    // without requiring the user to back out.
                    onRetry = { viewModel.retry() }
                )
            }
            is IntegrationSetupState.RateLimited -> {
                SettingUpContent(
                    state = SettingUpState(
                        variant = SettingUpVariant.RateLimited(
                            (
                                state as
                                    IntegrationSetupState
                                        .RateLimited
                                ).retryDate
                        )
                    ),
                    // #76: same reasoning as Failed above.
                    onCancel = {
                        navController.popBackStack(
                            Routes.HOME,
                            inclusive = false
                        )
                    }
                )
            }
            is IntegrationSetupState.Idle -> {
                // Waiting for setup to begin
            }
        }
    }
}

/**
 * Runs [advanceToIntegrationEnabled] for a setup entry in the Complete state.
 *
 * Keyed on whether [setupEntry] is the current back stack entry, so it
 * re-launches when the entry becomes current. A setup that completes while
 * covered (e.g. by a notification-tap navigate) is first composed for a
 * predictive-back preview while still not current; the advance no-ops then
 * and must fire again once the gesture commits, or the user is left on the
 * blank Complete setup screen.
 */
@Composable
internal fun AdvanceToIntegrationEnabledEffect(
    navController: NavController,
    setupEntry: NavBackStackEntry,
    integrationId: String
) {
    val currentEntry by navController.currentBackStackEntryAsState()
    val isCurrent = currentEntry?.id == setupEntry.id
    LaunchedEffect(isCurrent) {
        if (isCurrent) {
            navController.advanceToIntegrationEnabled(
                setupEntry = setupEntry,
                integrationId = integrationId
            )
        }
    }
}

/**
 * Navigates from a completed [setupEntry] to IntegrationEnabled, removing the
 * setup entry from the back stack.
 *
 * The generic picker path is `[HOME, ADD_INTEGRATION, integration_setup]`, so
 * popping ADD_INTEGRATION inclusive also drops setup. Permission-gated
 * integrations (Health Connect, Notifications, ...) already popped
 * ADD_INTEGRATION on their way into setup; for them pop the setup entry
 * itself. Leaving it behind let a back gesture re-compose the Complete-state
 * setup screen, re-fire this navigation, and push a second IntegrationEnabled
 * mid-gesture, crashing NavHost's predictive-back pop (#917).
 *
 * Only acts while [setupEntry] is the current destination, so a Complete
 * effect that re-runs from an entry composed for a back preview or exit
 * transition is a no-op rather than a duplicate push.
 */
internal fun NavController.advanceToIntegrationEnabled(
    setupEntry: NavBackStackEntry,
    integrationId: String
) {
    if (currentBackStackEntry?.id != setupEntry.id) return
    val pickerBelow =
        previousBackStackEntry?.destination?.route == Routes.ADD_INTEGRATION
    navigate(Routes.integrationEnabled(integrationId)) {
        if (pickerBelow) {
            popUpTo(Routes.ADD_INTEGRATION) { inclusive = true }
        } else {
            popUpTo(Routes.INTEGRATION_SETUP) { inclusive = true }
        }
    }
}
