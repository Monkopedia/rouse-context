package com.rousecontext.integrations.external

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class ProviderMcpClientTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @Test
    fun `a call failed by the connection closing already sees the connection as closed`() =
        runBlocking {
            // Dispatchers.Unconfined resumes the failed caller INLINE, inside
            // the close handling. Whatever it observes there is what a real
            // caller racing on another thread could observe: if pending calls
            // were failed before the connection was marked closed, the caller
            // would see a live connection, reuse it and fail as "stopped".
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (rouseEnd, providerEnd) = FakeProvider.loopbackPair()
            val client =
                ProviderMcpClient(rouseEnd.getInputStream(), rouseEnd.getOutputStream(), scope)
            client.start()
            val seenClosed = AtomicReference<Boolean?>(null)
            val failed = CompletableDeferred<Unit>()
            scope.launch(Dispatchers.Unconfined) {
                try {
                    client.request("tools/list", JsonObject(emptyMap()), timeoutMs = 20_000)
                } catch (_: ProviderMcpClient.ConnectionClosedException) {
                    seenClosed.set(client.isClosed)
                    failed.complete(Unit)
                }
            }
            // The provider goes away: EOF closes the client.
            providerEnd.getInputStream().read(ByteArray(1024)) // the request arrived
            // Let the caller get back from the write and park in its wait for
            // the reply, so the close below is what resumes it (inline).
            delay(500)
            providerEnd.close()
            withTimeout(10_000) { failed.await() }
            assertEquals(true, seenClosed.get())
            scope.cancel()
        }
}
