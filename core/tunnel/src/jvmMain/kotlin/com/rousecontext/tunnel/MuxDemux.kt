package com.rousecontext.tunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Multiplexer/demultiplexer that manages streams over a single connection.
 *
 * Accepts raw frames from the wire, routes DATA to the correct stream,
 * handles OPEN/CLOSE/ERROR lifecycle, echoes PING as PONG, and provides a
 * flow of new streams plus a [StateFlow] of active stream counts.
 *
 * The [activeStreamCount] used to live in `TunnelClientImpl` via a per-stream
 * wrapper (`StreamCloseTracker`) that counted only local `stream.close()`
 * calls. This missed peer-initiated `MuxFrame.Close` frames, which kept the
 * tunnel stuck in ACTIVE forever under half-open-socket conditions (see
 * issue #179). The counter lives here now so every open and every close —
 * local, peer, or error-driven — is accounted for in one place.
 *
 * Thread-safe: the stream map and [activeStreamCount] are guarded by one plain
 * monitor ([streamsLock]), and the count is always re-derived from the map's
 * size inside that monitor, so the two cannot diverge. The count used to be a
 * read-then-write on a [MutableStateFlow] from two dispatchers (OPEN on the
 * inbound consumer, local close on the session handler), which could lose a
 * decrement and pin the tunnel ACTIVE (issue #814). A monitor rather than a
 * [kotlinx.coroutines.sync.Mutex] because [closeAllQuietly] is non-suspend and
 * every critical section here is short and never suspends.
 */
class MuxDemux(private val log: (LogLevel, String) -> Unit = { _, _ -> }) {

    private val streams = mutableMapOf<UInt, MuxStreamImpl>()
    private val streamsLock = Any()
    private val incomingChannel = Channel<MuxStreamImpl>(Channel.BUFFERED)

    private val _activeStreamCount = MutableStateFlow(0)

    /** Number of currently open mux streams (open frames received minus closes). */
    val activeStreamCount: StateFlow<Int> get() = _activeStreamCount.asStateFlow()

    /**
     * Flow of newly opened streams (from remote OPEN frames).
     */
    val incomingStreams: Flow<MuxStreamImpl>
        get() = incomingChannel.receiveAsFlow()

    /**
     * Maximum number of concurrent streams. OPEN frames beyond this limit
     * are rejected with an ERROR frame.
     */
    var maxStreams: Int = MAX_CONCURRENT_STREAMS

    /**
     * Pending Ping waiters keyed by nonce. Populated by [sendPingAwaitPong];
     * resolved by incoming PONG frames whose nonce matches.
     */
    private val pendingPings = mutableMapOf<ULong, CompletableDeferred<Unit>>()

    /**
     * Process an incoming frame from the wire.
     *
     * - OPEN: creates a new stream, emits it on [incomingStreams], and
     *   increments [activeStreamCount]
     * - DATA: routes payload to the matching stream
     * - CLOSE: tears down the matching stream and decrements [activeStreamCount]
     * - ERROR: propagates error and decrements [activeStreamCount]
     * - PING: immediately echoes a PONG with the same nonce via [onOutgoingFrame]
     * - PONG: completes a pending [sendPingAwaitPong] waiter, if any
     *
     * Unknown stream IDs for DATA/CLOSE/ERROR are silently ignored.
     * OPEN frames are rejected with an ERROR frame if the stream limit is exceeded.
     *
     * **Callers MUST invoke this from a single coroutine, in wire order.** The
     * mutex above makes the stream map safe against concurrent access, but it
     * does not make delivery ordered: concurrent callers race to reach it and
     * to reach [MuxStreamImpl.receiveData] afterwards, which reorders DATA on
     * the stream. [MuxStream] promises wire order; see issue #562 and
     * `TunnelClientImpl`'s single-consumer inbound queue.
     */
    suspend fun handleFrame(frame: MuxFrame) {
        when (frame) {
            is MuxFrame.Open -> handleOpen(frame)
            is MuxFrame.Data -> {
                val stream = synchronized(streamsLock) { streams[frame.streamId] }
                stream?.receiveData(frame.payload)
            }
            is MuxFrame.Close -> {
                removeStream(frame.streamId)?.receiveClose()
            }
            is MuxFrame.Error -> {
                removeStream(frame.streamId)?.receiveError(frame.errorCode, frame.message)
            }
            is MuxFrame.Ping -> handlePing(frame)
            is MuxFrame.Pong -> handlePong(frame)
        }
    }

    private suspend fun handleOpen(frame: MuxFrame.Open) {
        // The count is published inside the lock, BEFORE emitting, so callers
        // observing activeStreamCount alongside incomingStreams never see a
        // stream with count == 0.
        val stream = synchronized(streamsLock) {
            if (streams.size >= maxStreams) {
                null
            } else {
                val s = MuxStreamImpl(
                    id = frame.streamId,
                    onLocalClose = { removeStream(frame.streamId) }
                ) { outFrame -> onOutgoingFrame?.invoke(outFrame) }
                streams[frame.streamId] = s
                _activeStreamCount.value = streams.size
                s
            }
        }
        if (stream != null) {
            incomingChannel.send(stream)
        } else {
            log(
                LogLevel.WARN,
                "MuxDemux: rejecting stream ${frame.streamId}, " +
                    "limit $maxStreams reached"
            )
            onOutgoingFrame?.invoke(
                MuxFrame.Error(
                    frame.streamId,
                    MuxErrorCode.STREAM_REFUSED,
                    "Too many open streams"
                )
            )
        }
    }

    private suspend fun handlePing(frame: MuxFrame.Ping) {
        // Echo the nonce back immediately. We do not touch the stream map:
        // Ping/Pong ride on reserved stream_id=0 and MUST NOT allocate a stream.
        onOutgoingFrame?.invoke(MuxFrame.Pong(frame.nonce))
    }

    private suspend fun handlePong(frame: MuxFrame.Pong) {
        val waiter = synchronized(pendingPings) { pendingPings.remove(frame.nonce) }
        waiter?.complete(Unit)
    }

    /**
     * Send a Ping and suspend until a matching Pong arrives or [timeoutMillis]
     * elapses. Returns true if a Pong arrived in time.
     *
     * The optional [nonce] exists for tests; production code should leave it
     * unset so a fresh random nonce is generated.
     *
     * The **caller's** cancellation propagates rather than reading as a missed
     * Pong (issue #646). This is the lowest frame in the keepalive stack, so it
     * is the one that has to get this right: the guards above it in
     * `TunnelClientImpl.runKeepaliveLoop` / `healthCheck`, and the one #650
     * added in `WakeReconnectDecider`, are all unreachable while this frame
     * converts cancellation into `false`.
     *
     * Not every `CancellationException` here is the caller's, which is why the
     * catch below tests the job rather than the exception type. [closeAllQuietly]
     * *cancels* each pending ping waiter when the transport dies (issue #230),
     * and that must still surface as a failed health check -- a dead relay is
     * not a cancelled caller. `ensureActive` is what separates the two.
     */
    suspend fun sendPingAwaitPong(timeoutMillis: Long, nonce: ULong = randomNonce()): Boolean {
        val send = onOutgoingFrame ?: return false
        val waiter = CompletableDeferred<Unit>()
        synchronized(pendingPings) { pendingPings[nonce] = waiter }
        return try {
            send(MuxFrame.Ping(nonce))
            withTimeoutOrNull(timeoutMillis) { waiter.await() } != null
        } catch (_: CancellationException) {
            // MUST stay above the broad catch: CancellationException is an
            // Exception on the JVM, so catching Exception alone turned a scope
            // teardown into a missed Pong (#646). But `closeAllQuietly` cancels
            // the waiter on a dead transport (#230), which must still read as a
            // missed Pong -- so propagate only when it is *this* coroutine that
            // was cancelled. `withTimeoutOrNull` handles its own timeout by
            // returning null, so it never lands here.
            currentCoroutineContext().ensureActive()
            false
        } catch (_: Exception) {
            false
        } finally {
            synchronized(pendingPings) { pendingPings.remove(nonce) }
        }
    }

    /**
     * Remove [streamId] from the map and re-derive [activeStreamCount] from the
     * map's size, atomically. Used by peer CLOSE/ERROR and by local
     * [MuxStreamImpl.close]; whichever path reaches the entry first accounts
     * for it, and the others are no-ops.
     */
    private fun removeStream(streamId: UInt): MuxStreamImpl? = synchronized(streamsLock) {
        streams.remove(streamId)?.also { _activeStreamCount.value = streams.size }
    }

    /** Empty the map and publish a zero count, atomically. */
    private fun takeAllStreams(): List<MuxStreamImpl> = synchronized(streamsLock) {
        val list = streams.values.toList()
        streams.clear()
        _activeStreamCount.value = 0
        list
    }

    /**
     * Gracefully close all streams (sending CLOSE frames) and clean up resources.
     */
    suspend fun closeAll() {
        for (stream in takeAllStreams()) {
            stream.close()
        }
        incomingChannel.close()
        failAllPendingPings()
    }

    /**
     * Tear down all streams without sending CLOSE frames.
     * Used during error cleanup when the transport is already broken.
     */
    fun closeAllQuietly() {
        for (stream in takeAllStreams()) {
            stream.closeQuietly()
        }
        incomingChannel.close()
        // Cancel pending ping waiters so any in-flight healthCheck() reports the
        // tunnel as dead rather than alive. Cancellation-only is deliberate: if
        // we also called complete(Unit), the completion would win and the waiter
        // would observe a successful pong (see issue #230).
        failAllPendingPings()
    }

    /**
     * Cancel and drop every pending ping waiter. Every access to
     * [pendingPings] uses the same monitor; it previously mixed a Mutex (send
     * path) with `synchronized` (here), which do not exclude each other.
     */
    private fun failAllPendingPings() {
        val waiters = synchronized(pendingPings) {
            val list = pendingPings.values.toList()
            pendingPings.clear()
            list
        }
        waiters.forEach { it.cancel() }
    }

    /**
     * Callback invoked when a stream wants to send a frame.
     * This is wired to the transport layer by the caller.
     */
    var onOutgoingFrame: (suspend (MuxFrame) -> Unit)? = null

    companion object {
        /** Default maximum number of concurrent streams per connection. */
        const val MAX_CONCURRENT_STREAMS = 100

        private fun randomNonce(): ULong {
            // kotlin.random.Random.nextLong gives Long; reinterpret as ULong.
            return kotlin.random.Random.nextLong().toULong()
        }
    }
}
