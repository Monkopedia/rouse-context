package com.rousecontext.app.support

import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.app.state.AppStatePreferences
import com.rousecontext.app.testing.RecordingCrashReporter
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Which past exits are reported, and how often (issue #516). Runs against the
 * real DataStore, and each [launch] builds fresh objects, standing in for a new
 * process reading the same on-disk store.
 */
@RunWith(RobolectricTestRunner::class)
class ExitInfoReporterTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var clock = 1_000L
    private val exits = mutableListOf<ProcessExit>()
    private val sent = mutableListOf<String>()
    private var historyReads = 0
    private var tracesOpened = 0
    private var outcome: (Int) -> SendOutcome = { SendOutcome.DONE }

    @Before
    fun setUp() = runBlocking { preferences().reset() }

    @Test
    fun `native crash after opting in is sent once across launches`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)

        launch(at = 3_000)
        launch(at = 4_000)

        assertEquals(1, sent.size)
        assertTrue(sent.single().contains("native.SIGSEGV"))
    }

    @Test
    fun `nothing is read or sent without opt-in`() = runBlocking {
        exits += nativeCrash(2_000)

        launch(at = 3_000)

        assertEquals(0, historyReads)
        assertEquals(0, tracesOpened)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `nothing is read or sent from a debug build`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)

        launch(at = 3_000, isDebugBuild = true)

        assertEquals(0, historyReads)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `crash from before opting in is never sent`() = runBlocking {
        exits += nativeCrash(500)
        optIn(at = 1_000)
        exits += nativeCrash(2_000)

        launch(at = 3_000)
        launch(at = 4_000)

        assertEquals("only the crash after opting in", 1, sent.size)
        assertEquals(1, tracesOpened)
    }

    @Test
    fun `crash while opted out is not sent after opting back in`() = runBlocking {
        optIn(at = 1_000)
        clock = 1_500
        preference().setOptIn(false)
        exits += nativeCrash(2_000)
        optIn(at = 2_500)
        exits += nativeCrash(2_700)

        launch(at = 3_000)

        assertEquals(1, sent.size)
    }

    @Test
    fun `turning the switch on twice keeps a pending crash`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)
        optIn(at = 2_500)

        launch(at = 3_000)

        assertEquals(1, sent.size)
    }

    /** Opted in on a version without this feature: when they agreed is unknown. */
    @Test
    fun `first launch with no baseline sends nothing old but reports the next crash`() =
        runBlocking {
            context.optInWithoutBaseline()
            exits += nativeCrash(2_000)

            launch(at = 3_000)
            assertTrue(sent.isEmpty())

            exits += nativeCrash(4_000)
            launch(at = 5_000)
            assertEquals(1, sent.size)
        }

    /** ANRs wait on #1008: the opt-in text does not mention freezes. */
    @Test
    fun `ANR is neither read, sent nor kept for later`() = runBlocking {
        optIn(at = 1_000)
        exits += exit(2_000, ApplicationExitInfo.REASON_ANR)

        launch(at = 3_000)

        assertTrue(sent.isEmpty())
        assertEquals(0, tracesOpened)
        assertEquals("the ANR was not passed over", 2_000L, preferences().lastSeenExitMs())
    }

    @Test
    fun `other exit reasons are ignored`() = runBlocking {
        optIn(at = 1_000)
        listOf(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_USER_REQUESTED
        ).forEachIndexed { i, reason -> exits += exit(2_000L + i, reason) }
        exits += nativeCrash(2_500)

        launch(at = 3_000)

        assertEquals("control: the native crash still goes", 1, sent.size)
        assertEquals(1, tracesOpened)
    }

    @Test
    fun `failed send is retried on the next launch and then not repeated`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)

        outcome = { SendOutcome.RETRY }
        launch(at = 3_000)
        outcome = { SendOutcome.DONE }
        launch(at = 4_000)
        launch(at = 5_000)

        assertEquals("one failure, one success", 2, sent.size)
    }

    @Test
    fun `failure part way through resends only what did not get through`() = runBlocking {
        optIn(at = 1_000)
        // Newest first, as the platform returns them.
        exits += nativeCrash(2_200, signal = 7)
        exits += nativeCrash(2_100, signal = 6)
        exits += nativeCrash(2_000, signal = 11)

        outcome = { if (it == 2) SendOutcome.RETRY else SendOutcome.DONE }
        launch(at = 3_000)
        outcome = { SendOutcome.DONE }
        launch(at = 4_000)

        assertEquals(
            listOf("SIGSEGV", "SIGABRT", "SIGABRT", "SIGBUS"),
            sent.map { Regex("SIG[A-Z]+").find(it)!!.value }
        )
    }

    @Test
    fun `opting out between two sends stops the second`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)
        exits += nativeCrash(2_100)
        outcome = {
            runBlocking { preference().setOptIn(false) }
            SendOutcome.DONE
        }

        launch(at = 3_000)

        assertEquals(1, sent.size)
    }

    /** API 30 keeps no native trace, and a bare signal would group unrelated crashes. */
    @Test
    fun `native crash without a trace is skipped and does not block the next one`() = runBlocking {
        optIn(at = 1_000)
        exits += exit(2_000, ApplicationExitInfo.REASON_CRASH_NATIVE) { null }
        exits += exit(2_050, ApplicationExitInfo.REASON_CRASH_NATIVE) { throw IOException("gone") }
        exits += exit(2_055, ApplicationExitInfo.REASON_CRASH_NATIVE) { error("system server") }
        exits += exit(2_060, ApplicationExitInfo.REASON_CRASH_NATIVE) {
            ByteArrayInputStream(byteArrayOf(1, 2, 3))
        }
        exits += nativeCrash(2_100)

        launch(at = 3_000)

        assertEquals(1, sent.size)
        assertEquals(2_100L, preferences().lastSeenExitMs())
    }

    /** A baseline in the future would otherwise silence reporting until then. */
    @Test
    fun `clock moved back starts again from now`() = runBlocking {
        optIn(at = 9_000_000)

        launch(at = 2_000)
        exits += nativeCrash(3_000)
        launch(at = 4_000)

        assertEquals(1, sent.size)
    }

    @Test
    fun `platform failure does not escape`() = runBlocking {
        optIn(at = 1_000)
        clock = 3_000

        reporter(history = { error("system server said no") }).reportPastExits()

        assertTrue(sent.isEmpty())
        assertEquals(1_000L, preferences().lastSeenExitMs())
    }

    @Test
    fun `version is left out when the app was updated after the crash`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)
        exits += nativeCrash(3_000)

        launch(at = 4_000, updatedAt = 2_500)

        assertFalse(sent[0].contains("APP_VERSION"))
        assertTrue(sent[1].contains("APP_VERSION_NAME"))
    }

    @Test
    fun `installed version is only trusted for exits since the last update`() {
        val info = PackageInfo().apply {
            versionName = "1.1.9"
            longVersionCode = 19
            lastUpdateTime = 2_500
        }

        assertNull(info.versionAt(2_499))
        assertEquals(ReportAppVersion("1.1.9", 19), info.versionAt(2_500))
    }

    private suspend fun optIn(at: Long) {
        clock = at
        preference().setOptIn(true)
    }

    private suspend fun launch(at: Long, isDebugBuild: Boolean = false, updatedAt: Long = 0) {
        clock = at
        reporter(
            history = {
                historyReads++
                exits.toList()
            },
            isDebugBuild = isDebugBuild,
            updatedAt = updatedAt
        ).reportPastExits()
    }

    private fun reporter(history: ExitHistory, isDebugBuild: Boolean = false, updatedAt: Long = 0) =
        ExitInfoReporter(
            history = history,
            preferences = preferences(),
            isCollectionEnabled = preference(isDebugBuild)::isCollectionEnabled,
            sender = {
                sent += it
                outcome(sent.size)
            },
            device = NativeCrashReportTest.DEVICE,
            versionAt = { ReportAppVersion("1.1.9", 19).takeIf { _ -> it >= updatedAt } },
            now = { clock }
        )

    private fun preferences() = AppStatePreferences(context, now = { clock })

    private fun preference(isDebugBuild: Boolean = false) = CrashReportingPreference(
        preferences = preferences(),
        crashReporter = RecordingCrashReporter(),
        requiresOptIn = true,
        isDebugBuild = isDebugBuild
    )

    private suspend fun Context.optInWithoutBaseline() {
        AppStatePreferences(this, now = { clock }).apply {
            setCrashReportingOptIn(true)
            clearLastSeenExitForTest()
        }
    }

    private fun nativeCrash(timestampMs: Long, signal: Int = 11) =
        exit(timestampMs, ApplicationExitInfo.REASON_CRASH_NATIVE) {
            ByteArrayInputStream(syntheticTombstone(NativeCrashReportTest.CRASH_A, signal))
        }

    private fun exit(timestampMs: Long, reason: Int, trace: () -> InputStream? = { null }) =
        ProcessExit(timestampMs, reason) {
            tracesOpened++
            trace()
        }
}
