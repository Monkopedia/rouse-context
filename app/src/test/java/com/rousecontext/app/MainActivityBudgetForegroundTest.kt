package com.rousecontext.app

import com.rousecontext.app.delivery.BackgroundDelivery
import com.rousecontext.tunnel.CertificateStore
import com.rousecontext.work.DataSyncBudget
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * #826 hybrid recovery: opening the app (MainActivity resumed, Android's TOP
 * state) must reach [DataSyncBudget.onAppForeground]. The budget-level
 * behaviour is covered in `:work`; this pins the wiring.
 */
@RunWith(RobolectricTestRunner::class)
class MainActivityBudgetForegroundTest {

    private val budget: DataSyncBudget = mockk(relaxed = true)

    @Before
    fun setUp() {
        runCatching { stopKoin() }
        val certStore: CertificateStore = mockk(relaxed = true) {
            // Keep the start destination unresolved so no app UI composes.
            coEvery { getSubdomain() } coAnswers { awaitCancellation() }
        }
        startKoin {
            modules(
                module {
                    single { certStore }
                    single<BackgroundDelivery> { mockk(relaxed = true) }
                    single { budget }
                }
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `resuming MainActivity reports the app foreground to the dataSync budget`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        verify(exactly = 0) { budget.onAppForeground() }

        controller.resume()

        verify(timeout = 5_000, exactly = 1) { budget.onAppForeground() }
        controller.pause().stop().destroy()
    }
}
