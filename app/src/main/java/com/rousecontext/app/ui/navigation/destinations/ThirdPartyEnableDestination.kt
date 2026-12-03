package com.rousecontext.app.ui.navigation.destinations

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.rousecontext.app.R
import com.rousecontext.app.auth.DeviceCredentialProvider
import com.rousecontext.app.delivery.BackgroundDelivery
import com.rousecontext.app.state.PendingIntegrationSetup
import com.rousecontext.app.ui.navigation.ConfigureNavBar
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.screens.ThirdPartyEnableContent
import com.rousecontext.app.ui.screens.ThirdPartyEnableUiState
import com.rousecontext.app.ui.viewmodels.ThirdPartyEnableViewModel
import com.rousecontext.tunnel.CertProvisioningFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.qualifier.named

/**
 * Enable screen for one third-party provider (#851), reached from "From other
 * apps" in Add Integration. Enable pins the provider's signing certificate and
 * checks the blocklist (host side, #850); once enabled, setup continues
 * exactly like a built-in's: cert provisioning and the relay secret push, then
 * the integration's URL screen.
 */
fun NavGraphBuilder.thirdPartyEnableDestination(navController: NavController) {
    composable(
        route = Routes.THIRD_PARTY_ENABLE,
        arguments = listOf(navArgument("packageName") { type = NavType.StringType })
    ) { backStackEntry ->
        val packageName = backStackEntry.arguments?.getString("packageName")
            ?: return@composable
        val viewModel: ThirdPartyEnableViewModel = koinViewModel()
        LaunchedEffect(packageName) { viewModel.load(packageName) }
        val state by viewModel.state.collectAsState()
        val enabledId by viewModel.enabledIntegrationId.collectAsState()

        val name = (state as? ThirdPartyEnableUiState.Loaded)?.details?.app?.name
        ConfigureNavBar(
            title = if (name != null) {
                stringResource(R.string.third_party_enable_title, name)
            } else {
                stringResource(R.string.destination_title_add_integration)
            },
            showBackButton = true,
            showBottomBar = false,
            onBackPressed = { navController.popBackStack() }
        )

        val certProvisioningFlow: CertProvisioningFlow = koinInject()
        val credentialProvider: DeviceCredentialProvider = koinInject()
        val appScope: CoroutineScope = koinInject(named("appScope"))
        val delivery: BackgroundDelivery = koinInject()
        val pendingSetup: PendingIntegrationSetup = koinInject()
        val activation by delivery.activation.collectAsState()

        ContinueSetupWhenEnabled(
            enabledId = enabledId,
            onConsumed = viewModel::consumeEnabledIntegration
        ) { id ->
            beginIntegrationSetup(
                id = id,
                activation = activation,
                pendingSetup = pendingSetup,
                navController = navController,
                startProvisioning = {
                    appScope.launch {
                        provisionCertsInBackground(credentialProvider, certProvisioningFlow)
                    }
                },
                popUpToRoute = Routes.THIRD_PARTY_ENABLE
            )
        }

        ThirdPartyEnableContent(
            state = state,
            onShareClientNameChange = viewModel::setShareClientName,
            onEnable = viewModel::enable,
            onCancel = { navController.popBackStack() }
        )
    }
}

/**
 * Once the provider is enabled, hands off to setup exactly once: [onHandoff]
 * navigates on (popping the enable screen), then [onConsumed] clears the id,
 * so Back from setup can't land here and re-run setup and cert provisioning.
 */
@Composable
internal fun ContinueSetupWhenEnabled(
    enabledId: String?,
    onConsumed: () -> Unit,
    onHandoff: (String) -> Unit
) {
    LaunchedEffect(enabledId) {
        val id = enabledId ?: return@LaunchedEffect
        onHandoff(id)
        onConsumed()
    }
}
