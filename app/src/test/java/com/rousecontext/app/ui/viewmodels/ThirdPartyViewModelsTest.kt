package com.rousecontext.app.ui.viewmodels

import app.cash.turbine.test
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.app.McpUrlProvider
import com.rousecontext.app.testing.MainDispatcherRule
import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory
import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory.Companion.RECIPE_ID
import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory.Companion.recipeBox
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyEnableDetails
import com.rousecontext.app.thirdparty.ThirdPartyEnableOutcome
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.thirdparty.ThirdPartyPickerEntry
import com.rousecontext.app.thirdparty.ThirdPartyProvider
import com.rousecontext.app.thirdparty.auditLabel
import com.rousecontext.app.ui.screens.ThirdPartyEnableError
import com.rousecontext.app.ui.screens.ThirdPartyEnableUiState
import com.rousecontext.mcp.core.TokenStore
import com.rousecontext.notifications.audit.AuditDao
import com.rousecontext.notifications.audit.AuditEntry
import com.rousecontext.tunnel.CertificateStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The third-party provider paths through the app's view models (#851). */
@OptIn(ExperimentalCoroutinesApi::class)
class ThirdPartyViewModelsTest {

    private val testDispatcher = StandardTestDispatcher()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(testDispatcher)

    private val details = ThirdPartyEnableDetails(
        app = recipeBox,
        description = "Search your saved recipes.",
        signingCerts = listOf("a".repeat(64)),
        responseLimitBytes = 2 * 1024 * 1024,
        condition = ThirdPartyCondition.Ready
    )

    private val enabledRecipeBox = ThirdPartyProvider(
        integrationId = RECIPE_ID,
        app = recipeBox,
        condition = ThirdPartyCondition.Ready,
        shareClientName = false
    )

    @Test
    fun `the picker lists the directory's providers`() = runTest(testDispatcher) {
        val entry = ThirdPartyPickerEntry(recipeBox, "Search.", ThirdPartyCondition.NeedsUpdate)
        val vm = AddIntegrationViewModel(
            integrations = emptyList(),
            stateStore = mockk(relaxed = true),
            tokenStore = mockk(relaxed = true),
            thirdParty = FakeThirdPartyDirectory(picker = listOf(entry))
        )
        vm.thirdPartyEntries.test {
            assertEquals(emptyList<ThirdPartyPickerEntry>(), awaitItem())
            assertEquals(listOf(entry), awaitItem())
        }
    }

    @Test
    fun `enabling passes the client-name choice and reports the new integration`() =
        runTest(testDispatcher) {
            val directory = FakeThirdPartyDirectory(
                details = mapOf(recipeBox.packageName to details),
                enableOutcome = ThirdPartyEnableOutcome.Enabled(RECIPE_ID)
            )
            val vm = ThirdPartyEnableViewModel(directory)
            vm.load(recipeBox.packageName)
            advanceUntilIdle()
            val loaded = vm.state.value as ThirdPartyEnableUiState.Loaded
            assertEquals(false, loaded.shareClientName)

            vm.setShareClientName(true)
            vm.enable()
            advanceUntilIdle()
            assertEquals(listOf(recipeBox.packageName to true), directory.enableCalls)
            assertEquals(RECIPE_ID, vm.enabledIntegrationId.value)
        }

    @Test
    fun `a refused enable stays on the screen with the reason`() = runTest(testDispatcher) {
        val directory = FakeThirdPartyDirectory(
            details = mapOf(recipeBox.packageName to details),
            enableOutcome = ThirdPartyEnableOutcome.Blocked
        )
        val vm = ThirdPartyEnableViewModel(directory)
        vm.load(recipeBox.packageName)
        advanceUntilIdle()
        vm.enable()
        advanceUntilIdle()
        val state = vm.state.value as ThirdPartyEnableUiState.Loaded
        assertEquals(ThirdPartyEnableError.BLOCKED, state.error)
        assertEquals(false, state.enabling)
        assertNull(vm.enabledIntegrationId.value)
    }

    @Test
    fun `an unknown package shows not found`() = runTest(testDispatcher) {
        val vm = ThirdPartyEnableViewModel(FakeThirdPartyDirectory())
        vm.load("com.example.absent")
        advanceUntilIdle()
        assertEquals(ThirdPartyEnableUiState.NotFound, vm.state.value)
    }

    private fun manageViewModel(
        directory: FakeThirdPartyDirectory,
        stateStore: IntegrationStateStore = mockk(relaxed = true)
    ): IntegrationManageViewModel {
        val tokenStore = mockk<TokenStore> {
            every { tokensFlow(any()) } returns flowOf(emptyList())
        }
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(emptyList())
        }
        val urlProvider = McpUrlProvider(
            mockk<CertificateStore> {
                coEvery { getSubdomain() } returns "test-device"
                coEvery { getSecretForIntegration(any()) } returns "secret"
            },
            "rousecontext.com"
        )
        return IntegrationManageViewModel(
            integrations = emptyList(),
            stateStore = stateStore,
            tokenStore = tokenStore,
            auditDao = auditDao,
            urlProvider = urlProvider,
            thirdParty = directory
        )
    }

    @Test
    fun `the manage page loads a provider and toggles its client-name sharing`() =
        runTest(testDispatcher) {
            val directory = FakeThirdPartyDirectory(providers = listOf(enabledRecipeBox))
            val vm = manageViewModel(directory)
            vm.loadIntegration(RECIPE_ID)
            vm.state.test {
                awaitItem()
                val loaded = awaitItem()
                assertEquals("Recipe Box", loaded.integrationName)
                assertEquals(enabledRecipeBox, loaded.thirdParty)
                vm.setShareClientName(true)
                assertTrue(awaitItem().thirdParty!!.shareClientName)
            }
            assertEquals(listOf(RECIPE_ID to true), directory.shareCalls)
        }

    @Test
    fun `disabling a provider removes it through the directory, not the built-in store`() =
        runTest(testDispatcher) {
            val directory = FakeThirdPartyDirectory(providers = listOf(enabledRecipeBox))
            val stateStore = mockk<IntegrationStateStore>(relaxed = true)
            val vm = manageViewModel(directory, stateStore)
            vm.loadIntegration(RECIPE_ID)
            vm.disable()
            advanceUntilIdle()
            assertEquals(listOf(RECIPE_ID), directory.disabled)
            coVerify(exactly = 0) { stateStore.setUserEnabled(any(), any()) }
        }

    @Test
    fun `audit rows name the provider without its install source`() {
        val directory = FakeThirdPartyDirectory(providers = listOf(enabledRecipeBox))
        fun entry(provider: String) = AuditEntry(
            sessionId = "s",
            toolName = "search_recipes",
            provider = provider,
            timestampMillis = 0L,
            durationMillis = 1L,
            success = true
        )
        val thirdParty = AuditHistoryViewModel.toHistoryEntry(
            entry(RECIPE_ID),
            thirdPartyLabel = directory::auditLabel
        )
        val builtIn = AuditHistoryViewModel.toHistoryEntry(
            entry("health"),
            thirdPartyLabel = directory::auditLabel
        )
        assertEquals(ThirdPartyLabel.Named("Recipe Box"), thirdParty.thirdPartyApp)
        assertNull(builtIn.thirdPartyApp)
    }
}
