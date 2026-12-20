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
 *  - an OAuth authorization changing state ([authorizationActivity]): a client
 *    asking for approval, or the owner deciding.
 * A stream that ends without completing a request (a retry that failed the
 * TLS handshake, was refused, or dropped) does not. Before #774 every
 * ACTIVE -> CONNECTED transition re-armed the full timeout, so a client
 * retrying every 13s held one wake in the foreground for almost six hours.
 *
 * The timer never fires while a stream is open (ACTIVE): a long request in
 * flight is not cut off. If the deadline passed during the stream, it fires
 * as soon as the tunnel is back at CONNECTED. While an authorization awaits
 * the owner ([authorizationPending]), the deadline is pushed back instead of
 * firing, so a device-code client polling `/token` keeps its tunnel; pending
 * requests expire on their own after 10 minutes, which bounds this.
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
 * @param authorizationActivity Emits when the set of pending authorizations
 *   changes. Must not replay a current value on collection.
 */
class IdleTimeoutManager(
    private val timeoutProvider: suspend (substantive: Boolean) -> Long?,
    private val onTimeout: suspend () -> Unit,
    private val recorder: SpuriousWakeRecorder? = null,
    private val activityTracker: SessionActivityTracker = SessionActivityTracker(),
    private val authorizationPending: () -> Boolean = { false },
    private val authorizationActivity: Flow<Any?> = emptyFlow()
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
            launch { authorizationActivity.collect { cycle.onUsefulActivity() } }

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
        }

        suspend fun fireIfDue() {
            if (!due || timeoutFired) return
            due = false
            timeoutFired = true
            onTimeout()
        }

        private fun restartDeadline() {
            deadlineJob?.cancel()
            due = false
            deadlineJob = scope.launch {
                while (true) {
                    // Read fresh each time: a tools/call that just landed
                    // earns the long timeout. null = disabled: never fire.
                    val timeoutMillis =
                        timeoutProvider(activityTracker.isSubstantive()) ?: return@launch
                    delay(timeoutMillis)
                    // Owner still deciding on an authorization: wait another
                    // full timeout rather than drop the polling client.
                    if (!authorizationPending()) break
                }
                due = true
                if (stateFlow.value == TunnelState.CONNECTED) fireIfDue()
            }
        }
    }
}
