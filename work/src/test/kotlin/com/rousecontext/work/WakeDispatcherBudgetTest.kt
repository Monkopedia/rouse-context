package com.rousecontext.work

import android.app.Application
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.mcp.core.ProviderRegistry
import com.rousecontext.tunnel.TlsStack
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import javax.net.ssl.SSLContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A wake that arrives once Rouse's own dataSync budget is spent must not call
 * `startForegroundService` at all (#826). It shows the existing "paused"
 * notification instead, the same surface as a start Android itself refuses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
class WakeDispatcherBudgetTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val registry: ProviderRegistry = mockk {
        every { enabledPaths() } returns setOf("health")
        every { awaitReadyBlocking(any()) } returns true
        coEvery { awaitReady() } returns Unit
    }
    private val clock = object : DataSyncBudgetClock {
        override fun uptimeMs() = 1_000_000L
        override fun elapsedRealtimeMs() = 1_000_000L
        override fun bootCount(): Int? = 1
    }
    private var pausedNotices = 0

    @Before
    fun clearStarts() {
        while (shadowOf(app).nextStartedService != null) Unit
    }

    private fun budget(usedMs: Long, override: Boolean = false): DataSyncBudget {
        val store = object : DataSyncBudgetStore {
            var record = DataSyncBudgetRecord(
                bootCount = 1,
                savedAtElapsedMs = 1_000_000L,
                sessionStartElapsedMs = 999_000L,
                totalRuntimeMs = usedMs,
                earlyStopSuppressed = override
            )
            override fun load() = record
            override fun save(record: DataSyncBudgetRecord) {
                this.record = record
            }
        }
        return DataSyncBudget(store, clock, limitMs = LIMIT, marginMs = MARGIN)
    }

    private fun dispatcher(
        budget: DataSyncBudget,
        fgsType: Int,
        tlsStack: TlsStack = TlsStack { SSLContext.getDefault().provider }
    ) = WakeDispatcher(
        context = app,
        providerRegistry = registry,
        tlsStack = tlsStack,
        budget = budget,
        fgsTypeSelector = { fgsType },
        onBudgetExhausted = { pausedNotices++ }
    )

    @Test
    fun `wake with budget left starts the service`() {
        dispatcher(budget(usedMs = 0L), DATA_SYNC).dispatch(mapOf("type" to "wake"))
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(0, pausedNotices)
    }

    @Test
    fun `wake with budget exhausted is refused and shows the paused notification`() {
        dispatcher(budget(usedMs = LIMIT - MARGIN), DATA_SYNC).dispatch(mapOf("type" to "wake"))
        assertNull(
            "startForegroundService must not be called once our budget is spent",
            shadowOf(app).nextStartedService
        )
        assertEquals(1, pausedNotices)
    }

    @Test
    fun `wake with budget spent is allowed once the app was opened after the pause`() {
        dispatcher(budget(usedMs = LIMIT - MARGIN, override = true), DATA_SYNC)
            .dispatch(mapOf("type" to "wake"))
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(0, pausedNotices)
    }

    @Test
    fun `specialUse is not subject to the budget`() {
        dispatcher(budget(usedMs = LIMIT), SPECIAL_USE).dispatch(mapOf("type" to "wake"))
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(0, pausedNotices)
    }

    @Test
    fun `wake while the TLS stack is down starts nothing (#865 fail closed)`() {
        val broken = TlsStack { throw UnsatisfiedLinkError("simulated: no libconscrypt_jni.so") }

        dispatcher(budget(usedMs = 0L), DATA_SYNC, broken).dispatch(mapOf("type" to "wake"))

        assertNull(
            "the tunnel service must not start without the bundled TLS stack",
            shadowOf(app).nextStartedService
        )
        assertEquals(0, pausedNotices)
    }

    private companion object {
        const val LIMIT = 6 * 60 * 60_000L
        const val MARGIN = 5 * 60_000L
        const val DATA_SYNC = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        const val SPECIAL_USE = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    }
}
