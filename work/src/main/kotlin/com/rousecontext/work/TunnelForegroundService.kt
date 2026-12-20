package com.rousecontext.work

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.rousecontext.api.CrashReporter
import com.rousecontext.bridge.SessionHandler
import com.rousecontext.mcp.core.McpSession
import com.rousecontext.mcp.core.ProviderRegistry
import com.rousecontext.notifications.FgsLimitNotifier
import com.rousecontext.notifications.ForegroundNotifier
import com.rousecontext.notifications.NotificationChannels
import com.rousecontext.notifications.SessionSummaryNotifier
import com.rousecontext.tunnel.TlsStack
import com.rousecontext.tunnel.TunnelClient
import com.rousecontext.tunnel.TunnelState
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.core.qualifier.named

/**
 * Foreground service that keeps the tunnel alive during active MCP sessions.
 *
 * Responsibilities:
 * - Shows an ongoing notification (required by Android for foreground services)
 * - Manages wakelocks via [WakelockManager]
 * - Manages idle timeout via [IdleTimeoutManager]
 * - Connects and disconnects the [TunnelClient]
 *
 * Dependencies are injected via Koin. The :app module registers [TunnelClient],
 * [WakelockManager], and [IdleTimeoutManager] in its Koin module.
 */
class TunnelForegroundService : LifecycleService() {

    private val tunnelClient: TunnelClient by inject()
    private val mcpSession: McpSession by inject()
    private val sessionHandler: SessionHandler by inject()
    private val wakelockManager: WakelockManager by inject()
    private val idleTimeoutManager: IdleTimeoutManager by inject()
    private val providerRegistry: ProviderRegistry by inject()
    private val sessionSummaryNotifier: SessionSummaryNotifier by inject()
    private val securityCheckPreferences: SecurityCheckPreferences by inject()
    private val relayUrl: String by inject(named("relayUrl"))
    private val crashReporter: CrashReporter by inject()
    private val connectPushReporter: ConnectPushReporter by inject()
    private val fgsTypeSelector: FgsTypeSelector by inject()
    private val dataSyncBudget: DataSyncBudget by inject()
    private val tlsStack: TlsStack by inject()
    private val batteryExemptionProbe: BatteryExemptionProbe by inject()
    private val activityTracker: SessionActivityTracker by inject()

    /** Set true when idle timeout fires or user explicitly stops - suppresses reconnect. */
    @Volatile
    var intentionalDisconnect = false

    private var reconnectJob: Job? = null

    /** FGS type passed to the successful startForeground(), or null if it failed. */
    private var startedFgsType: Int? = null

    /**
     * The long-run type [fgsTypeSelector] chose at start. While this instance
     * runs as `shortService` (#921), it is the type [upgradeFromShort] moves to.
     */
    private var longFgsType: Int? = null

    /** Stops or upgrades a `shortService` wake before Android's 3-minute cap. */
    private var shortWindowJob: Job? = null

    /** True while this instance has an open session in [dataSyncBudget]. */
    private var budgetTracked = false

    /**
     * Set once this instance has stopped itself for the time limit. A start
     * command delivered after that (the one queued behind onCreate, or a wake
     * racing the stop) must not reset [intentionalDisconnect] and reconnect.
     */
    private var stoppedForTimeLimit = false

    /**
     * Set once this instance has let go of its foreground notification
     * (stopForeground(REMOVE) or destruction). After that, a late tunnel state
     * change must not render [NOTIFICATION_ID] again: it would be a plain
     * notification nothing owns, the stale ongoing "Disconnected" left behind
     * on the owner's phone (#774).
     */
    private var foregroundReleased = false

