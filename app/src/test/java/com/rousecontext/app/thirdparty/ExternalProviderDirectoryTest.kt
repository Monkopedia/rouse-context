package com.rousecontext.app.thirdparty

import androidx.compose.ui.graphics.ImageBitmap
import com.rousecontext.app.ui.navigation.destinations.auditDetailState
import com.rousecontext.integrations.external.DiscoveredProvider
import com.rousecontext.integrations.external.ExternalIntegrationIds
import com.rousecontext.integrations.external.ExternalProviderManager
import com.rousecontext.integrations.external.ExternalProviderRecord
import com.rousecontext.integrations.external.ExternalProviderRecordStore
import com.rousecontext.integrations.external.ProviderBlocklistCheck
import com.rousecontext.integrations.external.ProviderEnvironment
import com.rousecontext.integrations.external.ProviderLinkFactory
import com.rousecontext.integrations.external.SigningIdentity
import com.rousecontext.integrations.external.ToolLimits
import com.rousecontext.notifications.audit.AuditEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ExternalProviderDirectory] over a real [ExternalProviderManager] with a
 * fake device (#851): what the picker, enable screen and cards see.
 */
class ExternalProviderDirectoryTest {

    private val recipes = "com.example.recipebox"
    private val trails = "com.example.traillog"
    private val certA = "a".repeat(64)
    private val certB = "b".repeat(64)
    private val certC = "c".repeat(64)

    private class MemoryStore : ExternalProviderRecordStore {
        val state = MutableStateFlow<List<ExternalProviderRecord>>(emptyList())
        override val records: Flow<List<ExternalProviderRecord>> = state
        override suspend fun update(
            transform: (List<ExternalProviderRecord>) -> List<ExternalProviderRecord>
        ) {
            state.value = transform(state.value)
        }
    }

    private class Device : ProviderEnvironment {
        val providers = mutableMapOf<String, DiscoveredProvider>()
        val identities = mutableMapOf<String, SigningIdentity>()

        override fun discover() = providers.values.toList()
        override fun find(packageName: String) = providers[packageName]
        override fun signingIdentity(packageName: String) = identities[packageName]
        override fun linkFactory(provider: DiscoveredProvider) =
            ProviderLinkFactory { error("not bound in these tests") }

        fun install(
            pkg: String,
            name: String,
            cert: String,
            version: Int? = 1,
            limits: List<String> = emptyList()
        ) {
            providers[pkg] = DiscoveredProvider(
                packageName = pkg,
                serviceClassName = "$pkg.Service",
                displayName = name,
                description = "$name tools.",
                declaredProtocolVersion = version,
                toolLimits = ToolLimits.parse(limits),
                capabilities = setOf("tools"),
                settingsActivity = null
            )
            identities[pkg] =
                SigningIdentity(listOf(cert), listOf(cert), hasMultipleSigners = false)
        }
    }

    private object NoAppInfo : InstalledAppInfo {
        override fun installSource(packageName: String) =
            if (packageName.endsWith("recipebox")) InstallSource.F_DROID else InstallSource.UNKNOWN
        override fun icon(packageName: String): ImageBitmap? = null
    }

    private class Harness(
        val manager: ExternalProviderManager,
        val directory: ExternalProviderDirectory,
        val device: Device,
        val blocked: MutableMap<String, String>
    )

    private fun CoroutineScope.harness(): Harness {
        val device = Device()
        val blocked = mutableMapOf<String, String>()
        val manager = ExternalProviderManager(
            store = MemoryStore(),
            environment = device,
            scope = this,
            clientVersion = "test",
            blocklist = ProviderBlocklistCheck { it in blocked }
        )
        manager.start()
        val directory = ExternalProviderDirectory(
            manager = manager,
            appInfo = NoAppInfo,
            blockReason = { blocked[it] },
            io = Dispatchers.Unconfined
        )
        return Harness(manager, directory, device, blocked)
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(10)
    }

    @Test
    fun `picker lists installed providers that are not enabled, with their condition`() =
        runBlocking {
            val h = harness()
            h.device.install(recipes, "Recipe Box", certA)
            h.device.install(trails, "Trail Log", certB, version = 99)
            h.device.install("com.example.blocked", "Bad App", certC)
            h.blocked[certC] = "Steals recipes"
            h.manager.awaitReady()

            val entries = h.directory.pickerEntries().associateBy { it.app.packageName }
            assertEquals(ThirdPartyCondition.Ready, entries.getValue(recipes).condition)
            assertEquals(InstallSource.F_DROID, entries.getValue(recipes).app.installSource)
            assertEquals(ThirdPartyCondition.NeedsUpdate, entries.getValue(trails).condition)
            assertEquals(
                ThirdPartyCondition.Blocked("Steals recipes"),
                entries.getValue("com.example.blocked").condition
            )

            h.directory.enable(recipes, shareClientName = false)
            waitFor { h.manager.allRecords.value.isNotEmpty() }
            assertTrue(h.directory.pickerEntries().none { it.app.packageName == recipes })
            coroutineContext.cancelChildren()
        }

    @Test
    fun `a blocklist entry without a reason is blocked with no reason text`() = runBlocking {
        val h = harness()
        h.device.install(recipes, "Recipe Box", certA)
        h.blocked[certA] = ""
        h.manager.awaitReady()
        assertEquals(
            ThirdPartyCondition.Blocked(null),
            h.directory.pickerEntries().single().condition
        )
        assertEquals(ThirdPartyEnableOutcome.Blocked, h.directory.enable(recipes, false))
        coroutineContext.cancelChildren()
    }

    @Test
    fun `enable details carry the cert to pin and the largest declared limit`() = runBlocking {
        val h = harness()
        h.device.install(
            recipes,
            "Recipe Box",
            certA,
            limits = listOf("*=2097152", "big=9999999999")
        )
        h.manager.awaitReady()
        val details = h.directory.enableDetails(recipes)!!
        assertEquals(listOf(certA), details.signingCerts)
        // "big" asks for more than the ceiling and is clamped to 4 MiB.
        assertEquals(4 * 1024 * 1024, details.responseLimitBytes)
        assertNull(h.directory.enableDetails("com.example.absent"))
        coroutineContext.cancelChildren()
    }

    @Test
    fun `an enabled provider carries its response cap for the health view (#844)`() = runBlocking {
        val h = harness()
        h.device.install(recipes, "Recipe Box", certA, limits = listOf("*=2097152"))
        h.device.install(trails, "Trail Log", certB)
        h.manager.awaitReady()
        h.directory.enable(recipes, shareClientName = false)
        h.directory.enable(trails, shareClientName = false)
        waitFor { h.manager.allRecords.value.size == 2 }
        assertEquals(
            2 * 1024 * 1024,
            h.directory.provider(ExternalIntegrationIds.forPackage(recipes))!!
                .responseLimitBytes
        )
        // No declaration: the default limit applies.
        assertEquals(
            ToolLimits.parse(emptyList()).defaultLimit,
            h.directory.provider(ExternalIntegrationIds.forPackage(trails))!!
                .responseLimitBytes
        )
        coroutineContext.cancelChildren()
    }

    @Test
    fun `enabled providers report needs-update, signing changes and the client-name choice`() =
        runBlocking {
            val h = harness()
            h.device.install(recipes, "Recipe Box", certA)
            h.manager.awaitReady()
            val id = ExternalIntegrationIds.forPackage(recipes)
            assertEquals(
                ThirdPartyEnableOutcome.Enabled(id),
                h.directory.enable(recipes, shareClientName = true)
            )
            waitFor { h.manager.allRecords.value.isNotEmpty() }
            val enabled = h.directory.provider(id)!!
            assertEquals(ThirdPartyCondition.Ready, enabled.condition)
            assertTrue(enabled.shareClientName)
            assertEquals("Recipe Box", h.directory.app(id)?.name)
            assertEquals("Recipe Box", h.directory.appName(id))

            // The app updates to a protocol this Rouse doesn't speak: still enabled.
            h.device.install(recipes, "Recipe Box", certA, version = 99)
            assertEquals(ThirdPartyCondition.NeedsUpdate, h.directory.provider(id)!!.condition)

            // Re-signed by another key: paused, with both fingerprints for the review.
            h.device.install(recipes, "Recipe Box", certB)
            h.manager.reconcile()
            waitFor { h.manager.allRecords.value.single().paused != null }
            assertEquals(
                ThirdPartyCondition.SigningChanged(pinnedCert = certA, currentCert = certB),
                h.directory.provider(id)!!.condition
            )

            h.directory.disable(id)
            waitFor { h.manager.allRecords.value.isEmpty() }
            assertNull(h.directory.app(id))
            // #875: its past audit rows still name it.
            assertEquals("Recipe Box", h.directory.appName(id))
            coroutineContext.cancelChildren()
        }

    @Test
    fun `a disabled provider that is still installed is named once discovery sees it`() =
        runBlocking {
            // #875: nothing enabled (e.g. disabled in an earlier process), app still installed.
            val h = harness()
            h.device.install(recipes, "Recipe Box", certA)
            h.manager.awaitReady()
            val id = ExternalIntegrationIds.forPackage(recipes)
            h.directory.pickerEntries()
            assertEquals("Recipe Box", h.directory.appName(id))
            assertEquals(ThirdPartyLabel.Named("Recipe Box"), h.directory.auditLabel(id))
            coroutineContext.cancelChildren()
        }

    @Test
    fun `the audit detail names a disabled provider that is still installed`() = runBlocking {
        // #880: disabled in an earlier process, so only discovery knows its name.
        val h = harness()
        h.device.install(recipes, "Recipe Box", certA)
        h.manager.awaitReady()
        val id = ExternalIntegrationIds.forPackage(recipes)
        val entry = AuditEntry(
            sessionId = "s",
            toolName = "search_recipes",
            provider = id,
            timestampMillis = 0L,
            durationMillis = 1L,
            success = true
        )
        val state = auditDetailState(entry, { it }, h.directory)
        assertNull(state.thirdParty)
        assertEquals(ThirdPartyLabel.Named("Recipe Box"), state.thirdPartyLabel)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `audit labels never show the id of a removed provider and skip built-ins`() {
        val directory = FakeThirdPartyDirectory()
        assertNull(directory.auditLabel("health"))
        assertEquals(ThirdPartyLabel.Removed, directory.auditLabel("ext-0123456789ab"))
    }
}
