package com.rousecontext.app.ui.navigation.destinations

import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.rousecontext.app.delivery.DeliveryActivation
import com.rousecontext.app.state.PendingIntegrationSetup
import com.rousecontext.app.testing.MainDispatcherRule
import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory
import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory.Companion.RECIPE_ID
import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory.Companion.recipeBox
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyEnableDetails
import com.rousecontext.app.thirdparty.ThirdPartyEnableOutcome
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.viewmodels.ThirdPartyEnableViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #851 review: after Enable, Back from setup must not land on the enable
 * screen and send the user forward into setup (and cert provisioning) again.
 * Drives the production handoff ([ContinueSetupWhenEnabled] plus
 * [beginIntegrationSetup] popping the enable route) in a real NavHost.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = com.rousecontext.app.TestApplication::class)
class ThirdPartyEnableHandoffTest {

    @get:Rule(order = 0)
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    @get:Rule(order = 1)
    val composeRule = createComposeRule()

    @Test
    fun `back from setup returns to the picker without re-running setup`() {
        val directory = FakeThirdPartyDirectory(
            details = mapOf(
                recipeBox.packageName to ThirdPartyEnableDetails(
                    app = recipeBox,
                    description = "",
                    signingCerts = listOf("a".repeat(64)),
                    responseLimitBytes = 1024,
                    condition = ThirdPartyCondition.Ready
                )
            ),
            enableOutcome = ThirdPartyEnableOutcome.Enabled(RECIPE_ID)
        )
        val viewModel = ThirdPartyEnableViewModel(directory)
        var provisioningStarts = 0
        lateinit var nav: NavHostController

        composeRule.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = Routes.ADD_INTEGRATION) {
                composable(Routes.ADD_INTEGRATION) { Text("picker") }
                composable(Routes.THIRD_PARTY_ENABLE) {
                    val enabledId by viewModel.enabledIntegrationId.collectAsState()
                    ContinueSetupWhenEnabled(
                        enabledId = enabledId,
                        onConsumed = viewModel::consumeEnabledIntegration
                    ) { id ->
                        beginIntegrationSetup(
                            id = id,
                            activation = DeliveryActivation.NotApplicable,
                            pendingSetup = PendingIntegrationSetup(),
                            navController = nav,
                            startProvisioning = { provisioningStarts++ },
                            popUpToRoute = Routes.THIRD_PARTY_ENABLE
                        )
                    }
                    Text("enable")
                }
                composable(Routes.INTEGRATION_SETUP) { Text("setup") }
            }
        }

        composeRule.runOnIdle { nav.navigate(Routes.thirdPartyEnable(recipeBox.packageName)) }
        viewModel.load(recipeBox.packageName)
        viewModel.enable()
        composeRule.waitForIdle()
        assertEquals(Routes.INTEGRATION_SETUP, nav.currentDestination?.route)
        assertEquals(1, provisioningStarts)

        composeRule.runOnIdle { nav.popBackStack() }
        composeRule.waitForIdle()

        assertEquals(Routes.ADD_INTEGRATION, nav.currentDestination?.route)
        assertEquals(1, provisioningStarts)
    }
}
