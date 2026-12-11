package com.rousecontext.app.ui.navigation.destinations

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.screens.SetupMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Issue #917: crash `Attempted to pop integration_enabled/{integrationId},
 * which is not the top of the back stack (integration_enabled/...)`.
 *
 * Permission-gated integrations (Health Connect, Notifications, Outreach,
 * Usage) reach `integration_setup` via a navigate that already pops
 * ADD_INTEGRATION. When setup then completes, its `popUpTo(ADD_INTEGRATION)`
 * finds nothing to pop, so the finished setup entry stays on the stack
 * beneath IntegrationEnabled. A system back gesture from IntegrationEnabled
 * makes NavHost's predictive-back handler compose that setup entry for the
 * preview; its Complete-state LaunchedEffect re-fires and pushes a SECOND
 * IntegrationEnabled entry. When the gesture commits, NavHost pops the
 * entry it captured at gesture start, which is no longer on top -> crash.
 *
 * The setup destination is stubbed here to model a ViewModel already in
 * the Complete state: every time it enters composition it runs the real
 * [advanceToIntegrationEnabled] helper, exactly like the production
 * LaunchedEffect does.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [33],
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class IntegrationSetupCompleteNavigationTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var navController: NavHostController

    private fun setUpNavHost() {
        composeRule.setContent {
            val controller = rememberNavController()
            navController = controller
            NavHost(navController = controller, startDestination = Routes.HOME) {
                composable(Routes.HOME) { Text("home") }
                composable(Routes.ADD_INTEGRATION) { Text("picker") }
                composable(Routes.HEALTH_CONNECT_SETUP) { Text("hc setup") }
                composable(Routes.INTEGRATION_SETUP) { entry ->
                    Text("setting up")
                    LaunchedEffect(Unit) {
                        navController.advanceToIntegrationEnabled(
                            setupEntry = entry,
                            integrationId = INTEGRATION_ID
                        )
                    }
                }
                composable(Routes.INTEGRATION_ENABLED) { Text("enabled") }
                composable(Routes.AUTH_APPROVAL) { Text("approval") }
            }
        }
        composeRule.waitForIdle()
    }

    private fun navigate(block: NavHostController.() -> Unit) {
        composeRule.runOnUiThread { navController.block() }
        composeRule.waitForIdle()
    }

    @Suppress("RestrictedApi")
    private fun routes(): List<String?> = navController.currentBackStack.value
        .map { it.destination.route }
        .filter { it != null && it != navController.graph.route }

    /** HOME -> picker -> Health Connect permission step -> setup (Complete). */
    private fun enterViaPermissionStep() {
        navigate { navigate(Routes.ADD_INTEGRATION) }
        navigate { navigate(Routes.healthConnectSetup(SetupMode.SETUP)) }
        navigate {
            navigate(Routes.integrationSetup(INTEGRATION_ID)) {
                popUpTo(Routes.ADD_INTEGRATION) { inclusive = true }
            }
        }
    }

    /** Runs a predictive back gesture; returns the back stack mid-gesture. */
    private fun predictiveBack(): List<String?> {
        val dispatcher = composeRule.activity.onBackPressedDispatcher
        composeRule.runOnUiThread {
            dispatcher.dispatchOnBackStarted(backEvent(0f))
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            dispatcher.dispatchOnBackProgressed(backEvent(HALF))
        }
        composeRule.waitForIdle()
        val midGesture = routes()
        composeRule.runOnUiThread { dispatcher.onBackPressed() }
        composeRule.waitForIdle()
        return midGesture
    }

    private fun backEvent(progress: Float) =
        BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    @Test
    fun `permission-step setup completion leaves no setup entry under enabled`() {
        setUpNavHost()
        enterViaPermissionStep()

        assertEquals(listOf(Routes.HOME, Routes.INTEGRATION_ENABLED), routes())
    }

    @Test
    fun `generic setup completion still pops the picker`() {
        setUpNavHost()
        navigate { navigate(Routes.ADD_INTEGRATION) }
        navigate { navigate(Routes.integrationSetup(INTEGRATION_ID)) }

        assertEquals(listOf(Routes.HOME, Routes.INTEGRATION_ENABLED), routes())
    }

    @Test
    fun `predictive back from enabled after permission-step setup does not crash`() {
        setUpNavHost()
        enterViaPermissionStep()

        val midGesture = predictiveBack()

        // Pre-fix this was [home, setup, enabled, enabled]: the revealed
        // setup entry re-advanced and pushed a duplicate mid-gesture.
        assertEquals(listOf(Routes.HOME, Routes.INTEGRATION_ENABLED), midGesture)
        assertEquals(listOf(Routes.HOME), routes())
    }

    @Test
    fun `completion from an entry that is no longer on top does not navigate`() {
        setUpNavHost()
        navigate { navigate(Routes.ADD_INTEGRATION) }
        navigate { navigate(Routes.integrationSetup(INTEGRATION_ID)) }
        navigate { navigate(Routes.AUTH_APPROVAL) }
        val before = routes()
        // A Complete-state effect firing from an entry that is not the
        // current destination (e.g. composed only for a back preview or an
        // exit transition) must be a no-op, not a second push.
        composeRule.runOnUiThread {
            navController.advanceToIntegrationEnabled(
                setupEntry = navController.previousBackStackEntry!!,
                integrationId = INTEGRATION_ID
            )
        }
        composeRule.waitForIdle()

        assertEquals(before, routes())
    }

    private companion object {
        const val INTEGRATION_ID = "health"
        const val HALF = 0.5f
    }
}
