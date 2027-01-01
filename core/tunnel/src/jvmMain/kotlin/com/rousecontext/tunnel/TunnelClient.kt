package com.rousecontext.tunnel

import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Client interface for the relay tunnel.
 *
 * Manages the connection to the relay server and exposes incoming
 * mux sessions as a flow of [MuxStream].
 */
interface TunnelClient {
    /** Current connection state. */
    val state: StateFlow<TunnelState>

    /**
     * The cause of each teardown that happens after [connect] has succeeded:
     * the relay closing the WebSocket, a transport failure, a wedged or
     * failing inbound frame handler, or exhausted keepalive Pings. Every
     * emission coincides with the client moving to [TunnelState.DISCONNECTED].
     *
     * Connect failures are thrown from [connect], not emitted here.
     */
    val errors: SharedFlow<TunnelError>

    /** Connect to the relay server at the given URL. */
    suspend fun connect(url: String)

    /** Gracefully disconnect. */
    suspend fun disconnect()

    /**
     * Send the device's FCM token to the relay so it can send push wakeups.
     *
     * Must be called after [connect] succeeds (i.e. when [state] is [TunnelState.CONNECTED]).
     * Safe to call multiple times (e.g. when the FCM token refreshes).
     */
    suspend fun sendFcmToken(token: String)

    /**
     * Send the device's push endpoint to the relay so it can deliver wakeups.
     *
     * Generalises [sendFcmToken] for the `foss` flavor (issue #463): a foss
     * device wakes via UnifiedPush, whose push target is an endpoint URL rather
     * than an FCM token. [kind] discriminates the backend (`"unifiedpush"`),
     * [value] is the endpoint URL. Emits the relay's `push_endpoint` WS message
     * (parsed in `ws.rs`).
     *
     * Must be called after [connect] succeeds. Safe to call repeatedly (e.g.
     * when the UnifiedPush distributor rotates the endpoint).
     */
    suspend fun sendPushEndpoint(kind: String, value: String)

    /**
     * Actively probe whether the tunnel is alive.
     *
     * Sends an application-layer Ping on the mux channel and waits up to
     * [timeout] for the matching Pong. Returns true iff a Pong arrived before
     * the deadline.
     *
     * Callers should prefer this over reading [state] when they need a
     * ground-truth check (e.g. on FCM wake, before deciding to skip reconnect).
     * A half-open TCP socket will happily sit in [TunnelState.ACTIVE] while
     * silently eating packets; a Ping with a bounded deadline is the only
     * reliable way to catch that.
     *
     * Returns false if the tunnel is not currently connected, if the write
     * fails, or if no Pong arrives within [timeout]. After a false result the
     * caller should tear down and reconnect the tunnel.
     */
    suspend fun healthCheck(timeout: Duration): Boolean

    /**
     * Flow of incoming mux sessions.
     *
     * Each emission is a [MuxStream] representing a new session opened
     * by a remote MCP client via the relay.
     */
    val incomingSessions: Flow<MuxStream>
}
