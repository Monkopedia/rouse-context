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
import kotlin.random.Random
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
    private var nextPid = 100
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
    fun `launching a debug build reads and sends nothing`() = runBlocking {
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
            sentSignals()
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

        exits += nativeCrash(2_000)
        launch(at = 3_500)
        assertEquals("the failed pass changed nothing", 1, sent.size)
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

    /** The clock was ahead when the app crashed, and was corrected before opting in. */
    @Test
    fun `future-stamped crash from before opting in is never sent, even once its time comes`() =
        runBlocking {
            exits += nativeCrash(900_000)
            optIn(at = 1_000)

            listOf(3_000L, 800_000L, 900_001L, 2_000_000L).forEach { launch(at = it) }
            assertTrue(sent.isEmpty())

            exits += nativeCrash(2_500_000)
            launch(at = 3_000_000)
            assertEquals("control: a later crash still goes", 1, sent.size)
        }

    @Test
    fun `future-stamped crash after opting in is sent at most once`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(900_000)

        for (at in 3_000L..12_000L step 1_000) launch(at)
        listOf(899_999L, 900_001L, 2_000_000L).forEach { launch(at = it) }

        assertTrue("sent ${sent.size} times", sent.size <= 1)
    }

    /** Opt-in itself happens while the clock is ahead, then the clock is corrected. */
    @Test
    fun `no old crash is sent and none twice when the clock jumps, is fixed and catches up`() =
        runBlocking {
            exits += nativeCrash(500, signal = 4)
            exits += nativeCrash(899_000, signal = 7)
            optIn(at = 900_000)
            exits += nativeCrash(901_000, signal = 11)
            launch(at = 902_000)
            assertEquals(listOf("SIGSEGV"), sentSignals())

            listOf(3_000L, 4_000L).forEach { launch(at = it) }
            exits += nativeCrash(5_000, signal = 6)
            listOf(6_000L, 7_000L, 899_500L, 900_500L, 902_500L, 2_000_000L)
                .forEach { launch(at = it) }

            assertEquals(listOf("SIGSEGV", "SIGABRT"), sentSignals())
        }

    /** Early after boot the platform returns an empty list until it has loaded its records. */
    @Test
    fun `old crash missing from the list at opt-in is not sent when it turns up`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(500)
        exits += nativeCrash(900_000)

        listOf(3_000L, 1_000_000L).forEach { launch(at = it) }

        assertTrue(sent.isEmpty())
    }

    /** See [ExitId.isSameExitAs]. */
    @Test
    fun `tombstone of a crash already sent is not sent as a new one`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(20_000, pid = 77)
        launch(at = 30_000)

        exits.clear()
        exits += nativeCrash(21_500, pid = 77)
        launch(at = 40_000)

        assertEquals(1, sent.size)
    }

    @Test
    fun `sent crash stays sent when the list is empty in between`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)
        launch(at = 3_000)
        val saved = exits.toList()

        exits.clear()
        launch(at = 4_000)
        exits += saved
        launch(at = 5_000)

        assertEquals(1, sent.size)
    }

    @Test
    fun `opting out and back in during a send drops the rest`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)
        exits += nativeCrash(2_100)
        outcome = {
            runBlocking {
                preference().setOptIn(false)
                preference().setOptIn(true)
            }
            SendOutcome.DONE
        }

        listOf(3_000L, 4_000L).forEach { launch(at = it) }

        assertEquals(1, sent.size)
    }

    /** What is stored must not grow with every crash, nor forget one still listed. */
    @Test
    fun `many exits stay deduplicated`() = runBlocking {
        optIn(at = 1_000)
        exits += nativeCrash(2_000)
        repeat(20) { round ->
            exits.removeAll { it.reason == ApplicationExitInfo.REASON_USER_REQUESTED }
            repeat(16) {
                val at = 10_000L * (round + 1) + it
                exits += exit(at, ApplicationExitInfo.REASON_USER_REQUESTED)
            }
            launch(at = 10_000L * (round + 1) + 500)
        }

        assertEquals(1, sent.size)
        assertTrue(preferences().exitBaseline()!!.seen.size <= 256)
    }

    /**
     * Random crashes, opt-ins, opt-outs, failed sends and clock changes. Each
     * crash has its own offset in the payload, so every send can be traced back.
     * The platform's list is always complete here; [ExitBaseline] describes the
     * case where it is not.
     */
    @Test
    fun `no clock change sends an old crash or sends one twice`() = runBlocking {
        val random = Random(516)
        var delivered = 0
        repeat(40) {
            preferences().reset()
            exits.clear()
            val beforeOptIn = mutableSetOf<Int>()
            val acknowledged = mutableListOf<Int>()
            var optedIn = false
            outcome = {
                val pid = Regex("0x([0-9a-f]+)").find(sent.last())!!.groupValues[1].toInt(16)
                assertFalse("crash $pid came before the opt-in", pid in beforeOptIn)
                assertFalse("crash $pid was sent twice", pid in acknowledged)
                if (random.nextInt(4) == 0) {
                    SendOutcome.RETRY
                } else {
                    acknowledged += pid
                    SendOutcome.DONE
                }
            }
            repeat(40) {
                clock = if (random.nextInt(4) == 0) random.nextLong(1, 1_000_000) else clock + 500
                when (random.nextInt(6)) {
                    0 -> {
                        if (!optedIn) beforeOptIn += exits.map { it.id.pid }
                        optedIn = true
                        preference().setOptIn(true)
                    }
                    1 -> if (random.nextInt(3) == 0) {
                        optedIn = false
                        preference().setOptIn(false)
                    }
                    2, 3 -> exits += crashWithOwnOffset(clock)
                    else -> launch(at = clock)
                }
            }
            delivered += acknowledged.size
        }
        assertTrue("control: only $delivered were ever sent", delivered > 40)
    }

    private fun crashWithOwnOffset(timestampMs: Long): ProcessExit {
        val pid = nextPid++
        val frames = listOf(FakeFrame(pid.toLong(), "", NativeCrashReportTest.LIBC))
        return exit(timestampMs, ApplicationExitInfo.REASON_CRASH_NATIVE, pid) {
            ByteArrayInputStream(syntheticTombstone(frames))
        }
    }

    private fun sentSignals() = sent.map { Regex("SIG[A-Z]+").find(it)!!.value }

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
        isDebugBuild = isDebugBuild,
        exitHistory = { exits.toList() }
    )

    private suspend fun Context.optInWithoutBaseline() {
        AppStatePreferences(this, now = { clock }).apply {
            setCrashReportingOptIn(true)
            clearExitBaselineForTest()
        }
    }

    private fun nativeCrash(timestampMs: Long, signal: Int = 11, pid: Int = nextPid++) =
        exit(timestampMs, ApplicationExitInfo.REASON_CRASH_NATIVE, pid) {
            ByteArrayInputStream(syntheticTombstone(NativeCrashReportTest.CRASH_A, signal))
        }

    private fun exit(
        timestampMs: Long,
        reason: Int,
        pid: Int = nextPid++,
        trace: () -> InputStream? = { null }
    ) = ProcessExit(ExitId(timestampMs, pid), reason) {
        tracesOpened++
        trace()
    }
}
