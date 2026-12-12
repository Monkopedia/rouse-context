package com.rousecontext.app.ui.navigation.destinations

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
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
 * IntegrationEnabled entry. On device, NavHost then pops the entry it
 * captured at gesture start, which is no longer on top -> crash. These
 * tests pin the precondition (the duplicate entry), not the throw itself:
 * Robolectric's commit path pops the extra entry without throwing.
 *
 * The setup destination is stubbed with [setupComplete] modelling the
 * setup ViewModel's state; once Complete it runs the production
 * [AdvanceToIntegrationEnabledEffect].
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

    /** Models the setup ViewModel's state: true once it reaches Complete. */
    private val setupComplete = mutableStateOf(true)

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
                    if (setupComplete.value) {
                        AdvanceToIntegrationEnabledEffect(
                            navController = controller,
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

    /** Starts a predictive back gesture and drags it halfway, without finishing. */
    private fun startPredictiveBack() {
        val dispatcher = composeRule.activity.onBackPressedDispatcher
        composeRule.runOnUiThread {
            dispatcher.dispatchOnBackStarted(backEvent(0f))
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            dispatcher.dispatchOnBackProgressed(backEvent(HALF))
        }
        composeRule.waitForIdle()
    }

    /** Setup is on top and still provisioning; a back gesture starts, then setup completes. */
    private fun completeSetupMidGesture(): List<String?> {
        setupComplete.value = false
        setUpNavHost()
        navigate { navigate(Routes.ADD_INTEGRATION) }
        navigate { navigate(Routes.integrationSetup(INTEGRATION_ID)) }
        startPredictiveBack()
        composeRule.runOnUiThread { setupComplete.value = true }
        composeRule.waitForIdle()
        return routes()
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
    fun `predictive back from enabled after permission-step setup pushes no duplicate enabled`() {
        setUpNavHost()
        enterViaPermissionStep()

        val midGesture = predictiveBack()

        // Pre-fix this was [home, setup, enabled, enabled]: the revealed
        // setup entry re-advanced and pushed a duplicate mid-gesture.
        assertEquals(listOf(Routes.HOME, Routes.INTEGRATION_ENABLED), midGesture)
        assertEquals(listOf(Routes.HOME), routes())
    }

    @Test
    fun `completion of a covered setup entry does not navigate`() {
        setupComplete.value = false
        setUpNavHost()
        navigate { navigate(Routes.ADD_INTEGRATION) }
        navigate { navigate(Routes.integrationSetup(INTEGRATION_ID)) }
        // e.g. a notification tap (onNewIntent -> navigate) covers setup.
        navigate { navigate(Routes.AUTH_APPROVAL) }
        val before = routes()
        val setupEntry = navController.previousBackStackEntry!!
        assertEquals(Routes.INTEGRATION_SETUP, setupEntry.destination.route)

        composeRule.runOnUiThread {
            navController.advanceToIntegrationEnabled(
                setupEntry = setupEntry,
                integrationId = INTEGRATION_ID
            )
        }
        composeRule.waitForIdle()

        assertEquals(before, routes())
    }

    /**
     * Review of #919: setup reaches Complete while covered, then a
     * predictive back reveals it. The effect first runs during the preview
     * (setup not yet current, so it must no-op) and MUST run again once the
     * gesture commits and setup becomes current. Otherwise the user is left
     * on the blank Complete setup screen.
     */
    @Test
    fun `covered setup that completes advances after predictive back reveals it`() {
        setupComplete.value = false
        setUpNavHost()
        navigate { navigate(Routes.ADD_INTEGRATION) }
        navigate { navigate(Routes.integrationSetup(INTEGRATION_ID)) }
        navigate { navigate(Routes.AUTH_APPROVAL) }
        composeRule.runOnUiThread { setupComplete.value = true }
        composeRule.waitForIdle()

        predictiveBack()

        assertEquals(listOf(Routes.HOME, Routes.INTEGRATION_ENABLED), routes())
    }

    /**
     * #920: setup reaches Complete while a predictive back gesture on it is
     * in progress. Advancing then would replace the entry the gesture is
     * about to pop (the #917 crash class), so the advance must wait.
     * Robolectric does not throw on the stale pop, so pin the precondition:
     * the stack must not change mid-gesture.
     */
    @Test
    fun `setup completing mid back gesture does not advance until the gesture ends`() {
        val midGesture = completeSetupMidGesture()

        assertEquals(
            listOf(Routes.HOME, Routes.ADD_INTEGRATION, Routes.INTEGRATION_SETUP),
            midGesture
        )
    }

    @Test
    fun `setup completing mid back gesture advances once the gesture is cancelled`() {
        completeSetupMidGesture()

        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        }
        composeRule.waitForIdle()

        assertEquals(listOf(Routes.HOME, Routes.INTEGRATION_ENABLED), routes())
    }

    @Test
    fun `setup completing mid back gesture does not advance once the gesture commits`() {
        completeSetupMidGesture()

        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()

        assertEquals(listOf(Routes.HOME, Routes.ADD_INTEGRATION), routes())
    }

    private companion object {
        const val INTEGRATION_ID = "health"
        const val HALF = 0.5f
    }
}
