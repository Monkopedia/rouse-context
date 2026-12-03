package com.rousecontext.app.ui.viewmodels

import android.app.Application
import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.app.cert.LazyWebSocketFactory
import com.rousecontext.app.state.DeviceRegistrationStatus
import com.rousecontext.app.testing.MainDispatcherRule
import com.rousecontext.mcp.core.McpServerProvider
import com.rousecontext.tunnel.CertProvisioningFlow
import com.rousecontext.tunnel.CertProvisioningResult
import com.rousecontext.tunnel.CertificateStore
import com.rousecontext.tunnel.DeviceCredential
import com.rousecontext.tunnel.RelayApiClient
import com.rousecontext.tunnel.RelayApiResult
import com.rousecontext.tunnel.UpdateSecretsResponse
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Setting up a third-party provider's integration (#851): it was enabled on
 * its enable screen, so setup must not touch the built-in state store, and
 * its id must ride along on the secret push even before the manager's
 * [ExternalIntegrations.enabledIds] has caught up with the new record.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class IntegrationSetupThirdPartyTest {

    private val testDispatcher = StandardTestDispatcher()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(testDispatcher)

    private val extId = "ext-0123456789ab"

    /** The manager right after enable() returned: the record is saved, the set not yet updated. */
    private class LaggingExternal(ids: Set<String>) : ExternalIntegrations {
        override val enabledIds: StateFlow<Set<String>> = MutableStateFlow(ids)
        override fun providerForPath(path: String): McpServerProvider? = null
        override suspend fun awaitReady() = Unit
    }

    private class Run(val stateStore: IntegrationStateStore, val pushed: List<String>)

    private fun kotlinx.coroutines.test.TestScope.setUpThirdParty(): Run {
        val stateStore = mockk<IntegrationStateStore>(relaxed = true) {
            coEvery { isUserEnabled(any()) } returns false
            coEvery { isUserEnabled("health") } returns true
        }
        val pushed = slot<List<String>>()
        val relayApiClient = mockk<RelayApiClient> {
            coEvery { updateSecrets(any(), capture(pushed)) } returns
                RelayApiResult.Success(
                    UpdateSecretsResponse(
                        success = true,
                        secrets = mapOf("health" to "a-health", extId to "b-$extId")
                    )
                )
        }
        val certStore = mockk<CertificateStore> {
            coEvery { getSubdomain() } returns "cool-penguin"
            coEvery { getIntegrationSecrets() } returns emptyMap()
            coEvery { storeIntegrationSecrets(any()) } just Runs
        }
        val vm = IntegrationSetupViewModel(
            stateStore = stateStore,
            certProvisioningFlow = mockk<CertProvisioningFlow> {
                coEvery { execute(any<DeviceCredential>()) } returns
                    CertProvisioningResult.AlreadyProvisioned
            },
            lazyWebSocketFactory = mockk<LazyWebSocketFactory>(relaxed = true),
            registrationStatus = DeviceRegistrationStatus(initiallyRegistered = true),
            relayApiClient = relayApiClient,
            certStore = certStore,
            integrationIds = listOf("health", "usage"),
            credentialProvider = { DeviceCredential.Firebase("token") },
            externalIntegrations = LaggingExternal(setOf("ext-ffffffffffff"))
        )

        vm.startSetup(extId)
        advanceUntilIdle()
        assertEquals(IntegrationSetupState.Complete, vm.state.value)
        return Run(stateStore, pushed.captured)
    }

    @Test
    fun `a third-party id is not written to the built-in state store`() = runTest(testDispatcher) {
        val run = setUpThirdParty()
        coVerify(exactly = 0) { run.stateStore.setUserEnabled(any(), any()) }
    }

    @Test
    fun `a third-party id is pushed even before the enabled set catches up`() =
        runTest(testDispatcher) {
            val run = setUpThirdParty()
            assertEquals(listOf("health", extId, "ext-ffffffffffff"), run.pushed)
        }
}
