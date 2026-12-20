package com.rousecontext.work

import com.rousecontext.tunnel.TunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/**
 * Disconnects the tunnel once a wake cycle has gone [timeoutProvider] without
 * useful work.
 *
 * The deadline is anchored at the last *useful* activity, not at the last
 * stream (#774). A cycle's deadline starts when it enters CONNECTED, and only
 * these move it:
 *  - a completed, authenticated MCP request ([SessionActivityTracker.activity],
 *    which `tools/call` also feeds);
 *  - the owner approving or denying an OAuth authorization ([ownerDecisions]).
 *    A client creating or polling one does not count: that needs no token.
 * A stream that ends without completing a request (a retry that failed the
 * TLS handshake, was refused, or dropped) does not. Before #774 every
 * ACTIVE -> CONNECTED transition re-armed the full timeout, so a client
 * retrying every 13s held one wake in the foreground for almost six hours.
 *
 * The timer never fires while a stream is open (ACTIVE): a long request in
 * flight is not cut off. If the deadline passed during the stream, it fires
 * as soon as the tunnel is back at CONNECTED. While an authorization awaits
 * the owner ([authorizationPending]), the deadline is pushed back instead of
 * firing, so a device-code client polling `/token` keeps its tunnel. Creating
 * an authorization needs no token, so that hold is capped at
 * [MAX_AUTHORIZATION_HOLD_MS] per wake cycle however many requests are made.
 *
 * When a full wake cycle (CONNECTED -> ... -> DISCONNECTED) completes, the
 * optional [recorder] is notified so the app can track spurious wakes (wake
 * cycles that never reached ACTIVE).
 *
 * @param timeoutProvider Supplies the idle timeout in milliseconds, read each
 *   time the deadline is (re)started so a user setting change takes effect
 *   without restarting the service. Returning `null` means the idle timeout is
 *   disabled. The `substantive` argument reports whether this wake cycle has
 *   issued at least one `tools/call` (see [activityTracker]): callers use it to
 *   choose the long "Idle timeout" for substantive cycles versus the short
 *   "Quick disconnect" timeout for discovery-only or spurious wakes, so a
 *   lightweight wake does not burn the Android 15 dataSync budget (6h/24h).
 * @param onTimeout Called when the idle timeout fires.
 * @param recorder Optional sink for wake-cycle observability.
 * @param activityTracker Shared per-cycle signal. The session layer feeds it
 *   completed requests and `tools/call`s; this manager reads it and resets it
 *   when the wake cycle ends.
 * @param authorizationPending True while an OAuth authorization (device code
 *   or authorization code) awaits the owner's decision.
 * @param ownerDecisions Emits when the owner approves or denies an
 *   authorization. Must not replay on collection.
 */
