package com.rousecontext.integrations.external

import com.rousecontext.provider.McpProviderContract
import com.rousecontext.tunnel.BlockedProviderCert
import com.rousecontext.tunnel.FileProviderBlocklistStore
import com.rousecontext.tunnel.ProviderBlocklist
import com.rousecontext.tunnel.ProviderBlocklistFetcher
import com.rousecontext.tunnel.ProviderBlocklistResponse
import com.rousecontext.tunnel.RelayApiResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class ExternalProviderManagerTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val temp = TemporaryFolder()

    private val pkg = "com.example.recipes"
    private val id = ExternalIntegrationIds.forPackage(pkg)
    private val certA = "a".repeat(64)
    private val certB = "b".repeat(64)

    private class MemoryStore : ExternalProviderRecordStore {
        val state = MutableStateFlow<List<ExternalProviderRecord>>(emptyList())
        override val records: Flow<List<ExternalProviderRecord>> = state
        override suspend fun update(
            transform: (List<ExternalProviderRecord>) -> List<ExternalProviderRecord>
        ) {
            state.value = transform(state.value)
        }
    }

    private inner class FakeEnvironment(private val links: ProviderLinkFactory) :
        ProviderEnvironment {
        var installed = true
        var declaredVersion: Int? = 1
        var identity = SigningIdentity(listOf(certA), listOf(certA), hasMultipleSigners = false)

        private fun provider() = DiscoveredProvider(
            packageName = pkg,
            serviceClassName = "$pkg.Service",
            displayName = "Recipe Box",
            description = "",
            declaredProtocolVersion = declaredVersion,
            toolLimits = ToolLimits.DEFAULT,
            capabilities = setOf("tools"),
            settingsActivity = null
        )

        override fun discover() = if (installed) listOf(provider()) else emptyList()
        override fun find(packageName: String) = if (installed &&
            packageName == pkg
        ) {
            provider()
        } else {
            null
        }
        override fun signingIdentity(packageName: String) =
            if (installed && packageName == pkg) identity else null
        override fun linkFactory(provider: DiscoveredProvider) = links
    }

    private class Harness(
        val manager: ExternalProviderManager,
        val store: MemoryStore,
        val env: ExternalProviderManagerTest.FakeEnvironment,
        val provider: FakeProvider,
        val removed: MutableList<String>
    )

    private fun CoroutineScope.harness(
        blocked: Set<String> = emptySet(),
        blocklist: ProviderBlocklistCheck = ProviderBlocklistCheck { it in blocked }
    ): Harness {
        val provider = FakeProvider(this)
        val env = FakeEnvironment(provider)
        val store = MemoryStore()
        val removed = CopyOnWriteArrayList<String>()
        val manager = ExternalProviderManager(
            store = store,
            environment = env,
            scope = this,
            clientVersion = "test",
            blocklist = blocklist,
            onRemoved = { removed += it }
        )
        manager.start()
        return Harness(manager, store, env, provider, removed)
    }

    private suspend fun Harness.call(): String {
        val connection = manager.connectionFor(id) ?: error("not enabled")
        val result = connection.callTool(
            "echo",
            JsonObject(mapOf("text" to JsonPrimitive("hi"))),
            JsonObject(emptyMap())
        )
        return (result.content.single() as TextContent).text
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(10)
    }

    @Test
    fun `the release bind permission is the contract constant`() {
        assertEquals(
            McpProviderContract.PERMISSION_BIND_MCP_PROVIDER,
            AndroidProviderEnvironment.bindPermissionFor("com.rousecontext")
        )
        assertEquals(
            "com.rousecontext.debug.permission.BIND_MCP_PROVIDER",
            AndroidProviderEnvironment.bindPermissionFor("com.rousecontext.debug")
        )
    }

    @Test
    fun `enabling pins the certificate and exposes the integration`() = runBlocking {
        val h = harness()
        h.manager.awaitReady()
        assertEquals(ExternalProviderManager.EnableResult.Enabled(id), h.manager.enable(pkg))
        waitFor { id in h.manager.enabledIds.value }
        assertNotNull(h.manager.providerForPath(id))
        assertEquals(certA, h.store.state.value.single().pinnedCert)
        assertEquals("hi", h.call())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a blocked provider cannot be enabled`() = runBlocking {
        val h = harness(blocked = setOf(certA))
        assertEquals(ExternalProviderManager.EnableResult.Blocked, h.manager.enable(pkg))
        assertTrue(h.store.state.value.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a provider declaring an unsupported version cannot be enabled`() = runBlocking {
        val h = harness()
        h.env.declaredVersion = 2
        assertEquals(
            ExternalProviderManager.EnableResult.UnsupportedVersion(2),
            h.manager.enable(pkg)
        )
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a provider blocked after enabling is refused but stays enabled`() = runBlocking {
        val blocked = mutableSetOf<String>()
        val h = harness(blocked = blocked)
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        assertEquals("hi", h.call())
        blocked += certA
        try {
            h.call()
            fail("blocked")
        } catch (e: ProviderException.Blocked) {
            assertTrue(e.message!!.contains("Recipe Box has been blocked"))
        }
        assertTrue(id in h.manager.enabledIds.value)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a signing change pauses the provider and kills its integration`() = runBlocking {
        val h = harness()
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        h.env.identity = SigningIdentity(listOf(certB), listOf(certB), hasMultipleSigners = false)
        try {
            h.call()
            fail("re-signed")
        } catch (e: ProviderException.SigningChanged) {
            assertTrue(e.message!!.contains("paused"))
        }
        waitFor { id !in h.manager.enabledIds.value }
        assertNull(h.manager.providerForPath(id))
        assertEquals(PauseReason.SIGNING_CHANGED, h.store.state.value.single().paused)

        // Re-adding re-pins to the new certificate.
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        assertEquals(certB, h.store.state.value.single().pinnedCert)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a proven key rotation from the pinned certificate is the same provider`() = runBlocking {
        val h = harness()
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        h.env.identity =
            SigningIdentity(listOf(certB), listOf(certA, certB), hasMultipleSigners = false)
        h.manager.reconcile()
        assertNull(h.store.state.value.single().paused)
        assertEquals("hi", h.call())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `reconcile pauses a re-signed provider found at startup`() = runBlocking {
        val h = harness()
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        h.env.identity = SigningIdentity(listOf(certB), listOf(certB), hasMultipleSigners = false)
        h.manager.reconcile()
        waitFor { id !in h.manager.enabledIds.value }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `uninstalling removes the integration and reports it`() = runBlocking {
        val h = harness()
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        h.env.installed = false
        h.manager.reconcile()
        waitFor { id !in h.manager.enabledIds.value }
        assertTrue(h.store.state.value.isEmpty())
        assertEquals(listOf(id), h.removed)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a record left by an uninstall while Rouse was not running is removed at startup`() =
        runBlocking {
            val provider = FakeProvider(this)
            val env = FakeEnvironment(provider).apply { installed = false }
            val store = MemoryStore()
            store.state.value = listOf(ExternalProviderRecord(pkg, id, "Recipe Box", certA))
            val manager = ExternalProviderManager(store, env, this, "test")
            manager.start()
            manager.awaitReady()
            waitFor { store.state.value.isEmpty() }
            assertTrue(manager.enabledIds.value.isEmpty())
            coroutineContext.cancelChildren()
        }

    @Test
    fun `an id already held by another package is refused, not shadowed`() = runBlocking {
        val h = harness()
        h.manager.awaitReady()
        // Simulate a 48-bit hash collision: another package already holds `id`.
        h.store.state.value = listOf(ExternalProviderRecord("com.other.app", id, "Other", certB))
        assertEquals(
            ExternalProviderManager.EnableResult.IdCollision(id, "com.other.app"),
            h.manager.enable(pkg)
        )
        assertEquals(listOf("com.other.app"), h.store.state.value.map { it.packageName })
        coroutineContext.cancelChildren()
    }

    /** The real relay blocklist (#854), fed by a fake relay response. */
    private class RelayList(dir: File) {
        val entries = MutableStateFlow<List<BlockedProviderCert>>(emptyList())
        private var version = 0
        val blocklist = ProviderBlocklist(
            fetcher = object : ProviderBlocklistFetcher {
                override suspend fun fetchProviderBlocklist() = RelayApiResult.Success(
                    ProviderBlocklistResponse(version = "v${++version}", entries = entries.value)
                )
            },
            store = FileProviderBlocklistStore(File(dir, "blocklist.json"))
        )
        val check = ProviderBlocklistCheck { blocklist.isBlocked(it) }
    }

    @Test
    fun `a provider on the real relay blocklist cannot be enabled`() = runBlocking {
        val relay = RelayList(temp.newFolder())
        relay.entries.value = listOf(BlockedProviderCert(certA.uppercase(), "malware"))
        relay.blocklist.refresh()
        val h = harness(blocklist = relay.check)
        assertEquals(ExternalProviderManager.EnableResult.Blocked, h.manager.enable(pkg))
        assertTrue(h.store.state.value.isEmpty())
        assertEquals(0, h.provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a provider added to the real relay blocklist after enabling is not bound`() = runBlocking {
        val relay = RelayList(temp.newFolder())
        relay.blocklist.refresh() // empty list
        val h = harness(blocklist = relay.check)
        h.manager.enable(pkg)
        waitFor { id in h.manager.enabledIds.value }
        assertEquals("hi", h.call())
        assertEquals(1, h.provider.opens.get())

        relay.entries.value = listOf(BlockedProviderCert(certA, "compromised key"))
        relay.blocklist.refresh()
        h.manager.connectionFor(id)!!.disconnect()
        try {
            h.call()
            fail("blocked")
        } catch (e: ProviderException.Blocked) {
            assertTrue(e.message!!.contains("Recipe Box has been blocked"))
        }
        assertEquals("never bound again", 1, h.provider.opens.get())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `records survive a round trip and a corrupt value reads as empty`() {
        val record =
            ExternalProviderRecord(pkg, id, "Recipe Box", certA, PauseReason.SIGNING_CHANGED, true)
        assertEquals(
            listOf(record),
            ExternalProviderRecord.decodeList(ExternalProviderRecord.encodeList(listOf(record)))
        )
        assertTrue(ExternalProviderRecord.decodeList("{not json").isEmpty())
    }
}
