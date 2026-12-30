package com.rousecontext.app.ui.navigation.destinations

import android.app.Application
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.api.McpIntegration
import com.rousecontext.app.McpUrlProvider
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.ui.navigation.LocalNavBarController
import com.rousecontext.app.ui.navigation.NavBarControllerImpl
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.theme.RouseContextTheme
import com.rousecontext.mcp.core.McpSession
import com.rousecontext.mcp.core.PendingAuthRequest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/**
 * #1000: the copy button on the integration-enabled screen must put the
 * Ready URL on the system clipboard. Android 13+ shows its own copy
 * confirmation, so the app's Toast appears only below API 33.
 *
 * Drives the real [integrationEnabledDestination] inside a NavHost so the
 * wiring in the destination (not just the screen) is under test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class IntegrationEnabledCopyUrlTest {

    @get:org.junit.Rule
    val composeRule = createComposeRule()

    private val application: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        stopKoin()
    }

    private fun start() {
        val urlProvider = mockk<McpUrlProvider> {
            coEvery { buildUrl(INTEGRATION_ID) } returns URL
        }
        val mcpSession = mockk<McpSession> {
            every { authorizationCodeManager.pendingRequestsFlow } returns
                MutableStateFlow<List<PendingAuthRequest>>(emptyList())
        }
        startKoin {
            modules(
                module {
                    single { urlProvider }
                    single<List<McpIntegration>> { emptyList() }
                    single<ThirdPartyDirectory> { ThirdPartyDirectory.None }
                    single { mcpSession }
                }
            )
        }
        composeRule.setContent {
            RouseContextTheme(darkTheme = true) {
                CompositionLocalProvider(LocalNavBarController provides NavBarControllerImpl()) {
                    val navController = rememberNavController()
                    NavHost(
                        navController = navController,
                        startDestination = Routes.integrationEnabled(INTEGRATION_ID)
                    ) {
                        integrationEnabledDestination(navController)
                    }
                }
            }
        }
        composeRule.onNodeWithText(URL).assertExists()
    }

    private fun primaryClip() = application
        .getSystemService(ClipboardManager::class.java)
        .primaryClip

    private fun clipboardText(): String? = primaryClip()?.getItemAt(0)?.text?.toString()

    // The URL embeds the per-integration secret, so it must stay out of the
    // Android 13+ clipboard preview.
    private fun clipIsSensitive(): Boolean =
        primaryClip()?.description?.extras?.getBoolean(IS_SENSITIVE_KEY) == true

    @Test
    @Config(sdk = [33])
    fun `copy button puts the URL on the clipboard without an app toast on API 33`() {
        start()

        composeRule.onNodeWithContentDescription("Copy URL").performClick()
        composeRule.waitForIdle()

        assertEquals(URL, clipboardText())
        assertTrue(clipIsSensitive())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    @Config(sdk = [28])
    fun `copy button puts the URL on the clipboard and shows a toast below API 33`() {
        start()

        composeRule.onNodeWithContentDescription("Copy URL").performClick()
        composeRule.waitForIdle()

        assertEquals(URL, clipboardText())
        assertTrue(clipIsSensitive())
        assertEquals("URL copied", ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
    }

    private companion object {
        const val INTEGRATION_ID = "health"
        const val IS_SENSITIVE_KEY = "android.content.extra.IS_SENSITIVE"
        const val URL = "https://brave-health.abc123.rousecontext.com/mcp"
    }
}
