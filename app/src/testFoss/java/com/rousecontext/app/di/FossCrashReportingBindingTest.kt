package com.rousecontext.app.di

import androidx.test.core.app.ApplicationProvider
import com.rousecontext.api.CrashReporter
import com.rousecontext.app.state.AppStatePreferences
import com.rousecontext.app.support.CrashReportingPreference
import com.rousecontext.app.support.ExitInfoReporter
import com.rousecontext.app.support.PastExitReporter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Issue #546: the whole opt-in gate hangs off one Koin flag. If the foss
 * `DistributionModule` bound it false, `CrashReportingPreference` would fall
 * back to the google rule — collect in every release build — and every other
 * test here would still pass, because they all inject the flag directly.
 *
 * `single` definitions are lazy, so resolving this one flag does not drag in
 * the rest of the module's Android dependencies.
 */
@RunWith(RobolectricTestRunner::class)
class FossCrashReportingBindingTest {

    @After
    fun tearDown() = stopKoin()

    @Test
    fun `foss requires opt-in before crash reports are collected`() {
        val koin = startKoin { modules(distributionModule) }.koin

        assertTrue(koin.get<Boolean>(named("crashReportingRequiresOptIn")))
    }

    /** Issue #516. Without this binding nothing reads past exits, and nothing fails. */
    @Test
    fun `foss reports past exits`() {
        val koin = startKoin {
            androidContext(ApplicationProvider.getApplicationContext())
            modules(consentModule(), distributionModule)
        }.koin

        assertTrue(koin.get<PastExitReporter>() is ExitInfoReporter)
    }

    /** minSdk is 24; `getHistoricalProcessExitReasons` arrived in API 30. */
    @Test
    @Config(sdk = [28])
    fun `foss does nothing about past exits below API 30`() = runBlocking {
        val koin = startKoin {
            androidContext(ApplicationProvider.getApplicationContext())
            modules(consentModule(), distributionModule)
        }.koin

        val reporter = koin.get<PastExitReporter>()

        assertFalse(reporter is ExitInfoReporter)
        reporter.reportPastExits()
    }

    /** What the binding needs from `appModule`, which has eager singletons. */
    private fun consentModule() = module {
        single { AppStatePreferences(androidContext()) }
        single {
            CrashReportingPreference(
                preferences = get(),
                crashReporter = CrashReporter.NoOp,
                requiresOptIn = true
            )
        }
    }
}