    override fun onCreate() {
        super.onCreate()

        // CRITICAL: startForeground() must be the very first non-trivial call.
        // Android's ForegroundServiceDidNotStartInTimeException kills the process
        // if startForeground() isn't called within ~5s of startForegroundService().
        // On cold-start FCM wakes, Application.onCreate (Koin, Firebase, etc.)
        // consumes most of that budget, leaving minimal time here. Issue #325.
        //
        // NotificationChannels.createAll() is already called in
        // RouseApplication.onCreate(), so the foreground channel exists by the
        // time we reach this point. We call createAll() again below as a
        // defensive no-op for warm-start edge cases, but AFTER startForeground.
        if (!startForegroundSafely()) {
            // FGS daily time-limit exhausted. User notification already posted;
            // stop the service. The next FCM wake will naturally retry
            // startForeground when the 24h rolling budget gives us time back.
            stoppedForTimeLimit = true
            stopSelf()
            return
        }

        // Straight after startForeground(): the platform starts counting inside
        // that call, so opening our session any later under-counts every
        // session by the rest of onCreate (review on #848).
        beginBudgetTracking()

        NotificationChannels.createAll(this)

        // Launch observer coroutines exactly once. These collect StateFlows and
        // SharedFlows, so they run for the lifetime of the service. Launching them
        // in onStartCommand caused duplicates on every wake broadcast, leading to
        // conflicting reconnect attempts and spurious disconnects.
        lifecycleScope.launch { wakelockManager.observe(tunnelClient.state) }
        lifecycleScope.launch { idleTimeoutManager.observe(tunnelClient.state) }
        lifecycleScope.launch { sessionSummaryNotifier.observe(tunnelClient.state) }
        lifecycleScope.launch { collectIncomingSessions() }
        lifecycleScope.launch { observeStateChanges() }
        if (WakeFgsType.isShort(startedFgsType)) {
            lifecycleScope.launch { upgradeOnSubstantiveWork() }
            shortWindowJob = lifecycleScope.launch { endShortWindow() }
        }

        Log.i(TAG, "TunnelForegroundService created")

        // Last, so the observers above exist even if the budget is already
        // spent and this stops the service immediately.
        if (budgetTracked) lifecycleScope.launch { enforceBudget() }
    }

    /**
     * Stop a few minutes BEFORE Android's `dataSync` limit instead of relying on
     * [onTimeout] reaching the main thread inside the platform's crash grace
     * (#826). Only applies when this instance really is time-limited: a foss
     * `specialUse` start, or any start below API 35, has no limit to stop for.
     *
     * [DataSyncBudget.noteStart] writes synchronously on Main on purpose: it is
     * one write per session, and the open segment must be on disk before
     * anything else can kill the process, or a dead session goes uncounted.
     * The same holds for [DataSyncBudget.noteStop] in [onDestroy], where an
     * `apply()` would be flushed on Main by the framework's service-stop
     * handling anyway.
     */
    private fun beginBudgetTracking(upgrade: Boolean = false) {
        val fgsType = startedFgsType ?: return
        if (!DataSyncBudget.isTimeLimited(fgsType, Build.VERSION.SDK_INT)) return
        dataSyncBudget.lastOnTimeout()?.let { crashReporter.log("previous ${it.toBreadcrumb()}") }
        if (upgrade) dataSyncBudget.noteUpgradeStart() else dataSyncBudget.noteStart()
        budgetTracked = true
        crashReporter.log(
            "fgs_budget_start upgrade=$upgrade usedMs=${dataSyncBudget.usedMs()} " +
                "limitMs=${dataSyncBudget.limitMs} marginMs=${dataSyncBudget.marginMs}"
        )
    }

    private suspend fun enforceBudget() {
        while (true) {
            val untilStop = if (dataSyncBudget.isEarlyStopSuppressed()) {
                // Hybrid override: run into Android's own limit and onTimeout,
                // so the platform records the timeout the next app open resets.
                dataSyncBudget.checkpointIntervalMs
            } else {
                dataSyncBudget.msUntilEarlyStop()
            }
            if (untilStop <= 0) {
                stopForBudgetLimit()
                return
            }
            // Uptime-based delay, the same clock the platform's own timeout
            // uses. Checkpoints bound what a process death can lose.
            delay(minOf(untilStop, dataSyncBudget.checkpointIntervalMs))
            // The periodic write is a disk commit: keep it off Main, which is
            // the thread whose latency this whole mechanism exists to absorb.
            // Fire-and-forget rather than withContext, so IO-pool latency can
            // never push the stop deadline back. A checkpoint that lands after
            // the session closed is a no-op (DataSyncBudget.checkpoint).
            lifecycleScope.launch(Dispatchers.IO) { dataSyncBudget.checkpoint() }
        }
    }

