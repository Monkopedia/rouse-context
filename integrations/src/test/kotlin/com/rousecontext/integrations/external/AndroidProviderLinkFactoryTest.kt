package com.rousecontext.integrations.external

import android.app.Application
import android.content.ComponentName
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.provider.IMcpProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The real binder handshake in [AndroidProviderLinkFactory], against a fake
 * `IMcpProvider` stub: the protocol-version check refuses before `connect()`,
 * and a `protocolVersion()` that never returns cannot hold the caller.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidProviderLinkFactoryTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val component = ComponentName("com.example.provider", "com.example.provider.Service")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val release = CountDownLatch(1)

    @After
    fun tearDown() {
        release.countDown()
        scope.cancel()
    }

    private class StubProvider(private val version: () -> Int) : IMcpProvider.Stub() {
        val connectCalled = AtomicBoolean(false)
        override fun protocolVersion(): Int = version()
        override fun connect(socket: ParcelFileDescriptor?) {
            connectCalled.set(true)
        }
    }

    private fun install(stub: StubProvider) {
        shadowOf(app).setComponentNameAndServiceForBindService(component, stub)
    }

    /** Runs [open] off the main thread while the main looper delivers onServiceConnected. */
    private fun open(timeoutMs: Long): Result<ProviderLink> = runBlocking {
        val factory = AndroidProviderLinkFactory(app, component, "Fake", scope, timeoutMs)
        val result = async(Dispatchers.IO) { runCatching { factory.open() } }
        while (!result.isCompleted) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
        result.await()
    }

    @Test
    fun `a provider speaking another protocol version is refused before connect`() {
        val stub = StubProvider { 2 }
        install(stub)
        val failure = open(timeoutMs = 5_000).exceptionOrNull()
        assertTrue("$failure", failure is ProviderException.UnsupportedProtocol)
        assertTrue(
            failure!!.message!!,
            failure.message!!.contains("newer version of Rouse Context")
        )
        assertFalse("connect() must not be called", stub.connectCalled.get())
        assertEquals(1, shadowOf(app).unboundServiceConnections.size)
    }

    @Test
    fun `an outdated provider is told to update`() {
        install(StubProvider { 0 })
        val failure = open(timeoutMs = 5_000).exceptionOrNull()
        assertTrue(failure!!.message!!, failure.message!!.contains("Fake needs an update"))
    }

    @Test
    fun `a protocolVersion that never answers fails on time and unbinds`() {
        val stub = StubProvider {
            release.await(1, TimeUnit.MINUTES)
            1
        }
        install(stub)
        val started = System.nanoTime()
        val failure = open(timeoutMs = 300).exceptionOrNull()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        if (failure !is ProviderException.StartFailed) fail("expected StartFailed, got $failure")
        assertTrue(failure!!.message!!, failure.message!!.contains("didn't answer"))
        assertTrue("took $elapsedMs ms", elapsedMs < 5_000)
        assertEquals(1, shadowOf(app).unboundServiceConnections.size)
        assertFalse(stub.connectCalled.get())
    }
}
