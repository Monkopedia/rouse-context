package com.rousecontext.work

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import com.rousecontext.api.CrashReporter
import com.rousecontext.bridge.SessionHandler
import com.rousecontext.mcp.core.ProviderRegistry
import com.rousecontext.notifications.FgsLimitNotifier
import com.rousecontext.notifications.ForegroundNotifier
import com.rousecontext.notifications.NotificationChannels
import com.rousecontext.notifications.SessionSummaryNotifier
import com.rousecontext.tunnel.MuxStream
import com.rousecontext.tunnel.TlsStack
import com.rousecontext.tunnel.TunnelClient
import com.rousecontext.tunnel.TunnelError
import com.rousecontext.tunnel.TunnelState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import javax.net.ssl.SSLContext
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Tests [TunnelForegroundService] lifecycle transitions using Robolectric.
 *
 * Each test drives a [FakeTunnelClient]'s [MutableStateFlow] and verifies
 * the service's reactions (stop-self, reconnect suppression, etc.).
 *
 * The [WakeReconnectDecider] logic is NOT re-tested here -- that has its own
 * unit test. These tests focus on the service's reaction to the decider's
 * output and the state-flow observation loop.
 */
@RunWith(RobolectricTestRunner::class)
class TunnelForegroundServiceLifecycleTest {

    private lateinit var fakeTunnelClient: FakeTunnelClient
    private lateinit var idleTimeoutManager: IdleTimeoutManager
    private lateinit var providerRegistry: ProviderRegistry

    /** FGS type the service is bound to start as (#826 tests flip it to specialUse). */
    private var fgsType: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    /** Battery-optimization exemption the service reads at each start (#921). */
    private var batteryExempt: Boolean = false

    /** Per-cycle substantiveness signal, shared as in production (#921). */
    private val activityTracker = SessionActivityTracker()

    /** Persisted budget record; a test pre-loads it to put the budget near its end. */
    private val budgetStore = InMemoryBudgetStore()
    private lateinit var budget: DataSyncBudget

    /**
     * TLS stack the service checks before connecting (#865). A ready stand-in
     * by default; the fail-closed test swaps in one that failed to load.
     */
    private var tlsStack = TlsStack { SSLContext.getDefault().provider }

    /** Breadcrumbs the service hands to the crash reporter. */
    private val crashLogs = mutableListOf<String>()

    @Before
    fun setUp() {
        fakeTunnelClient = FakeTunnelClient()
        providerRegistry = mockk {
            every { enabledPaths() } returns setOf("health")
            every { providerForPath(any()) } returns null
            // Issue #414: TunnelForegroundService.onStartCommand now suspends on
            // awaitReady() before checking enabledPaths(). Default to "ready"
            // so existing lifecycle tests behave the same way.
            coEvery { awaitReady() } returns Unit
            every { awaitReadyBlocking(any()) } returns true
        }
        idleTimeoutManager = IdleTimeoutManager(
            timeoutProvider = { _ -> Long.MAX_VALUE },
            onTimeout = { /* no-op for tests */ },
            activityTracker = activityTracker
        )

        // Mock notification objects to avoid resource resolution failures.
        // The :work module's Robolectric tests don't have merged resources
        // from :api, so ForegroundNotifier.build() would throw
        // Resources$NotFoundException for string resources defined in :api.
        mockkObject(ForegroundNotifier)
        every { ForegroundNotifier.build(any(), any()) } returns stubNotification()
        mockkObject(NotificationChannels)
        every { NotificationChannels.createAll(any()) } returns Unit

        budget = DataSyncBudget(
            store = budgetStore,
            clock = RobolectricBudgetClock,
            limitMs = BUDGET_LIMIT_MS,
            marginMs = BUDGET_MARGIN_MS,
            checkpointIntervalMs = BUDGET_CHECKPOINT_MS
        )

        runCatching { stopKoin() }
        startKoinWith(fakeTunnelClient)
    }