    /** Our own early stop: same notification and teardown as [onTimeout]. */
    private fun stopForBudgetLimit() {
        Log.w(TAG, "dataSync budget nearly spent (${dataSyncBudget.usedMs()}ms); stopping early")
        stoppedForTimeLimit = true
        intentionalDisconnect = true
        releaseForeground()
        stopSelf()
        endBudgetTracking()
        FgsLimitNotifier.postLimitReachedNotification(this)
    }

    /**
     * The first `tools/call` of a short wake means a long session (the long
     * idle timeout applies from here on), so move to the long-run type now.
     */
    private suspend fun upgradeOnSubstantiveWork() {
        activityTracker.substantiveFlow.first { it }
        upgradeFromShort("substantive")
    }

    /**
     * Our own stop point for a short wake, [SHORT_WAKE_WINDOW_MS] after
     * `startForeground`, ahead of Android's 3-minute `onTimeout` so a stalled
     * main thread cannot turn the timeout into an ANR. A session still running
     * here becomes `dataSync` (as it would have been from the start before
     * #921); if it cannot, it stops cleanly.
     */
    private suspend fun endShortWindow() {
        delay(SHORT_WAKE_WINDOW_MS)
        when (upgradeFromShort("window end")) {
            UpgradeResult.UPGRADED, UpgradeResult.NOT_SHORT, UpgradeResult.STOPPING -> Unit
            UpgradeResult.BUDGET_SPENT -> stopShortWake(budgetSpent = true)
            UpgradeResult.REFUSED -> stopShortWake(budgetSpent = false)
        }
    }

    private enum class UpgradeResult { UPGRADED, NOT_SHORT, STOPPING, BUDGET_SPENT, REFUSED }

    /**
     * The idle timeout already fired (its graceful shutdown is in flight) or we
     * stopped for a limit. Keyed on those flags rather than
     * [intentionalDisconnect], which a wake's reconnect refresh also sets.
     */
    private fun isShuttingDown(): Boolean = stoppedForTimeLimit || idleTimeoutManager.timeoutFired

