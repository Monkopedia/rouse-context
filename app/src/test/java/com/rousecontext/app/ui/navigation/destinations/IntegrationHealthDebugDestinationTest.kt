package com.rousecontext.app.ui.navigation.destinations

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.rousecontext.app.ui.navigation.Routes
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The integration-health debug route exists only in debug builds (#844). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = com.rousecontext.app.TestApplication::class)
class IntegrationHealthDebugDestinationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun graphWith(enabled: Boolean): NavHostController {
        lateinit var nav: NavHostController
        composeRule.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "start") {
                composable("start") {}
                integrationHealthDebugDestination(nav, enabled = enabled)
            }
        }
        composeRule.waitForIdle()
        return nav
    }

    @Test
    fun `a release build has no debug route to navigate to`() {
        val nav = graphWith(enabled = false)
        assertNull(nav.graph.findNode(Routes.INTEGRATION_HEALTH_DEBUG))
    }

    @Test
    fun `a debug build registers the route`() {
        val nav = graphWith(enabled = true)
        assertNotNull(nav.graph.findNode(Routes.INTEGRATION_HEALTH_DEBUG))
    }
}