    /**
     * Start Koin with the lifecycle-test module, binding [client] as the
     * [TunnelClient]. Most tests use the shared [fakeTunnelClient]; the
     * reconcile test (#510) swaps in a [StuckCollectorTunnelClient].
     */
    private fun startKoinWith(client: TunnelClient) {
        startKoin {
            modules(
                module {
                    single<TunnelClient> { client }
                    single { tlsStack }
                    single { mockk<SessionHandler>(relaxed = true) }
                    single { WakelockManager(FakeWakeLockHandle()) }
                    single { idleTimeoutManager }
                    single<ProviderRegistry> { providerRegistry }
                    single { mockk<SessionSummaryNotifier>(relaxed = true) }
                    single { mockk<SecurityCheckPreferences>(relaxed = true) }
                    single<String>(named("relayUrl")) { "wss://test.rousecontext.com" }
                    single<CrashReporter> {
                        object : CrashReporter {
                            override fun logCaughtException(throwable: Throwable) = Unit
                            override fun log(message: String) {
                                crashLogs.add(message)
                            }
                            override fun setCollectionEnabled(enabled: Boolean) = Unit
                        }
                    }
                    // Per-connect push sync seam (issue #476). Production binds a
                    // flavor impl (FCM token push / UnifiedPush no-op); the
                    // lifecycle tests only need it to resolve.
                    single<ConnectPushReporter> { ConnectPushReporter { } }
                    // FGS type seam: production binds a flavor impl (google
                    // dataSync constant / foss specialUse-when-opted-in). Tests
                    // only need it to resolve; dataSync is the lifecycle default.
                    single<FgsTypeSelector> { FgsTypeSelector { fgsType } }
                    // Rouse's own dataSync budget (#826), in-memory so each
                    // test controls how much of it is already spent.
                    single { budget }
                    single<BatteryExemptionProbe> { BatteryExemptionProbe { batteryExempt } }
                    single { activityTracker }
                }
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkObject(ForegroundNotifier)
        unmockkObject(NotificationChannels)
    }

    // -- Test 1: ACTIVE -> CONNECTED -> idle timeout -> DISCONNECTED stops service --

    @Test
    fun `transitions ACTIVE to CONNECTED to idle timeout DISCONNECTED stops service`() {
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()

        // Simulate: tunnel connects
        fakeTunnelClient.stateFlow.value = TunnelState.CONNECTED
        drainMain()

        // Simulate: active session
        fakeTunnelClient.stateFlow.value = TunnelState.ACTIVE
        drainMain()

        // Simulate: session ends, back to CONNECTED
        fakeTunnelClient.stateFlow.value = TunnelState.CONNECTED
        drainMain()

        // Idle timeout fires: set the flag via reflection (private setter)
        setTimeoutFired(idleTimeoutManager, true)
        // Simulate: disconnect after idle timeout
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
        drainMain()

        assertTrue(
            "Service should stop itself after idle timeout disconnect",
            shadowOf(service).isStoppedBySelf
        )
    }

    // -- Test 2: FCM wake when ACTIVE with healthy probe forces reconnect (#243) --

    @Test
    fun `FCM wake when ACTIVE with healthy probe forces reconnect`() {
        // Start in ACTIVE state with a healthy probe.
        // Issue #243: an FCM wake means the relay needs a fresh connection,
        // even if the health check passes. The decider must return Reconnect.
        fakeTunnelClient.stateFlow.value = TunnelState.ACTIVE
        fakeTunnelClient.healthCheckResult = true

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        controller.create()
        drainMain()

        val connectsBefore = fakeTunnelClient.connectCount

        // Simulate an FCM wake (new startCommand)
        controller.startCommand(0, 1)
        drainMain()

        assertTrue("healthCheck should have been called", fakeTunnelClient.healthCheckCalled)
        assertTrue(
            "disconnect should have been called to tear down stale tunnel",
            fakeTunnelClient.disconnectCalled
        )
        assertTrue(
            "Should call connect after FCM wake, even when probe is healthy",
            fakeTunnelClient.connectCount > connectsBefore
        )
    }

    // -- Test 3: FCM wake when ACTIVE with failing probe forces reconnect --

    @Test
    fun `FCM wake when ACTIVE with failing probe forces reconnect`() {
        // Start ACTIVE but with a dead health check
        fakeTunnelClient.stateFlow.value = TunnelState.ACTIVE
        fakeTunnelClient.healthCheckResult = false

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        controller.create()
        drainMain()

        val connectsBefore = fakeTunnelClient.connectCount

        // Simulate an FCM wake
        controller.startCommand(0, 1)
        drainMain()

        // WakeReconnectDecider returns Reconnect(wasStale=true)
        assertTrue("healthCheck should have been called", fakeTunnelClient.healthCheckCalled)
        assertTrue(
            "disconnect should have been called for stale tunnel",
            fakeTunnelClient.disconnectCalled
        )
        assertTrue(
            "Should call connect after stale tunnel detected",
            fakeTunnelClient.connectCount > connectsBefore
        )
    }

    // -- Test 4: onStartCommand stopSelf when no integrations enabled --

    @Test
    fun `onStartCommand stopSelf when no integrations enabled`() {
        every { providerRegistry.enabledPaths() } returns emptySet()

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()

        assertTrue(
            "Service should stop itself when no integrations are enabled",
            shadowOf(service).isStoppedBySelf
        )
    }

    // -- #865: fail closed when the bundled TLS stack did not load --

    @Test
    fun `onStartCommand makes no connection attempt and stops when the TLS stack is down`() {
        tlsStack = TlsStack { throw UnsatisfiedLinkError("simulated: no libconscrypt_jni.so") }

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()

        assertEquals(
            "No relay connection may be attempted without the bundled TLS stack",
            0,
            fakeTunnelClient.connectCount
        )
        assertTrue(
            "Service should stop itself rather than sit in a reconnect loop",
            shadowOf(service).isStoppedBySelf
        )
    }

    // -- Test 5: intentionalDisconnect flag suppresses reconnect on disconnect --

    @Test
    fun `intentionalDisconnect flag suppresses reconnect on disconnect`() {
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()

        // Simulate connected state
        fakeTunnelClient.stateFlow.value = TunnelState.CONNECTED
        drainMain()

        // Set intentionalDisconnect before the DISCONNECTED transition
        service.intentionalDisconnect = true
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
        drainMain()

        assertTrue(
            "Service should stop itself on intentional disconnect",
            shadowOf(service).isStoppedBySelf
        )
        // Only the initial connect call, no reconnect attempt
        assertTrue(
            "Should not attempt reconnect when intentionalDisconnect is set",
            fakeTunnelClient.connectCount <= 1
        )
    }

    // -- Test 6: startForeground is called immediately in onCreate (issue #325) --

    @Test
    fun `startForeground is called immediately in onCreate before main looper drains`() {
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()

        // Call create() WITHOUT draining the main looper afterwards.
        // If startForeground is deferred to a coroutine or posted message,
        // the notification will not be present yet.
        controller.create()

        // Robolectric's shadow tracks the last notification passed to
        // startForeground(). It should be non-null immediately after
        // onCreate, proving that startForeground was called synchronously
        // — not deferred to a coroutine or handler post.
        val shadow = shadowOf(service)
        val fgNotification = shadow.lastForegroundNotification
        assertNotNull(
            "startForeground must be called synchronously in onCreate " +
                "before any coroutine or handler work runs (issue #325)",
            fgNotification
        )
    }

    // -- Test 7: onTimeout (run-time FGS budget exhaustion) stops the service (#450/#451) --

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `onTimeout stops service and posts FGS limit notification`() {
        // Android 15+ calls Service.onTimeout once the cumulative dataSync FGS
        // budget is exhausted while the service is running. If we don't stop
        // promptly the system kills us with ForegroundServiceDidNotStopInTime-
        // Exception (#450/#451). This mirrors the start-time budget handler.
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED

            val controller = Robolectric.buildService(TunnelForegroundService::class.java)
            val service = controller.get()
            controller.create()
            drainMain()
            controller.startCommand(0, 1)
            drainMain()
            fakeTunnelClient.stateFlow.value = TunnelState.CONNECTED
            drainMain()

            // System signals the dataSync 6h budget is exhausted mid-run.
            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            drainMain()

            assertTrue(
                "Service must stop itself when the FGS run-time timeout fires",
                shadowOf(service).isStoppedBySelf
            )
            assertTrue(
                "intentionalDisconnect must be set so the stop doesn't trigger a reconnect",
                service.intentionalDisconnect
            )
            verify { FgsLimitNotifier.postLimitReachedNotification(any()) }
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    // -- Test 8: defensive reconcile fixes a stuck "Connecting…" (#510) --

    @Test
    fun `reconcile renders Connected when collector missed the CONNECTED transition`() {
        // #506/#510 repro: the socket is genuinely ESTABLISHED
        // (state.value == CONNECTED) but the Main-dispatcher observeStateChanges
        // collector was starved and only ever observed CONNECTING, so the
        // foreground notification is stuck on "Connecting…". The defensive
        // reconcile (#510) must read ground-truth state.value and render
        // "Connected", independent of that collector.
        val messages = mutableListOf<String>()
        every { ForegroundNotifier.build(any(), any()) } answers {
            messages.add(secondArg())
            stubNotification()
        }

        // No integrations enabled: onStartCommand reconciles immediately after
        // awaitReady(), then stops — so connectToRelay() never runs and the
        // reconcile hook is exercised in isolation from the connect machinery.
        every { providerRegistry.enabledPaths() } returns emptySet()

        val stuckClient = StuckCollectorTunnelClient(
            reportedValue = TunnelState.CONNECTED,
            emittedToCollectors = TunnelState.CONNECTING
        )
        stopKoin()
        startKoinWith(stuckClient)

        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()

        assertTrue(
            "Reconcile must render \"Connected\" once the socket is established, " +
                "even though the state collector only ever saw CONNECTING. Saw: $messages",
            messages.contains("Connected")
        )
    }

    // -- #826: onTimeout ordering, breadcrumb, and stopping before Android's limit --

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `onTimeout removes the foreground and stops before posting the paused notification`() {
        // stopForeground(REMOVE) drops the time-limited type synchronously even
        // if destruction is deferred; the notification is posted only after both
        // stop calls so nothing delays them (#826).
        val service = startConnectedService()
        val shadow = shadowOf(service)
        var stoppedForegroundAtNotify = false
        var removedAtNotify = false
        var stoppedSelfAtNotify = false
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } answers {
            stoppedForegroundAtNotify = shadow.isForegroundStopped
            removedAtNotify = shadow.notificationShouldRemoved
            stoppedSelfAtNotify = shadow.isStoppedBySelf
        }
        try {
            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            drainMain()

            verify(exactly = 1) { FgsLimitNotifier.postLimitReachedNotification(any()) }
            assertTrue("stopForeground before the notification", stoppedForegroundAtNotify)
            assertTrue("STOP_FOREGROUND_REMOVE, not DETACH", removedAtNotify)
            assertTrue("stopSelf before the notification", stoppedSelfAtNotify)
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `onTimeout leaves a breadcrumb with its distance from our own budget`() {
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(10))

            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            drainMain()

            val crumb = crashLogs.firstOrNull { it.contains("fgs_onTimeout") }
            assertNotNull("onTimeout must leave a crash-report breadcrumb. Saw: $crashLogs", crumb)
            assertTrue(
                "breadcrumb carries the delta to our limit: $crumb",
                "deltaToLimitMs=" in crumb!!
            )
            val report = budget.lastOnTimeout()
            assertNotNull("onTimeout must be persisted", report)
            assertTrue("used at least the 10 min that ran", report!!.usedMs >= 10 * 60_000L)
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `service stops itself at budget minus margin and posts the paused notification`() {
        // 3 minutes of budget left before our own stop point.
        budgetStore.record = budgetStore.record.copy(
            totalRuntimeMs = BUDGET_LIMIT_MS - BUDGET_MARGIN_MS - 3 * 60_000L
        )
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()

            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(2))
            assertTrue("not yet at the early-stop point", !shadowOf(service).isStoppedBySelf)

            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(2))
            assertTrue("must stop at limit - margin", shadowOf(service).isStoppedBySelf)
            assertTrue("foreground removed", shadowOf(service).isForegroundStopped)
            assertTrue("no reconnect after the budget stop", service.intentionalDisconnect)
            verify(exactly = 1) { FgsLimitNotifier.postLimitReachedNotification(any()) }
            assertTrue("budget closed: nothing left", !budget.canStart())
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `service started with the budget spent stops right after startForeground`() {
        budgetStore.record = budgetStore.record.copy(totalRuntimeMs = BUDGET_LIMIT_MS)
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val controller = Robolectric.buildService(TunnelForegroundService::class.java)
            val service = controller.get()
            controller.create()
            drainMain()

            // startForeground still happened first (a startForegroundService()
            // start must call it), then the budget check stopped the service.
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                service.foregroundServiceType
            )
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
            verify(exactly = 1) { FgsLimitNotifier.postLimitReachedNotification(any()) }

            // The start command queued behind onCreate must not connect.
            controller.startCommand(0, 1)
            drainMain()
            assertEquals(
                "no relay connect after a time-limit stop",
                0,
                fakeTunnelClient.connectCount
            )
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `periodic budget checkpoint is written off the main thread`() {
        // Review on #848: the checkpoint is a disk commit every 60s, and this
        // fix exists because of main-thread latency. Only the one-off session
        // open may write on Main.
        startConnectedService()
        assertEquals(
            "session open saved once, on Main",
            listOf(true),
            budgetStore.savedOnMain.toList()
        )

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(61))
        runBlocking { withTimeout(5_000) { budgetStore.offMainSave.await() } }

        assertEquals(
            "every checkpoint save must run off Main: ${budgetStore.savedOnMain}",
            listOf(true),
            budgetStore.savedOnMain.filter { it }
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `after an early stop and an app open the next session runs past budget minus margin`() {
        // Hybrid (owner, 2026-12-01): first exhaustion stops early; once the
        // user opens the app, the next session runs to Android's own limit so
        // the platform records a timeout.
        budgetStore.record =
            budgetStore.record.copy(totalRuntimeMs = BUDGET_LIMIT_MS - BUDGET_MARGIN_MS)
        budget.onAppForeground()
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(30))

            assertTrue(
                "no early stop while the override is set",
                !shadowOf(service).isStoppedBySelf
            )
            verify(exactly = 0) { FgsLimitNotifier.postLimitReachedNotification(any()) }
            assertTrue("accounting still runs", budget.usedMs() > BUDGET_LIMIT_MS)
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `Android refusing a start for the time limit records a platform timeout`() {
        budgetStore.record = budgetStore.record.copy(
            totalRuntimeMs = BUDGET_LIMIT_MS - BUDGET_MARGIN_MS,
            earlyStopSuppressed = true
        )
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val controller = Robolectric.buildService(TunnelForegroundService::class.java)
            shadowOf(controller.get()).setThrowInStartForeground(
                ForegroundServiceStartNotAllowedException(
                    "Time limit already exhausted for foreground service type dataSync"
                )
            )
            controller.create()
            drainMain()

            assertTrue("refusal marks the timeout", budgetStore.record.platformTimedOut)
            assertTrue("and ends the override", !budget.isEarlyStopSuppressed())
            verify(exactly = 1) { FgsLimitNotifier.postLimitReachedNotification(any()) }
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `a start refusal that is not the time limit leaves the budget alone`() {
        budgetStore.record = budgetStore.record.copy(earlyStopSuppressed = true)
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val controller = Robolectric.buildService(TunnelForegroundService::class.java)
            shadowOf(controller.get()).setThrowInStartForeground(
                ForegroundServiceStartNotAllowedException(
                    "startForeground() not allowed due to mAllowStartForeground false"
                )
            )
            controller.create()
            drainMain()

            assertTrue(
                "a background-start refusal is not evidence of a recorded timeout",
                !budgetStore.record.platformTimedOut
            )
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `specialUse service is not stopped by the dataSync budget`() {
        fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        budgetStore.record = budgetStore.record.copy(totalRuntimeMs = BUDGET_LIMIT_MS)
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(30))

            assertTrue(
                "specialUse has no cap to stop early for",
                !shadowOf(service).isStoppedBySelf
            )
            verify(exactly = 0) { FgsLimitNotifier.postLimitReachedNotification(any()) }
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    // -- #921: quick wakes run as shortService when battery-exempt --

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `exempt wake starts as shortService and opens no budget session`() {
        batteryExempt = true
        val service = startConnectedService()

        assertEquals(SHORT, service.foregroundServiceType)
        assertEquals(
            "a short wake must not count against the dataSync budget",
            null,
            budgetStore.record.openSegmentStartUptimeMs
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `non-exempt wake keeps starting as dataSync`() {
        batteryExempt = false
        val service = startConnectedService()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertNotNull("dataSync session counted", budgetStore.record.openSegmentStartUptimeMs)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `exempt wake on Android 14 keeps dataSync, which has no limit there`() {
        batteryExempt = true
        val service = startConnectedService()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `exempt wake with the foss specialUse opt-in keeps specialUse`() {
        batteryExempt = true
        fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        val service = startConnectedService()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `exemption is re-read on every start`() {
        batteryExempt = true
        val first = startConnectedService()
        assertEquals(SHORT, first.foregroundServiceType)

        batteryExempt = false
        val second = startConnectedService()
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, second.foregroundServiceType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `a tools call upgrades a short wake to dataSync and starts counting the budget`() {
        batteryExempt = true
        val service = startConnectedService()
        fakeTunnelClient.stateFlow.value = TunnelState.ACTIVE
        drainMain()

        activityTracker.recordToolCall()
        drainMain()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertNotNull("counted from the upgrade", budgetStore.record.openSegmentStartUptimeMs)
        assertTrue("still running", !shadowOf(service).isStoppedBySelf)

        // Past the shortService window: an upgraded session is not stopped by it.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(5))
        assertTrue("upgraded session outlives 3 minutes", !shadowOf(service).isStoppedBySelf)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `an upgrade with the budget spent stays short and stops before the window ends`() {
        batteryExempt = true
        budgetStore.record = budgetStore.record.copy(totalRuntimeMs = BUDGET_LIMIT_MS)
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()
            activityTracker.recordToolCall()
            drainMain()

            assertEquals("no upgrade without budget", SHORT, service.foregroundServiceType)
            assertTrue("quick work still served", !shadowOf(service).isStoppedBySelf)

            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(SHORT_STOP_S))
            assertTrue("stopped inside the 3-minute window", shadowOf(service).isStoppedBySelf)
            assertTrue("foreground removed", shadowOf(service).isForegroundStopped)
            assertTrue("no reconnect", service.intentionalDisconnect)
            verify(exactly = 1) { FgsLimitNotifier.postLimitReachedNotification(any()) }
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `an upgrade Android refuses leaves the short wake running without crashing`() {
        batteryExempt = true
        val service = startConnectedService()
        shadowOf(service).setThrowInStartForeground(
            ForegroundServiceStartNotAllowedException(
                "Service.startForeground() not allowed (Called on SHORT_SERVICE)"
            )
        )

        activityTracker.recordToolCall()
        drainMain()

        assertEquals(SHORT, service.foregroundServiceType)
        assertTrue("refusal is not fatal", !shadowOf(service).isStoppedBySelf)
        assertEquals("nothing counted", null, budgetStore.record.openSegmentStartUptimeMs)

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(SHORT_STOP_S))
        assertTrue("stopped inside the 3-minute window", shadowOf(service).isStoppedBySelf)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `a short wake still running near the window end upgrades instead of being cut`() {
        batteryExempt = true
        val service = startConnectedService()
        fakeTunnelClient.stateFlow.value = TunnelState.ACTIVE
        drainMain()

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(90))
        assertEquals("no upgrade yet", SHORT, service.foregroundServiceType)

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(45))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertTrue("session not cut", !shadowOf(service).isStoppedBySelf)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `onTimeout for shortService stops at once without the daily-limit surface`() {
        batteryExempt = true
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()

            service.onTimeout(1, SHORT)

            // Synchronously, before any queued main-thread work: the two calls
            // that cancel the platform's ANR timer.
            assertTrue("foreground removed", shadowOf(service).isForegroundStopped)
            assertTrue("stopped", shadowOf(service).isStoppedBySelf)
            assertTrue("no reconnect", service.intentionalDisconnect)
            drainMain()
            verify(exactly = 0) { FgsLimitNotifier.postLimitReachedNotification(any()) }
            assertEquals(
                "a short timeout is not a dataSync timeout",
                null,
                budget.lastOnTimeout()
            )
            assertTrue("no platform timeout recorded", !budgetStore.record.platformTimedOut)
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `a quick short wake that idles out costs no budget`() {
        batteryExempt = true
        val service = startConnectedService()

        setTimeoutFired(idleTimeoutManager, true)
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
        drainMain()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(5))

        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(0L, budgetStore.record.totalRuntimeMs)
        assertEquals(null, budgetStore.record.sessionStartElapsedMs)
    }

    // -- #921 review: the platform total only resets at a real dataSync start --

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `an upgrade after a 24h gap does not zero our mirror`() {
        // Short start just inside 24h; the upgrade lands just past it. AOSP
        // skips its reset on a SHORT_SERVICE -> dataSync change.
        batteryExempt = true
        val now = android.os.SystemClock.elapsedRealtime()
        budgetStore.record = budgetStore.record.copy(
            totalRuntimeMs = 5 * 60 * 60_000L,
            sessionStartElapsedMs = now - (24 * 60 * 60_000L - 60_000L)
        )
        val service = startConnectedService()
        assertEquals(SHORT, service.foregroundServiceType)

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(90))
        activityTracker.recordToolCall()
        drainMain()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertEquals(5 * 60 * 60_000L, budgetStore.record.totalRuntimeMs)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `exempt wake takes a real dataSync start when a platform reset is due`() {
        batteryExempt = true
        val now = android.os.SystemClock.elapsedRealtime()
        budgetStore.record = budgetStore.record.copy(
            totalRuntimeMs = 5 * 60 * 60_000L,
            sessionStartElapsedMs = now - 25 * 60 * 60_000L
        )
        val service = startConnectedService()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertEquals(
            "the real start resets, as on the platform",
            0L,
            budgetStore.record.totalRuntimeMs
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `exempt wake stays short after a 24h gap with nothing to reset`() {
        batteryExempt = true
        val now = android.os.SystemClock.elapsedRealtime()
        budgetStore.record = budgetStore.record.copy(
            totalRuntimeMs = 0L,
            sessionStartElapsedMs = now - 25 * 60 * 60_000L
        )
        val service = startConnectedService()

        assertEquals(SHORT, service.foregroundServiceType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `exempt wake after a platform timeout and an app open takes a real start`() {
        batteryExempt = true
        budgetStore.record = budgetStore.record.copy(
            totalRuntimeMs = BUDGET_LIMIT_MS,
            platformTimedOut = true
        )
        budget.onAppForeground()

        val service = startConnectedService()

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertTrue("pending real start consumed", !budget.isRealStartDue())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `a session already shutting down is not upgraded`() {
        batteryExempt = true
        val service = startConnectedService()

        setTimeoutFired(idleTimeoutManager, true)
        activityTracker.recordToolCall()
        drainMain()
        assertEquals("no upgrade during the idle shutdown", SHORT, service.foregroundServiceType)

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(SHORT_STOP_S))
        assertEquals("nor at the window end", SHORT, service.foregroundServiceType)
        assertEquals(null, budgetStore.record.openSegmentStartUptimeMs)
    }

    // -- #774: no stale "Disconnected" notification once the service lets go --

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun `tunnel dropping after onTimeout does not re-post the foreground notification`() {
        // On the owner's phone, "Rouse Context - Disconnected" (id 1, ongoing)
        // stayed posted next to the limit notification after the service
        // stopped: the tunnel's DISCONNECTED transition re-rendered id 1 after
        // stopForeground(REMOVE) had already detached it from the service.
        mockkObject(FgsLimitNotifier)
        every { FgsLimitNotifier.postLimitReachedNotification(any()) } returns Unit
        try {
            val service = startConnectedService()
            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            drainMain()

            fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
            drainMain()

            assertNull(
                "no notification may be left on the foreground id once it was removed",
                foregroundNotification(service)
            )
        } finally {
            unmockkObject(FgsLimitNotifier)
        }
    }

    @Test
    fun `idle stop leaves no foreground notification behind after destroy`() {
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()
        fakeTunnelClient.stateFlow.value = TunnelState.CONNECTED
        drainMain()

        setTimeoutFired(idleTimeoutManager, true)
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
        drainMain()
        assertTrue(shadowOf(service).isStoppedBySelf)

        controller.destroy()
        drainMain()

        assertNull(
            "the \"Disconnected\" render must not outlive the service",
            foregroundNotification(service)
        )
    }

    private fun foregroundNotification(service: TunnelForegroundService): Notification? {
        val manager = service.getSystemService(NotificationManager::class.java)
        return shadowOf(manager).getNotification(TunnelForegroundService.NOTIFICATION_ID)
    }

    private fun startConnectedService(): TunnelForegroundService {
        fakeTunnelClient.stateFlow.value = TunnelState.DISCONNECTED
        val controller = Robolectric.buildService(TunnelForegroundService::class.java)
        val service = controller.get()
        controller.create()
        drainMain()
        controller.startCommand(0, 1)
        drainMain()
        fakeTunnelClient.stateFlow.value = TunnelState.CONNECTED
        drainMain()
        return service
    }

    // -- Helpers --

    /** Process all pending tasks on the main looper so lifecycleScope coroutines run. */
    private fun drainMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * Set [IdleTimeoutManager.timeoutFired] which has a private setter.
     * Tests need to simulate the timeout having fired without actually waiting.
     */
    private fun setTimeoutFired(manager: IdleTimeoutManager, value: Boolean) {
        val field = IdleTimeoutManager::class.java.getDeclaredField("timeoutFired")
        field.isAccessible = true
        field.set(manager, value)
    }

    /** Minimal notification stub for startForeground. */
    private fun stubNotification(): Notification = Notification.Builder(
        androidx.test.core.app.ApplicationProvider.getApplicationContext(),
        "test_channel"
    )
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .build()

    // -- Fakes --

    /**
     * Fake [TunnelClient] with a [MutableStateFlow] that tests can drive directly.
     * Records connect/disconnect/healthCheck calls for assertion.
     */
    private class FakeTunnelClient : TunnelClient {
        val stateFlow = MutableStateFlow(TunnelState.DISCONNECTED)
        private val _errors = MutableSharedFlow<TunnelError>()
        private val _incomingSessions = MutableSharedFlow<MuxStream>()

        var healthCheckResult: Boolean = true
        var healthCheckCalled: Boolean = false
        var connectCount: Int = 0
        var disconnectCalled: Boolean = false

        override val state: StateFlow<TunnelState> = stateFlow
        override val errors: SharedFlow<TunnelError> = _errors
        override val incomingSessions: Flow<MuxStream> = _incomingSessions

        override suspend fun connect(url: String) {
            connectCount++
            stateFlow.value = TunnelState.CONNECTED
        }

        override suspend fun disconnect() {
            disconnectCalled = true
            stateFlow.value = TunnelState.DISCONNECTED
        }

        override suspend fun sendFcmToken(token: String) {
            // no-op
        }

        override suspend fun sendPushEndpoint(kind: String, value: String) {
            // no-op for tests
        }

        override suspend fun healthCheck(timeout: Duration): Boolean {
            healthCheckCalled = true
            return healthCheckResult
        }
    }

    /**
     * A [TunnelClient] whose [state] reports one value via [StateFlow.value] but
     * only ever *emits* an older value to collectors — simulating a starved
     * observeStateChanges collector that never processed the CONNECTED
     * transition while the socket is genuinely established. See #506/#510.
     */
    private class StuckCollectorTunnelClient(
        reportedValue: TunnelState,
        emittedToCollectors: TunnelState
    ) : TunnelClient {
        override val state: StateFlow<TunnelState> =
            StuckStateFlow(reportedValue, emittedToCollectors)
        override val errors: SharedFlow<TunnelError> = MutableSharedFlow()
        override val incomingSessions: Flow<MuxStream> = MutableSharedFlow()
        override suspend fun connect(url: String) = Unit
        override suspend fun disconnect() = Unit
        override suspend fun sendFcmToken(token: String) = Unit
        override suspend fun sendPushEndpoint(kind: String, value: String) = Unit
        override suspend fun healthCheck(timeout: Duration): Boolean = true
    }

    /**
     * A [StateFlow] whose [value] (ground truth) diverges from what [collect]
     * replays to collectors. Collectors see only [emitted] and then suspend
     * forever, modelling a transition the main collector never processed.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class StuckStateFlow(
        private val reported: TunnelState,
        private val emitted: TunnelState
    ) : StateFlow<TunnelState> {
        override val value: TunnelState = reported
        override val replayCache: List<TunnelState> = listOf(emitted)
        override suspend fun collect(collector: FlowCollector<TunnelState>): Nothing {
            collector.emit(emitted)
            awaitCancellation()
        }
    }

    private class InMemoryBudgetStore : DataSyncBudgetStore {
        @Volatile
        var record = DataSyncBudgetRecord()

        /** Per save: true when it ran on the main thread. */
        val savedOnMain: MutableList<Boolean> = java.util.Collections.synchronizedList(
            mutableListOf()
        )
        val offMainSave = CompletableDeferred<Unit>()

        override fun load(): DataSyncBudgetRecord = record
        override fun save(record: DataSyncBudgetRecord) {
            this.record = record
            val onMain = Looper.myLooper() == Looper.getMainLooper()
            savedOnMain.add(onMain)
            if (!onMain) offMainSave.complete(Unit)
        }
    }

    /** Robolectric shadows SystemClock, so looper idleFor() advances this clock. */
    private object RobolectricBudgetClock : DataSyncBudgetClock {
        override fun uptimeMs(): Long = android.os.SystemClock.uptimeMillis()
        override fun elapsedRealtimeMs(): Long = android.os.SystemClock.elapsedRealtime()
        override fun bootCount(): Int? = null
    }

    private class FakeWakeLockHandle : WakeLockHandle {
        override var isHeld: Boolean = false
        override fun acquire() {
            isHeld = true
        }
        override fun release() {
            isHeld = false
        }
    }

    private companion object {
        const val BUDGET_LIMIT_MS = 6 * 60 * 60_000L
        const val BUDGET_MARGIN_MS = 5 * 60_000L
        const val BUDGET_CHECKPOINT_MS = 60_000L
        const val SHORT = ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE

        /** Comfortably past our own short-wake stop point, still inside 3 minutes. */
        const val SHORT_STOP_S = 170L
    }
}
