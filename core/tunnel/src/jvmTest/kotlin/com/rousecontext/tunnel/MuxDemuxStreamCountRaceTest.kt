package com.rousecontext.tunnel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Regression tests for issue #814: [MuxDemux.activeStreamCount] was updated
 * with a non-atomic read-then-write from two dispatchers (OPEN on the inbound
 * consumer, local close on the session handler). A lost decrement pinned the
 * tunnel ACTIVE, holding the wakelock and never arming the idle timer.
 */
class MuxDemuxStreamCountRaceTest {

    @Test
    fun concurrentOpenAndLocalCloseLeaveCountAtZero() = runBlocking {
        repeat(ROUNDS) { round ->
            val demux = MuxDemux()
            demux.maxStreams = Int.MAX_VALUE
            demux.onOutgoingFrame = { /* swallow CLOSE frames */ }

            coroutineScope {
                // Close every stream on IO as soon as it is emitted, fanned out
                // so several closes race each other as well as the opens.
                launch(Dispatchers.IO) {
                    coroutineScope {
                        demux.incomingStreams.take(STREAMS_PER_ROUND).collect { stream ->
                            launch(Dispatchers.IO) { stream.close() }
                        }
                    }
                }
                withContext(Dispatchers.Default) {
                    for (i in 1..STREAMS_PER_ROUND) {
                        demux.handleFrame(MuxFrame.Open(i.toUInt()))
                    }
                }
            }

            assertEquals(
                0,
                demux.activeStreamCount.value,
                "round $round: every opened stream was closed, count must be 0"
            )
        }
    }

    @Test
    fun localCloseThatThrowsStillDecrements() = runBlocking {
        val demux = MuxDemux()
        // A transport failure that is not an Exception (so the best-effort
        // catch in close() does not swallow it) must not skip the decrement.
        demux.onOutgoingFrame = { throw TransportBlewUp() }

        val streamReady = CompletableDeferred<MuxStreamImpl>()
        launch { streamReady.complete(demux.incomingStreams.first()) }
        demux.handleFrame(MuxFrame.Open(streamId = 3u))
        val stream = streamReady.await()
        assertEquals(1, demux.activeStreamCount.value)

        assertFailsWith<TransportBlewUp> { stream.close() }

        assertTrue(stream.isClosed)
        assertEquals(0, demux.activeStreamCount.value, "exceptional close must decrement")
        coroutineContext.cancelChildren()
    }

    @Test
    fun countMatchesOpenStreamsAfterQuietTeardown() = runBlocking {
        val demux = MuxDemux()
        demux.onOutgoingFrame = { }
        val seen = CompletableDeferred<Unit>()
        launch {
            demux.incomingStreams.take(2).collect { }
            seen.complete(Unit)
        }
        demux.handleFrame(MuxFrame.Open(streamId = 1u))
        demux.handleFrame(MuxFrame.Open(streamId = 2u))
        seen.await()
        assertEquals(2, demux.activeStreamCount.value)

        demux.closeAllQuietly()
        assertEquals(0, demux.activeStreamCount.value)
        coroutineContext.cancelChildren()
    }

    private class TransportBlewUp : Error("transport blew up")

    private companion object {
        const val ROUNDS = 10
        const val STREAMS_PER_ROUND = 20_000
    }
}
