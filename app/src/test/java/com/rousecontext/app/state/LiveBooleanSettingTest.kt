package com.rousecontext.app.state

import com.rousecontext.api.CrashReporter
import com.rousecontext.app.testing.RecordingCrashReporter
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [LiveBooleanSetting] gates MCP tool calls on a user consent toggle, so a
 * *failed* read has to produce a refusal the caller can see.
 *
 * Issue #751: it failed closed but denied by suspending forever. Preferences
 * DataStore surfaces a corrupt or unreadable file as an exception on
 * `dataStore.data`, which killed the collector before `signalReady()` ran, so
 * `awaitReady()` awaited a `CompletableDeferred` that was never completed and
 * never cancelled. `perform_notification_action`, `dismiss_notification`,
 * `get_dnd_state`, `set_dnd_state` and the direct-launch path all hung rather
 * than returning their refusal.
 *
 * The [withTimeout] in the failure tests is load-bearing: without it the
 * regression is a hung test run rather than a red assertion, and a hang reads
 * as flake. Nothing here wraps the call under test in `runCatching` or a broad
 * `catch` — that would let these tests pass on the very failure they exist to
 * catch.
 */
@RunWith(RobolectricTestRunner::class)
class LiveBooleanSettingTest {

    private lateinit var job: Job
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        job = SupervisorJob()
        scope = CoroutineScope(Dispatchers.Unconfined + job)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** A store whose backing flow fails the way a corrupt DataStore file does. */
    private fun throwingStore(): IntegrationSettingsStore = mockk {
        every { observeBoolean(any(), any(), any()) } returns
            flow { throw CorruptStoreException() }
    }

    private fun storeEmitting(value: Boolean): IntegrationSettingsStore = mockk {
        every { observeBoolean(any(), any(), any()) } returns flowOf(value)
    }

    /** A store that is still loading: no value yet, and no failure either. */
    private fun pendingStore(): IntegrationSettingsStore = mockk {
        every { observeBoolean(any(), any(), any()) } returns flow { awaitCancellation() }
    }

    /** A store whose first read fails, after which it follows [state]. */
    private fun failOnceStore(state: MutableStateFlow<Boolean>): IntegrationSettingsStore {
        val attempts = AtomicInteger(0)
        return mockk {
            every { observeBoolean(any(), any(), any()) } returns flow {
                if (attempts.incrementAndGet() == 1) throw CorruptStoreException()
                emitAll(state)
            }
        }
    }

    /**
     * A store whose read throws [failure] on every collection, optionally
     * after emitting `true` first. [reachedAttempt] completes on attempt
     * [signalAtAttempt].
     */
    private class RepeatingFailureStore(
        private val emitBeforeFailing: Boolean = false,
        private val signalAtAttempt: Int = Int.MAX_VALUE,
        private val failure: () -> Throwable = { CorruptStoreException() }
    ) {
        val attempts = AtomicInteger(0)
        val reachedAttempt = CompletableDeferred<Unit>()
        val store: IntegrationSettingsStore = mockk {
            every { observeBoolean(any(), any(), any()) } returns flow {
                if (attempts.incrementAndGet() >= signalAtAttempt) reachedAttempt.complete(Unit)
                if (emitBeforeFailing) emit(true)
                throw failure()
            }
        }
    }

    private fun setting(
        store: IntegrationSettingsStore,
        crashReporter: CrashReporter = CrashReporter.NoOp,
        // 0ms with Dispatchers.Unconfined spins the retry loop inside the
        // constructor, so 1ms is the smallest usable delay (#978).
        retryDelayMs: (Int) -> Long = { 1L }
    ): LiveBooleanSetting = LiveBooleanSetting(
        settingsStore = store,
        integrationId = "outreach",
        key = IntegrationSettingsStore.KEY_DIRECT_LAUNCH_ENABLED,
        default = false,
        appScope = scope,
        crashReporter = crashReporter,
        retryDelayMs = retryDelayMs
    )