    /**
     * Move a `shortService` wake to the long-run type (#921). Gated on our own
     * budget: Android skips its "time limit already exhausted" refusal for a
     * short-to-dataSync change and would instead time the session out at once.
     * Only attempted while battery-exempt starts were chosen, so Android allows
     * it; a refusal anyway (exemption revoked mid-session) leaves the wake short.
     */
    private fun upgradeFromShort(reason: String): UpgradeResult {
        val longType = longFgsType
        val blocked = when {
            !WakeFgsType.isShort(startedFgsType) -> UpgradeResult.NOT_SHORT
            isShuttingDown() -> UpgradeResult.STOPPING
            longType == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S ->
                UpgradeResult.REFUSED
            DataSyncBudget.isTimeLimited(longType, Build.VERSION.SDK_INT) &&
                !dataSyncBudget.canUpgrade() -> {
                Log.w(TAG, "Not upgrading short wake ($reason): budget spent or reset pending")
                // A reset owed to a real start is not a spent budget: stop
                // quietly, the next wake is a real start.
                if (dataSyncBudget.isRealStartDue()) {
                    UpgradeResult.REFUSED
                } else {
                    UpgradeResult.BUDGET_SPENT
                }
            }
            !startForegroundAs(longType) -> {
                crashReporter.log("fgs_short_upgrade_refused reason=$reason")
                UpgradeResult.REFUSED
            }
            else -> null
        }
        if (blocked != null) return blocked
        Log.i(TAG, "Short wake upgraded to type $longType ($reason)")
        startedFgsType = longType
        shortWindowJob?.cancel()
        shortWindowJob = null
        beginBudgetTracking(upgrade = true)
        if (budgetTracked) lifecycleScope.launch { enforceBudget() }
        return UpgradeResult.UPGRADED
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startForegroundAs(fgsType: Int): Boolean = try {
        val notification = ForegroundNotifier.build(this, stateMessage(tunnelClient.state.value))
        startForeground(NOTIFICATION_ID, notification, fgsType)
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        Log.w(TAG, "Upgrade from shortService refused", e)
        false
    }

    /** A short wake that cannot continue: stop inside the shortService window. */
    private fun stopShortWake(budgetSpent: Boolean) {
        Log.w(TAG, "Stopping short wake at the end of its window (budgetSpent=$budgetSpent)")
        stoppedForTimeLimit = true
        intentionalDisconnect = true
        releaseForeground()
        stopSelf()
        if (budgetSpent) FgsLimitNotifier.postLimitReachedNotification(this)
    }

    private fun endBudgetTracking() {
        if (!budgetTracked) return
        budgetTracked = false
        dataSyncBudget.noteStop()
    }

    /**
     * Attempts to enter the foreground. Returns true on success, false if the
     * Android 6-hour daily dataSync FGS budget is exhausted (API 31+). On
     * failure, a user-visible notification is posted explaining the situation.
     */
    private fun startForegroundSafely(): Boolean {
        val notification = ForegroundNotifier.build(this, "Connecting...")
        val longType = fgsTypeSelector.foregroundServiceType()
        longFgsType = longType
        // Re-read on every start: the user can grant or revoke it any time.
        val exempt = runCatching { batteryExemptionProbe.isExempt() }.getOrDefault(false)
        // Only a real dataSync start lets Android reset its total; take one
        // when a reset is due rather than a shortService start (#921 review).
        val realStartDue = exempt &&
            DataSyncBudget.isTimeLimited(longType, Build.VERSION.SDK_INT) &&
            dataSyncBudget.isRealStartDue()
        val fgsType =
            WakeFgsType.startType(longType, Build.VERSION.SDK_INT, exempt, realStartDue)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return startForegroundApi31OrHigher(notification, fgsType)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        startedFgsType = fgsType
        return true
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startForegroundApi31OrHigher(
        notification: android.app.Notification,
        fgsType: Int
    ): Boolean = try {
        startForeground(NOTIFICATION_ID, notification, fgsType)
        startedFgsType = fgsType
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        Log.w(
            TAG,
            "startForeground blocked — FGS daily time limit exhausted. " +
                "Posting user notification and stopping service.",
            e
        )
        if (DataSyncBudget.isTimeLimited(fgsType, Build.VERSION.SDK_INT) &&
            e.message?.contains(DataSyncBudget.TIME_LIMIT_REFUSAL_MARKER) == true
        ) {
            // Android only refuses this once it has recorded a timeout, even if
            // its onTimeout never reached us: end any hybrid override.
            dataSyncBudget.notePlatformRefusal()
        }
        FgsLimitNotifier.postLimitReachedNotification(this)
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (stoppedForTimeLimit) {
            Log.i(TAG, "Ignoring start command: service is stopping for the time limit")
            return START_NOT_STICKY
        }

        // Reset flags from any previous service instance — Koin singletons
        // and this service's own state may carry over from an idle-timeout stop.
        intentionalDisconnect = false
        idleTimeoutManager.resetTimeout()

        // Issue #414: the provider registry may not have loaded its DataStore-backed
        // enabled-state snapshot yet on a cold-start FCM wake. Suspend until it has,
        // then either bail out (no integrations) or proceed to connectToRelay().
        // Keep onStartCommand non-blocking by deferring the check to a coroutine.
        lifecycleScope.launch {
            providerRegistry.awaitReady()
            // Defensive reconcile (#510): now that the registry is ready, force
            // the foreground notification to match the tunnel's *current* state
            // before doing anything else. observeStateChanges() normally drives
            // this on every transition, and StateFlow replays its latest value
            // to new collectors — so a transition is not normally dropped. This
            // belt-and-suspenders pass guarantees that even if that Main-
            // dispatcher collector was momentarily starved (the #506 ANR repro),
            // a tunnel whose socket is already established can never be left
            // showing a stale "Connecting…". Reuses updateNotification() so the
            // copy stays identical.
            reconcileNotification()
            // Cached read on main: WakeDispatcher, the only start path, already
            // forced the one-time native load on the push receiver's
            // background thread before starting this service.
            if (!tlsStack.isAvailable) {
                // Fail closed (#865): never fall back to platform TLS. The
                // WebSocket factory would refuse anyway; stopping here keeps
                // the service from sitting in a reconnect loop.
                Log.e(TAG, "TLS stack unavailable, refusing to connect; stopping service")
                intentionalDisconnect = true
                stopSelf()
                return@launch
            }
            if (providerRegistry.enabledPaths().isEmpty()) {
                Log.i(TAG, "No integrations enabled, stopping service")
                stopSelf()
                return@launch
            }
            connectToRelay()
        }

        return START_NOT_STICKY
    }

    private suspend fun connectToRelay() {
        when (val action = WakeReconnectDecider.decide(tunnelClient, HEALTH_CHECK_TIMEOUT)) {
            WakeAction.AlreadyConnecting -> {
                Log.i(TAG, "Already connecting, skipping")
                return
            }
            is WakeAction.Reconnect -> {
                val currentState = tunnelClient.state.value
                if (action.wasStale) {
                    Log.w(TAG, "Tunnel reports ACTIVE but failed health check, reconnecting")
                } else if (currentState == TunnelState.ACTIVE) {
                    // Health check passed but relay sent FCM anyway — relay lost
                    // its WebSocket mapping (idle timeout, restart, etc.). See #243.
                    Log.w(
                        TAG,
                        "Tunnel health check passed but relay requested wake, reconnecting"
                    )
                }
                if (currentState == TunnelState.ACTIVE || currentState == TunnelState.CONNECTED) {
                    if (currentState == TunnelState.CONNECTED) {
                        Log.i(TAG, "Already connected, disconnecting first to refresh")
                    }
                    // Mark intentional so the state observer doesn't trigger reconnect
                    // during the brief DISCONNECTED window before we call connect() below.
                    intentionalDisconnect = true
                    try {
                        tunnelClient.disconnect()
                    } catch (e: CancellationException) {
                        // disconnect() is a suspend call, so the untyped catch
                        // below would otherwise swallow the scope shutting down
                        // and let the wake continue into connect() (#642 sweep).
                        throw e
                    } catch (_: Exception) {
                        // Best-effort
                    }
                }
            }
        }
        // Clear the flag before connecting so future unexpected disconnects
        // will be handled normally.
        intentionalDisconnect = false
        try {
            tunnelClient.connect(relayUrl)
            // Defensive reconcile (#510): connect() has returned, so the socket
            // is established and tunnelClient.state is CONNECTED. Reconcile the
            // notification directly rather than relying solely on the
            // observeStateChanges collector to observe that transition.
            reconcileNotification()
            connectPushReporter.reportOnConnect()
            triggerOpportunisticSecurityCheck()
        } catch (e: Exception) {
            // Same three-way policy as the session boundary below (#642). The
            // reconnect loop handles recovery; we still surface a *defect* on
            // the first connect because it often points at cert/provisioning
            // bugs that never self-heal — but a phone that woke with no network
            // (ConnectionFailed / IOException) is not one of those, and the
            // service being destroyed mid-connect is not a failure at all.
            crashReporter.reportTunnelFailure(TAG, "Failed to connect to relay", e)
        }
    }

    private suspend fun triggerOpportunisticSecurityCheck() {
        val lastCheck = securityCheckPreferences.lastCheckAt()
        val elapsed = System.currentTimeMillis() - lastCheck
        if (elapsed > STALE_CHECK_THRESHOLD_MS) {
            Log.i(TAG, "Last security check was ${elapsed / 3_600_000}h ago, triggering check")
            val request = OneTimeWorkRequestBuilder<SecurityCheckWorker>().build()
            WorkManager.getInstance(this).enqueueUniqueWork(
                SecurityCheckWorker.WORK_NAME + "_opportunistic",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }

    private suspend fun collectIncomingSessions() {
        tunnelClient.incomingSessions.collect { stream ->
            lifecycleScope.launch {
                Log.i(TAG, "New mux stream ${stream.id}, starting session handler")
                try {
                    sessionHandler.handleStream(stream)
                } catch (e: CancellationException) {
                    // Explicit and FIRST, so the broad clause below cannot take
                    // delivery of it. [reportTunnelFailure] would rethrow it
                    // anyway, but relying on that left this site looking like a
                    // cancellation swallow to every reader and to the #674
                    // gate. Stating it is cheaper than the note explaining why
                    // it is fine.
                    throw e
                } catch (e: Throwable) {
                    // Throwable, not Exception. An OutOfMemoryError raised while
                    // serving ONE session -- the bridge holds per-session
                    // buffers, and up to 32 streams share this process -- is an
                    // Error, so an `Exception` clause lets it past, fails the
                    // launched coroutine, and takes the whole foreground
                    // service down with it. One bad session must cost one
                    // session. The framing caps in HttpHeaderInjector are what
                    // make that unreachable from the header path; this is the
                    // boundary that makes it survivable from anywhere else.
                    //
                    // Three-way, not two (#642). Every exception used to become
                    // a non-fatal crash report here, which discarded the
                    // discrimination #616/#626/#630/#639/#643/#647 built inside
                    // the TLS layer: a peer aborting mid-handshake, this
                    // layer's own defects and plain cancellation all landed in
                    // the same channel. [reportTunnelFailure] already accepts a
                    // Throwable and classifies an unanticipated one as Defect,
                    // which is the right home for an OOM.
                    crashReporter.reportTunnelFailure(
                        TAG,
                        "Session handler failed for stream ${stream.id}",
                        e
                    )
                } finally {
                    Log.i(TAG, "Session ended for stream ${stream.id}")
                }
            }
        }
    }

    private suspend fun observeStateChanges() {
        tunnelClient.state.collect { state ->
            updateNotification(state)
            when (state) {
                TunnelState.CONNECTED -> {
                    reconnectJob?.cancel()
                    reconnectJob = null
                }
                TunnelState.DISCONNECTED -> {
                    if (idleTimeoutManager.timeoutFired) {
                        intentionalDisconnect = true
                    }
                    if (intentionalDisconnect) {
                        Log.i(TAG, "Intentional disconnect, stopping service")
                        stopSelf()
                    } else {
                        Log.w(TAG, "Unexpected disconnect, attempting reconnect")
                        launchReconnect()
                    }
                }
                else -> { /* no action */ }
            }
        }
    }

    /**
     * Android 15+ enforces a cumulative ~6h-per-24h limit on `dataSync`
     * foreground services. When that budget is exhausted *while the service is
     * running*, the system calls this and requires us to stop within a couple
     * seconds — otherwise it kills the process with
     * `ForegroundServiceDidNotStopInTimeException` (#450, #451).
     *
     * This is the run-time mirror of the start-time
     * `ForegroundServiceStartNotAllowedException` already handled in
     * [startForegroundSafely]: post the same user-visible notification, suppress
     * reconnect, and stop. The next FCM wake retries once the platform frees
     * the budget back up.
     *
     * With [enforceBudget] stopping us first, this should not fire at all.
     * When it does (#826), the order matters: `stopForeground(REMOVE)` drops the
     * time-limited type synchronously even if destruction is deferred, then
     * `stopSelf()`, and only then the bookkeeping and the notification, so
     * nothing delays the two calls that cancel the platform's crash timer. The
     * timestamps are read first, and the breadcrumb records how far this was
     * from our own computed limit.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (WakeFgsType.isShort(fgsType)) {
            onShortServiceTimeout()
            return
        }
        val elapsedRealtimeMs = SystemClock.elapsedRealtime()
        val uptimeMs = SystemClock.uptimeMillis()
        stoppedForTimeLimit = true
        intentionalDisconnect = true
        releaseForeground()
        stopSelf()
        val report = dataSyncBudget.noteOnTimeout(elapsedRealtimeMs, uptimeMs)
        Log.w(TAG, "FGS time limit reached (fgsType=$fgsType); ${report.toBreadcrumb()}")
        crashReporter.log("${report.toBreadcrumb()} fgsType=$fgsType")
        endBudgetTracking()
        FgsLimitNotifier.postLimitReachedNotification(this)
    }

    /**
     * Android's 3-minute `shortService` cap was reached (#921): our own
     * [endShortWindow] did not get to run first. Stop at once, the two
     * platform calls first, as for the `dataSync` timeout. This is not the
     * daily limit, so no budget record and no "paused" notification.
     */
    private fun onShortServiceTimeout() {
        stoppedForTimeLimit = true
        intentionalDisconnect = true
        releaseForeground()
        stopSelf()
        Log.w(TAG, "shortService timeout reached; stopped")
        crashReporter.log("fgs_short_onTimeout")
    }

    override fun onDestroy() {
        Log.i(TAG, "TunnelForegroundService destroyed")
        // Nothing may render the foreground id from here on, and anything
        // already rendered there after the foreground was released goes (#774).
        foregroundReleased = true
        getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        intentionalDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        endBudgetTracking()
        lifecycleScope.launch {
            gracefulTunnelShutdown(mcpSession, tunnelClient)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    /**
     * Defensive reconcile of the foreground notification against the tunnel's
     * current ground-truth state (#510). Reads [TunnelClient.state]'s latest
     * value and re-renders the notification via [updateNotification] so the
     * copy is identical to the collector-driven path. Called from hooks that
     * can't be missed (post-`awaitReady` on every wake, and immediately after a
     * successful `connect()`), so a starved/non-replayed [observeStateChanges]
     * emission can never leave a live tunnel stuck on "Connecting…".
     */
    private fun reconcileNotification() {
        updateNotification(tunnelClient.state.value)
    }

    private fun stateMessage(state: TunnelState): String = when (state) {
        TunnelState.DISCONNECTED -> "Disconnected"
        TunnelState.CONNECTING -> "Connecting..."
        TunnelState.CONNECTED -> "Connected"
        TunnelState.ACTIVE -> "Active session"
        TunnelState.DISCONNECTING -> "Disconnecting..."
    }

    /** `stopForeground(REMOVE)`, and no re-rendering of its notification after (#774). */
    private fun releaseForeground() {
        foregroundReleased = true
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification(state: TunnelState) {
        // Once released, the id belongs to no service: a render here would be
        // a stale ongoing notification that outlives us (#774).
        if (foregroundReleased) return
        val message = stateMessage(state)
        // Update the foreground notification in place via the same id passed to
        // startForeground(). Android treats a NotificationManager.notify() with
        // the FGS id as an update to the ongoing notification.
        val notification = ForegroundNotifier.build(this, message)
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun launchReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = lifecycleScope.launch {
            val startTime = SystemClock.elapsedRealtime()
            var delayMs = INITIAL_RECONNECT_DELAY_MS
            while (true) {
                val elapsed = SystemClock.elapsedRealtime() - startTime
                if (elapsed >= RECONNECT_GIVE_UP_MS) {
                    Log.w(TAG, "Reconnect attempts exceeded ${RECONNECT_GIVE_UP_MS}ms, giving up")
                    intentionalDisconnect = true
                    stopSelf()
                    return@launch
                }
                Log.i(TAG, "Reconnecting in ${delayMs}ms")
                delay(delayMs)
                try {
                    tunnelClient.connect(relayUrl)
                    Log.i(TAG, "Reconnect succeeded")
                    connectPushReporter.reportOnConnect()
                    return@launch
                } catch (e: CancellationException) {
                    // Not a failed attempt: the loop is being torn down. Logging
                    // it as one is the same conflation as #642, one level down.
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Reconnect attempt failed", e)
                }
                delayMs = (delayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
        }
    }

    companion object {
        private const val TAG = "TunnelForegroundService"
        const val NOTIFICATION_ID = 1

        private const val INITIAL_RECONNECT_DELAY_MS = 1_000L
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val RECONNECT_GIVE_UP_MS = 5 * 60 * 1000L
        private const val STALE_CHECK_THRESHOLD_MS = 6 * 60 * 60 * 1000L

        /**
         * How long a `shortService` wake runs before we upgrade or stop it:
         * a minute ahead of Android's 3-minute cap, which covers the worst
         * main-thread stall seen (#542, ~60s). Quick wakes end at the ~30s
         * quick-disconnect, far inside it.
         */
        const val SHORT_WAKE_WINDOW_MS = 2 * 60_000L

        /**
         * How long to wait for a mux-level Pong before declaring the tunnel
         * dead on an FCM wake. Kept short because the user-facing Claude
         * request is already stalled; we'd rather reconnect than wait.
         */
        private val HEALTH_CHECK_TIMEOUT = 2.seconds

        fun createWakeLock(service: TunnelForegroundService): WakeLockHandle {
            val pm = service.getSystemService(PowerManager::class.java)
            val lock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "rousecontext:tunnel"
            )
            return RealWakeLockHandle(lock)
        }
    }
}