class IdleTimeoutManager(
    private val timeoutProvider: suspend (substantive: Boolean) -> Long?,
    private val onTimeout: suspend () -> Unit,
    private val recorder: SpuriousWakeRecorder? = null,
    private val activityTracker: SessionActivityTracker = SessionActivityTracker(),
    private val authorizationPending: () -> Boolean = { false },
    private val ownerDecisions: Flow<Any?> = emptyFlow()
) {

    /** True after the idle timeout has fired. Reset on each new observe() call. */
    @Volatile
    var timeoutFired: Boolean = false
        private set

    /** Reset the timeout flag so FCM wake can restart the service after idle shutdown. */
    fun resetTimeout() {
        timeoutFired = false
    }

    /**
     * Collects [stateFlow] and manages the idle timer.
     * Suspends until cancelled.
     */
    suspend fun observe(stateFlow: StateFlow<TunnelState>) {
        timeoutFired = false
        // Start each observe() from a clean substantiveness slate so a leftover
        // flag from a prior service incarnation cannot pin the long timeout.
        activityTracker.reset()

        coroutineScope {
            val cycle = Cycle(this, stateFlow)
            launch { activityTracker.activity.drop(1).collect { cycle.onUsefulActivity() } }
            launch { ownerDecisions.collect { cycle.onUsefulActivity() } }

            stateFlow.collect { state ->
                when (state) {
                    TunnelState.CONNECTED -> {
                        cycle.start()
                        cycle.fireIfDue()
                    }
                    TunnelState.ACTIVE -> {
                        cycle.start()
                        cycle.hasBeenActive = true
                    }
                    TunnelState.DISCONNECTED -> {
                        if (cycle.started) {
                            recorder?.recordWakeCycle(hadActiveStream = cycle.hasBeenActive)
                        }
                        cycle.end()
                        // Next wake cycle starts fresh; a tools/call must arrive
                        // again to earn the long idle timeout.
                        activityTracker.reset()
                    }
                    TunnelState.CONNECTING, TunnelState.DISCONNECTING -> {
                        // Transitional states; no timer action.
                    }
                }
            }
        }
    }

    /**
     * One wake cycle's deadline. Confined to the [observe] coroutine's
     * dispatcher, like the collectors that drive it.
     */
    private inner class Cycle(
        private val scope: CoroutineScope,
        private val stateFlow: StateFlow<TunnelState>
    ) {
        var started = false
            private set
        var hasBeenActive = false

        /** Pending-authorization hold spent this cycle; capped, never reset mid-cycle. */
        private var authorizationHoldMs = 0L

        /** The last deadline check found an authorization pending. */
        private var authorizationHolding = false

        /** The deadline has passed, but a stream was open; fire at CONNECTED. */
        private var due = false
        private var deadlineJob: Job? = null

        /** First CONNECTED or ACTIVE of the cycle anchors the deadline. */
        fun start() {
            if (started) return
            started = true
            restartDeadline()
        }

        fun onUsefulActivity() {
            if (started) restartDeadline()
        }

        fun end() {
            deadlineJob?.cancel()
            deadlineJob = null
            started = false
            hasBeenActive = false
            due = false
            authorizationHoldMs = 0L
        }

        suspend fun fireIfDue() {
            if (!due || timeoutFired) return
            due = false
            timeoutFired = true
            onTimeout()
        }

        /**
         * How much longer to hold the tunnel at a deadline, or null to let it
         * fire. Owner still deciding: hold for the polling client. When a hold
         * ends (decided, or expired), give one more timeout for the code
         * exchange, in case the decision lands on the same tick as this check.
         * Both count against the cycle's [MAX_AUTHORIZATION_HOLD_MS].
         */
        private fun nextAuthorizationHold(timeoutMillis: Long): Long? {
            val left = MAX_AUTHORIZATION_HOLD_MS - authorizationHoldMs
            val pending = authorizationPending()
            if (left <= 0 || (!pending && !authorizationHolding)) return null
            authorizationHolding = pending
            val hold = minOf(timeoutMillis, left)
            authorizationHoldMs += hold
            return hold
        }

        private fun restartDeadline() {
            deadlineJob?.cancel()
            due = false
            deadlineJob = scope.launch {
                // Read fresh on each restart: a tools/call that just landed
                // earns the long timeout. null = disabled: never fire.
                val timeoutMillis =
                    timeoutProvider(activityTracker.isSubstantive()) ?: return@launch
                authorizationHolding = false
                var wait: Long? = timeoutMillis
                while (wait != null) {
                    delay(wait)
                    wait = nextAuthorizationHold(timeoutMillis)
                }
                due = true
                if (stateFlow.value == TunnelState.CONNECTED) fireIfDue()
            }
        }
    }

    companion object {
        /**
         * Most a wake cycle is held open for pending OAuth authorizations
         * (#774): one authorization TTL (`AUTH_REQUEST_TTL_MS`, and the device
         * code's 600s `expires_in`). Creating a request needs no token, so
         * without a cap a request every few minutes would hold the tunnel
         * forever. An owner who approves inside it completes sign-in on the
         * same tunnel; a later approval is picked up on the next wake.
         */
        const val MAX_AUTHORIZATION_HOLD_MS = 10 * 60_000L
    }
}