    @Test
    fun `a read that fails once recovers and then follows later toggles`() = runBlocking<Unit> {
        // Issue #979: `Flow.catch` ended collection after the first failure,
        // so a user who re-enabled consent stayed refused until restart.
        val state = MutableStateFlow(true)
        val setting = setting(failOnceStore(state))

        withTimeout(TIMEOUT_MS) { setting.awaitReady() }
        withTimeout(TIMEOUT_MS) { setting.value.first { it } }
        assertTrue(withTimeout(TIMEOUT_MS) { setting.current() })

        state.value = false
        withTimeout(TIMEOUT_MS) { setting.value.first { !it } }
        state.value = true
        withTimeout(TIMEOUT_MS) { setting.value.first { it } }
    }

    @Test
    fun `a read that always fails is reported once, not on every retry`() = runBlocking {
        val crashReporter = RecordingCrashReporter()
        val failing = RepeatingFailureStore(signalAtAttempt = 5)
        val setting = setting(failing.store, crashReporter)

        withTimeout(TIMEOUT_MS) { failing.reachedAttempt.await() }

        assertEquals(1, crashReporter.caught.size)
        assertFalse("a failing read must keep denying", setting.value.value)
    }

    @Test
    fun `a read that loads then fails over and over is reported a bounded number of times`() =
        runBlocking {
            // Each successful value resets the failure streak, so a flapping
            // store would otherwise report on every cycle.
            val crashReporter = RecordingCrashReporter()
            val failing = RepeatingFailureStore(emitBeforeFailing = true, signalAtAttempt = 10)
            setting(failing.store, crashReporter)

            withTimeout(TIMEOUT_MS) { failing.reachedAttempt.await() }

            assertEquals(MAX_REPORTS, crashReporter.caught.size)
        }

    @Test
    fun `an upstream CancellationException is neither retried nor reported`() = runBlocking {
        // #674: a CancellationException is never a failed read, even when it
        // comes from upstream rather than from the app scope.
        val crashReporter = RecordingCrashReporter()
        val failing = RepeatingFailureStore(failure = { CancellationException("upstream") })
        setting(failing.store, crashReporter)

        delay(PENDING_MS)

        assertEquals(1, failing.attempts.get())
        assertTrue(crashReporter.caught.isEmpty())
    }

    @Test
    fun `a failed settings read is reported as a non-fatal`() = runBlocking {
        // Issue #976: the deny answer must not make the failure invisible.
        val crashReporter = RecordingCrashReporter()
        val setting = setting(throwingStore(), crashReporter)

        withTimeout(TIMEOUT_MS) { setting.awaitReady() }

        assertTrue(crashReporter.caught.single() is CorruptStoreException)
    }

    @Test
    fun `a successful settings read reports nothing`() = runBlocking {
        val crashReporter = RecordingCrashReporter()
        val setting = setting(storeEmitting(true), crashReporter)

        withTimeout(TIMEOUT_MS) { setting.awaitReady() }

        assertTrue(crashReporter.caught.isEmpty())
    }

    @Test
    fun `current returns the deny default when the settings read throws`() = runBlocking {
        val setting = setting(throwingStore())

        val allowed = withTimeout(TIMEOUT_MS) { setting.current() }

        assertFalse("a failed settings read must refuse, not allow", allowed)
    }

    @Test
    fun `awaitReadyBlocking reports ready when the settings read throws`() = runBlocking {
        val setting = setting(throwingStore())

        // The FCM wake path cannot suspend, so it takes the blocking gate. It
        // must not sit out its whole timeout on a read that has already failed.
        val ready = withContext(Dispatchers.IO) { setting.awaitReadyBlocking(TIMEOUT_MS) }

        assertTrue("a failed settings read must release the blocking gate", ready)
        assertFalse("the released value must still be the deny default", setting.value.value)
    }

    @Test
    fun `current returns the stored value once it loads`() = runBlocking {
        val setting = setting(storeEmitting(true))

        assertTrue(withTimeout(TIMEOUT_MS) { setting.current() })
    }

    @Test
    fun `current still waits while the store has not produced a value`() = runBlocking {
        // The gate exists so a tool call racing process spawn cannot read a
        // pre-load default. Releasing on a *failed* read must not turn into
        // releasing on an *unfinished* one.
        val setting = setting(pendingStore())

        assertNull(
            "current() must keep waiting while the read is still in flight",
            withTimeoutOrNull(PENDING_MS) { setting.current() }
        )
    }

    private class CorruptStoreException : IllegalStateException("unreadable preferences file")

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val PENDING_MS = 250L
        const val MAX_REPORTS = 3
    }
}
