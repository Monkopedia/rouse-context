package com.rousecontext.app.registry

import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.McpIntegration
import com.rousecontext.app.testing.RecordingCrashReporter
import com.rousecontext.mcp.core.McpServerProvider
import io.modelcontextprotocol.kotlin.sdk.server.Server
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Robolectric so the failure path can reach android.util.Log (#756).
@RunWith(RobolectricTestRunner::class)
class IntegrationProviderRegistryTest {

    private lateinit var scope: CoroutineScope
    private lateinit var job: Job

    @Before
    fun setUp() {
        job = SupervisorJob()
        scope = CoroutineScope(Dispatchers.Unconfined + job)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class FakeExternal : ExternalIntegrations {
        val ready = CompletableDeferred<Unit>()
        val ids = MutableStateFlow<Set<String>>(emptySet())
        val proxy: McpServerProvider = object : McpServerProvider {
            override val id = "ext-0123456789ab"
            override val displayName = "Recipe Box"
            override fun register(server: Server) = Unit
        }
        override val enabledIds: StateFlow<Set<String>> = ids
        override fun providerForPath(path: String): McpServerProvider? =
            proxy.takeIf { path in ids.value }
        override suspend fun awaitReady() = ready.await()
    }

    @Test
    fun `third-party providers resolve by their ext id and count as enabled`() = runBlocking {
        val external = FakeExternal().apply { ready.complete(Unit) }
        val registry = IntegrationProviderRegistry(
            listOf(fakeIntegration("health", "/health")),
            FakeStateStore(),
            scope,
            external
        )
        external.ids.value = setOf("ext-0123456789ab")
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        assertSame(external.proxy, registry.providerForPath("ext-0123456789ab"))
        assertEquals(setOf("ext-0123456789ab"), registry.enabledPaths())
    }

    @Test
    fun `the registry is not ready until the third-party providers have loaded`() = runBlocking {
        val external = FakeExternal()
        val registry = IntegrationProviderRegistry(emptyList(), FakeStateStore(), scope, external)
        assertEquals(false, registry.awaitReadyBlocking(50))
        external.ready.complete(Unit)
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
    }

    @Test
    fun `providerForPath returns null when integration disabled`() = runBlocking {
        val health = fakeIntegration("health", "/health")
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(listOf(health), store, scope)

        // Wait for the init collector to seed enabledIds.
        withTimeout(TIMEOUT_MS) { registry.enabledIds.first() }
        assertNull(registry.providerForPath("health"))
        assertEquals(emptySet<String>(), registry.enabledPaths())
    }

    @Test
    fun `providerForPath returns provider when enabled`() = runBlocking {
        val health = fakeIntegration("health", "/health")
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(listOf(health), store, scope)

        store.enabledFor("health").value = true
        withTimeout(TIMEOUT_MS) {
            registry.enabledIds.first { "health" in it }
        }

        assertSame(health.provider, registry.providerForPath("health"))
        assertEquals(setOf("health"), registry.enabledPaths())
    }

    @Test
    fun `providerForPath returns null for unknown path`() = runBlocking {
        val health = fakeIntegration("health", "/health")
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(listOf(health), store, scope)

        store.enabledFor("health").value = true
        withTimeout(TIMEOUT_MS) {
            registry.enabledIds.first { "health" in it }
        }

        assertNull(registry.providerForPath("nonexistent"))
    }

    @Test
    fun `disabling an integration removes it from enabledPaths`() = runBlocking {
        val health = fakeIntegration("health", "/health")
        val usage = fakeIntegration("usage", "/usage")
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(listOf(health, usage), store, scope)

        store.enabledFor("health").value = true
        store.enabledFor("usage").value = true
        withTimeout(TIMEOUT_MS) {
            registry.enabledIds.first { it.size == 2 }
        }
        assertEquals(setOf("health", "usage"), registry.enabledPaths())

        store.enabledFor("usage").value = false
        withTimeout(TIMEOUT_MS) {
            registry.enabledIds.first { "usage" !in it }
        }
        assertEquals(setOf("health"), registry.enabledPaths())
        assertNull(registry.providerForPath("usage"))
    }

    @Test
    fun `empty integration list does not fail`() = runBlocking {
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(emptyList(), store, scope)

        assertNull(registry.providerForPath("health"))
        assertEquals(emptySet<String>(), registry.enabledPaths())
        // No need to await — flow never launches and enabledIds stays empty.
        assertEquals(emptySet<String>(), registry.enabledIds.value)
    }

    @Test
    fun `awaitReady completes immediately when integrations list is empty`() = runBlocking {
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(emptyList(), store, scope)
        // Should not hang — empty registry is trivially ready.
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        assertTrue(
            "awaitReadyBlocking should also report ready",
            registry.awaitReadyBlocking(TIMEOUT_MS)
        )
    }

    @Test
    fun `awaitReady completes after first state-store emission with empty disk state`() =
        runBlocking {
            val health = fakeIntegration("health", "/health")
            val store = FakeStateStore()
            val registry = IntegrationProviderRegistry(listOf(health), store, scope)

            // Default FakeStateStore emits `false` immediately, which is a valid
            // first emission ("nothing enabled on disk"). awaitReady must return.
            withTimeout(TIMEOUT_MS) { registry.awaitReady() }
            assertEquals(emptySet<String>(), registry.enabledPaths())
        }

    @Test
    fun `awaitReady completes after first state-store emission with enabled state`() = runBlocking {
        val health = fakeIntegration("health", "/health")
        val store = FakeStateStore()
        store.enabledFor("health").value = true
        val registry = IntegrationProviderRegistry(listOf(health), store, scope)

        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        assertEquals(setOf("health"), registry.enabledPaths())
    }

    @Test
    fun `awaitReady is idempotent across multiple calls`() = runBlocking {
        val health = fakeIntegration("health", "/health")
        val store = FakeStateStore()
        val registry = IntegrationProviderRegistry(listOf(health), store, scope)

        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        // A second call must return immediately (already complete).
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        // And awaitReadyBlocking with a tiny timeout must also return true.
        assertTrue(registry.awaitReadyBlocking(50))
    }

    @Test
    fun `awaitReady does not complete before the first emission lands`() = runBlocking {
        // Use a slow-loading state store: its observeUserEnabled flow only emits
        // after the test signals it. This proves awaitReady actually waits for
        // the first emission rather than completing on construction.
        val health = fakeIntegration("health", "/health")
        val gate = CompletableDeferred<Unit>()
        val slowStore = SlowFakeStateStore(gate, initialEnabled = true)
        val registry = IntegrationProviderRegistry(listOf(health), slowStore, scope)

        // awaitReadyBlocking with a short timeout must report `false` while gated.
        assertEquals(false, registry.awaitReadyBlocking(50))

        // Open the gate, then awaitReady should complete and reflect enabled state.
        gate.complete(Unit)
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        assertEquals(setOf("health"), registry.enabledPaths())
    }

    @Test
    fun `a permanently failing source reads as disabled without disabling the others`() =
        runBlocking {
            // Issue #756 made a failed read release the gate with the deny
            // answer. Issue #976 scopes that answer to the failing source:
            // "usage" never loads, so it is refused, but "health" loaded fine
            // and keeps its real state.
            val registry = IntegrationProviderRegistry(
                listOf(
                    fakeIntegration("health", "/health"),
                    fakeIntegration("usage", "/usage")
                ),
                FailingStateStore(failingId = "usage"),
                scope
            )
            withTimeout(TIMEOUT_MS) { registry.awaitReady() }
            assertTrue(registry.awaitReadyBlocking(TIMEOUT_MS))
            assertEquals(setOf("health"), registry.enabledIds.value)
            assertNull(registry.providerForPath("usage"))
            assertEquals(setOf("health"), registry.enabledPaths())
        }

    @Test
    fun `a source that fails once recovers while the others keep tracking toggles`() =
        runBlocking<Unit> {
            // Issue #976: a single failed read used to end the combined flow,
            // so every built-in read as disabled until process restart and
            // later toggles were ignored.
            val health = fakeIntegration("health", "/health")
            val usage = fakeIntegration("usage", "/usage")
            val store = FlakyStateStore(failingId = "usage")
            store.enabledFor("health").value = true
            store.enabledFor("usage").value = true
            val registry = IntegrationProviderRegistry(
                listOf(health, usage),
                store,
                scope,
                retryDelayMs = { 0L }
            )

            // While "usage" is failing it reads as disabled; "health" is real.
            withTimeout(TIMEOUT_MS) { registry.awaitReady() }
            withTimeout(TIMEOUT_MS) { registry.enabledIds.first { it == setOf("health") } }
            assertNull(registry.providerForPath("usage"))

            // A healthy integration's toggles still land after the failure.
            store.enabledFor("health").value = false
            withTimeout(TIMEOUT_MS) { registry.enabledIds.first { it.isEmpty() } }
            store.enabledFor("health").value = true
            withTimeout(TIMEOUT_MS) { registry.enabledIds.first { it == setOf("health") } }

            // The failed source recovers on its next successful read...
            store.recover.complete(Unit)
            withTimeout(TIMEOUT_MS) {
                registry.enabledIds.first { it == setOf("health", "usage") }
            }
            assertSame(usage.provider, registry.providerForPath("usage"))

            // ...and then tracks its own toggles again.
            store.enabledFor("usage").value = false
            withTimeout(TIMEOUT_MS) { registry.enabledIds.first { it == setOf("health") } }
        }

    @Test
    fun `a failed read is reported once per failure streak as a non-fatal`() = runBlocking {
        val crashReporter = RecordingCrashReporter()
        val store = FlakyStateStore(failingId = "usage")
        store.enabledFor("usage").value = true
        val registry = IntegrationProviderRegistry(
            listOf(fakeIntegration("usage", "/usage")),
            store,
            scope,
            crashReporter = crashReporter,
            retryDelayMs = { 0L }
        )
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        assertEquals(1, crashReporter.caught.size)
        assertEquals("state store unreadable", crashReporter.caught.single().message)

        store.recover.complete(Unit)
        withTimeout(TIMEOUT_MS) { registry.enabledIds.first { "usage" in it } }
        assertEquals(1, crashReporter.caught.size)
    }

    @Test
    fun `cancelling the app scope stops retrying a failing source`() = runBlocking {
        // Cancellation must propagate out of the retry loop (#674): once the
        // scope is gone, nothing re-collects the failing source.
        val crashReporter = RecordingCrashReporter()
        val store = FailingStateStore(failingId = "usage")
        val registry = IntegrationProviderRegistry(
            listOf(fakeIntegration("usage", "/usage")),
            store,
            scope,
            crashReporter = crashReporter,
            retryDelayMs = { RETRY_DELAY_MS }
        )
        withTimeout(TIMEOUT_MS) { registry.awaitReady() }
        scope.cancel()
        val attemptsAtCancel = store.attempts.get()
        delay(RETRY_DELAY_MS * 5)
        assertEquals(attemptsAtCancel, store.attempts.get())
        assertTrue(
            "cancellation must not be reported as a failure",
            crashReporter.caught.none { it is CancellationException }
        )
    }

    @Test
    fun `a source that always fails is reported once, not on every retry`() = runBlocking {
        // A retry delay of 0 with Dispatchers.Unconfined spins the retry loop
        // inside the constructor, so 1ms is the smallest usable delay.
        val crashReporter = RecordingCrashReporter()
        val store = RepeatingFailureStore(failingId = "usage", signalAtAttempt = 5)
        IntegrationProviderRegistry(
            listOf(fakeIntegration("usage", "/usage")),
            store,
            scope,
            crashReporter = crashReporter,
            retryDelayMs = { 1L }
        )
        withTimeout(TIMEOUT_MS) { store.reachedAttempt.await() }
        assertEquals(1, crashReporter.caught.size)
    }

    @Test
    fun `a source that throws CancellationException itself is neither retried nor reported`() =
        runBlocking {
            // #674: a CancellationException is never a failed read, even when
            // it comes from upstream rather than from the app scope.
            val crashReporter = RecordingCrashReporter()
            val store = RepeatingFailureStore(
                failingId = "usage",
                failure = { CancellationException("upstream cancelled") }
            )
            IntegrationProviderRegistry(
                listOf(fakeIntegration("usage", "/usage")),
                store,
                scope,
                crashReporter = crashReporter,
                retryDelayMs = { 1L }
            )
            delay(RETRY_DELAY_MS * 5)
            assertEquals(1, store.attempts.get())
            assertTrue(crashReporter.caught.isEmpty())
        }

    @Test
    fun `a source that loads then fails over and over is reported a bounded number of times`() =
        runBlocking {
            // Each successful value resets the failure streak, so a flapping
            // source would otherwise report on every cycle.
            val crashReporter = RecordingCrashReporter()
            val store = RepeatingFailureStore(
                failingId = "usage",
                emitBeforeFailing = true,
                signalAtAttempt = 10
            )
            IntegrationProviderRegistry(
                listOf(fakeIntegration("usage", "/usage")),
                store,
                scope,
                crashReporter = crashReporter,
                retryDelayMs = { 1L }
            )
            withTimeout(TIMEOUT_MS) { store.reachedAttempt.await() }
            assertEquals(MAX_REPORTS_PER_SOURCE, crashReporter.caught.size)
        }

    /**
     * [failingId]'s read throws [failure] on every collection, optionally after
     * emitting `true` first. [reachedAttempt] completes on attempt [signalAtAttempt].
     */
    private class RepeatingFailureStore(
        private val failingId: String,
        private val emitBeforeFailing: Boolean = false,
        private val signalAtAttempt: Int = Int.MAX_VALUE,
        private val failure: () -> Throwable = { IllegalStateException("state store unreadable") }
    ) : IntegrationStateStore {
        val attempts = AtomicInteger(0)
        val reachedAttempt = CompletableDeferred<Unit>()
        override suspend fun isUserEnabled(integrationId: String): Boolean = true
        override suspend fun setUserEnabled(integrationId: String, enabled: Boolean) = Unit
        override fun observeUserEnabled(integrationId: String): Flow<Boolean> = flow {
            if (integrationId == failingId) {
                if (attempts.incrementAndGet() >= signalAtAttempt) reachedAttempt.complete(Unit)
                if (emitBeforeFailing) emit(true)
                throw failure()
            }
            emit(true)
        }
        override suspend fun wasEverEnabled(integrationId: String): Boolean = true
        override fun observeEverEnabled(integrationId: String): Flow<Boolean> = flow {
            emit(true)
        }
        override fun observeChanges(): Flow<Unit> = flow { emit(Unit) }
    }

    /** Every integration reads as enabled except [failingId], whose read always throws. */
    private class FailingStateStore(private val failingId: String) : IntegrationStateStore {
        val attempts = AtomicInteger(0)
        override suspend fun isUserEnabled(integrationId: String): Boolean = true
        override suspend fun setUserEnabled(integrationId: String, enabled: Boolean) = Unit
        override fun observeUserEnabled(integrationId: String): Flow<Boolean> = flow {
            if (integrationId == failingId) {
                attempts.incrementAndGet()
                error("state store unreadable")
            }
            emit(true)
        }
        override suspend fun wasEverEnabled(integrationId: String): Boolean = true
        override fun observeEverEnabled(integrationId: String): Flow<Boolean> = flow {
            emit(true)
        }
        override fun observeChanges(): Flow<Unit> = flow { emit(Unit) }
    }

    /**
     * Backed by [FakeStateStore], except [failingId]'s first read throws and
     * every later read waits for [recover] before reading normally.
     */
    private class FlakyStateStore(
        private val failingId: String,
        private val delegate: FakeStateStore = FakeStateStore()
    ) : IntegrationStateStore by delegate {
        val recover = CompletableDeferred<Unit>()
        private val failed = AtomicBoolean(false)

        fun enabledFor(id: String): MutableStateFlow<Boolean> = delegate.enabledFor(id)

        override fun observeUserEnabled(integrationId: String): Flow<Boolean> {
            if (integrationId != failingId) return delegate.observeUserEnabled(integrationId)
            return flow {
                if (failed.compareAndSet(false, true)) error("state store unreadable")
                recover.await()
                emitAll(delegate.observeUserEnabled(integrationId))
            }
        }
    }

    /** State store whose [observeUserEnabled] flow emits only after [gate] completes. */
    private class SlowFakeStateStore(
        private val gate: CompletableDeferred<Unit>,
        private val initialEnabled: Boolean
    ) : IntegrationStateStore {
        override suspend fun isUserEnabled(integrationId: String): Boolean = initialEnabled
        override suspend fun setUserEnabled(integrationId: String, enabled: Boolean) = Unit
        override fun observeUserEnabled(integrationId: String): Flow<Boolean> = flow {
            gate.await()
            emit(initialEnabled)
        }
        override suspend fun wasEverEnabled(integrationId: String): Boolean = initialEnabled
        override fun observeEverEnabled(integrationId: String): Flow<Boolean> = flow {
            emit(initialEnabled)
        }
        override fun observeChanges(): Flow<Unit> = flow { emit(Unit) }
    }

    private fun fakeIntegration(integrationId: String, integrationPath: String): McpIntegration =
        object : McpIntegration {
            override val id = integrationId
            override val displayName = integrationId
            override val description = ""
            override val path = integrationPath
            override val onboardingRoute = "setup"
            override val settingsRoute = "settings"
            override val provider: McpServerProvider = object : McpServerProvider {
                override val id = integrationId
                override val displayName = integrationId
                override fun register(server: Server) = Unit
            }

            override suspend fun isAvailable(): Boolean = true
        }

    private class FakeStateStore : IntegrationStateStore {
        private val enabled = mutableMapOf<String, MutableStateFlow<Boolean>>()
        private val ever = mutableMapOf<String, MutableStateFlow<Boolean>>()

        fun enabledFor(id: String): MutableStateFlow<Boolean> =
            enabled.getOrPut(id) { MutableStateFlow(false) }

        private fun everFor(id: String): MutableStateFlow<Boolean> =
            ever.getOrPut(id) { MutableStateFlow(false) }

        override suspend fun isUserEnabled(integrationId: String): Boolean =
            enabledFor(integrationId).value

        override suspend fun setUserEnabled(integrationId: String, enabled: Boolean) {
            if (enabled) everFor(integrationId).value = true
            enabledFor(integrationId).value = enabled
        }

        override fun observeUserEnabled(integrationId: String): Flow<Boolean> =
            enabledFor(integrationId)

        override suspend fun wasEverEnabled(integrationId: String): Boolean =
            everFor(integrationId).value

        override fun observeEverEnabled(integrationId: String): Flow<Boolean> =
            everFor(integrationId)

        override fun observeChanges(): Flow<Unit> = enabledFor("__any__").map { }
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L
        private const val RETRY_DELAY_MS = 20L

        /** Mirrors the registry's per-source, per-process report cap. */
        private const val MAX_REPORTS_PER_SOURCE = 3
    }
}
