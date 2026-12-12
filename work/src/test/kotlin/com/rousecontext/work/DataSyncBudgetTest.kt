package com.rousecontext.work

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for [DataSyncBudget], Rouse's own mirror of Android's
 * `dataSync` foreground-service time limit (#826).
 *
 * The model under test mirrors AOSP `ActiveServices` (android15/16-release):
 * runtime accumulates in uptime, and the total is only reset at the next
 * `startForeground` when the *previous* session started more than 24h earlier
 * (elapsedRealtime), or on reboot (the platform keeps the record in
 * system_server memory). It is not a rolling window.
 */
class DataSyncBudgetTest {

    private val clock = FakeClock()
    private val store = InMemoryStore()

    private fun budget(s: DataSyncBudgetStore = store) = DataSyncBudget(
        store = s,
        clock = clock,
        limitMs = LIMIT,
        marginMs = MARGIN,
        checkpointIntervalMs = CHECKPOINT
    )

    @Test
    fun `accumulates runtime across sessions`() {
        val b = budget()
        b.noteStart()
        clock.advance(HOUR)
        b.noteStop()
        clock.advance(2 * HOUR) // gap is not counted
        b.noteStart()
        clock.advance(30 * MINUTE)
        b.noteStop()

        assertEquals(HOUR + 30 * MINUTE, b.usedMs())
        assertEquals(LIMIT - HOUR - 30 * MINUTE, b.remainingMs())
    }

    @Test
    fun `accounting survives a process restart`() {
        val first = budget()
        first.noteStart()
        clock.advance(2 * HOUR)
        first.noteStop()

        // New process: a fresh instance over the same persisted store.
        val second = budget()
        assertEquals(2 * HOUR, second.usedMs())
    }

    @Test
    fun `process death mid-session counts up to the last checkpoint plus one interval`() {
        val first = budget()
        first.noteStart()
        clock.advance(10 * MINUTE)
        first.checkpoint()
        // Process is killed here: no noteStop(). Much later a new process starts.
        clock.advance(3 * HOUR)

        val second = budget()
        assertEquals(
            "Conservative: the dead session is assumed to have run one more " +
                "checkpoint interval past its last checkpoint",
            10 * MINUTE + CHECKPOINT,
            second.usedMs()
        )
    }

    @Test
    fun `live session counts towards usage and early stop is limit minus margin`() {
        val b = budget()
        b.noteStart()
        assertEquals(LIMIT - MARGIN, b.msUntilEarlyStop())
        clock.advance(HOUR)
        assertEquals(LIMIT - MARGIN - HOUR, b.msUntilEarlyStop())
    }

    @Test
    fun `start is refused once remaining budget is within the margin`() {
        val b = budget()
        b.noteStart()
        clock.advance(LIMIT - MARGIN)
        b.noteStop()
        assertFalse("remaining == margin must refuse", b.canStart())

        val fresh = DataSyncBudget(store, clock, LIMIT, MARGIN, CHECKPOINT)
        assertFalse("refusal must survive a restart", fresh.canStart())
    }

    @Test
    fun `total resets only on a start over 24h after the previous session start`() {
        val b = budget()
        b.noteStart()
        clock.advance(LIMIT - MARGIN)
        b.noteStop()

        clock.advance(DAY - (LIMIT - MARGIN)) // exactly 24h since the session started
        assertFalse("AOSP resets strictly after 24h", b.canStart())

        clock.advance(1)
        assertTrue(b.canStart())
        b.noteStart()
        assertEquals(0L, b.usedMs())
    }

    @Test
    fun `sessions less than 24h apart keep accumulating - not a rolling window`() {
        val b = budget()
        repeat(5) {
            b.noteStart()
            clock.advance(HOUR)
            b.noteStop()
            clock.advance(11 * HOUR) // next start 12h after the previous one
        }
        // A rolling 24h window would hold only ~2h here. AOSP keeps all 5h,
        // because no start was ever more than 24h after the previous start.
        assertEquals(5 * HOUR, b.usedMs())
        b.noteStart()
        assertEquals(HOUR - MARGIN, b.msUntilEarlyStop())
    }

    @Test
    fun `reboot resets the total`() {
        val b = budget()
        b.noteStart()
        clock.advance(5 * HOUR)
        b.noteStop()

        clock.reboot(newBootCount = 8)
        val afterBoot = budget()
        assertEquals(0L, afterBoot.usedMs())
        assertTrue(afterBoot.canStart())
    }

    @Test
    fun `reboot is detected from elapsedRealtime going backwards when boot count is unavailable`() {
        clock.bootCount = null
        val b = budget()
        b.noteStart()
        clock.advance(5 * HOUR)
        b.noteStop()

        clock.reboot(newBootCount = null)
        assertEquals(0L, budget().usedMs())
    }

    @Test
    fun `onTimeout is recorded with its distance from our own limit`() {
        val b = budget()
        b.noteStart()
        clock.advance(2 * HOUR)
        val report = b.noteOnTimeout()

        assertEquals(clock.elapsed, report.elapsedRealtimeMs)
        assertEquals(clock.uptime, report.uptimeMs)
        assertEquals(2 * HOUR, report.usedMs)
        assertEquals(
            "platform fired 4h before our computed limit",
            -4 * HOUR,
            report.deltaToLimitMs
        )

        val persisted = budget().lastOnTimeout()
        assertNotNull(persisted)
        assertEquals(report, persisted)
    }

    @Test
    fun `noteStop is idempotent`() {
        val b = budget()
        b.noteStart()
        clock.advance(HOUR)
        b.noteStop()
        clock.advance(HOUR)
        b.noteStop()
        assertEquals(HOUR, b.usedMs())
    }

    @Test
    fun `only dataSync on API 35 and up is time limited`() {
        val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        val specialUse = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        assertTrue(DataSyncBudget.isTimeLimited(dataSync, sdkInt = 35))
        assertTrue(DataSyncBudget.isTimeLimited(dataSync, sdkInt = 36))
        assertFalse("no cap before Android 15", DataSyncBudget.isTimeLimited(dataSync, sdkInt = 34))
        assertFalse("specialUse has no cap", DataSyncBudget.isTimeLimited(specialUse, sdkInt = 36))
    }

    // -- Hybrid recovery after a pause (owner, 2026-12-01: "hybrid sounds better to me") --

    private fun exhaust(b: DataSyncBudget) {
        b.noteStart()
        clock.advance(LIMIT - MARGIN)
        b.noteStop()
    }

    @Test
    fun `without an app open the spent budget keeps refusing`() {
        val b = budget()
        exhaust(b)
        assertFalse(b.canStart())
        assertFalse(b.isEarlyStopSuppressed())
    }

    @Test
    fun `app open after an early stop allows the next start and suppresses the early stop`() {
        val b = budget()
        exhaust(b)

        b.onAppForeground()

        assertTrue("the next wake is allowed", b.canStart())
        assertTrue("that session runs to Android's own limit", b.isEarlyStopSuppressed())
        b.noteStart()
        clock.advance(10 * MINUTE)
        assertEquals("accounting keeps running", LIMIT - MARGIN + 10 * MINUTE, b.usedMs())
    }

    @Test
    fun `app open with budget left sets no override`() {
        val b = budget()
        b.noteStart()
        clock.advance(HOUR)
        b.noteStop()

        b.onAppForeground()

        assertFalse(b.isEarlyStopSuppressed())
        assertEquals(HOUR, b.usedMs())
    }

    @Test
    fun `onTimeout ends the override so wakes refuse until the app is opened`() {
        val b = budget()
        exhaust(b)
        b.onAppForeground()
        b.noteStart()
        clock.advance(MARGIN)
        b.noteOnTimeout()
        b.noteStop()

        assertFalse("Android now refuses until the app is opened", b.canStart())
        assertFalse(b.isEarlyStopSuppressed())
    }

    @Test
    fun `app open after a platform timeout resets the budget and clears the override`() {
        val b = budget()
        exhaust(b)
        b.onAppForeground()
        b.noteStart()
        clock.advance(MARGIN)
        b.noteOnTimeout()
        b.noteStop()

        b.onAppForeground()

        assertEquals(0L, b.usedMs())
        assertFalse(b.isEarlyStopSuppressed())
        assertTrue(b.canStart())
        assertEquals(
            "the early stop applies again",
            LIMIT - MARGIN,
            b.also {
                it.noteStart()
            }.msUntilEarlyStop()
        )
    }

    @Test
    fun `override and timeout flags survive a restart`() {
        exhaust(budget())
        budget().onAppForeground()
        assertTrue("override persisted", budget().isEarlyStopSuppressed())
        assertTrue(budget().canStart())

        val run = budget()
        run.noteStart()
        clock.advance(MARGIN)
        run.noteOnTimeout()
        run.noteStop()
        assertFalse("timeout persisted: refuses after restart", budget().canStart())

        budget().onAppForeground()
        assertEquals("reset persisted", 0L, budget().usedMs())
    }

    @Test
    fun `a platform start refusal counts as a recorded timeout`() {
        // Review on #848: if onTimeout is never delivered, the override must
        // not stay stuck. Android refuses a time-limited start only once it has
        // recorded a timeout, so the refusal carries the same information.
        val b = budget()
        exhaust(b)
        b.onAppForeground()
        assertTrue(b.isEarlyStopSuppressed())

        b.notePlatformRefusal()

        assertFalse("override cleared", b.isEarlyStopSuppressed())
        assertFalse("wakes refuse until the app is opened", b.canStart())
        b.onAppForeground()
        assertEquals("next app open resets, as after onTimeout", 0L, b.usedMs())
    }

    @Test
    fun `the 24h reset clears the override`() {
        val b = budget()
        exhaust(b)
        b.onAppForeground()
        clock.advance(DAY)
        b.noteStart()
        assertFalse(b.isEarlyStopSuppressed())
        assertEquals(0L, b.usedMs())
    }

    // -- #921: shortService wakes upgrade to dataSync. AOSP skips the reset
    // branch on a SHORT_SERVICE -> dataSync change, but still re-anchors the
    // 24h window there (maybeUpdateFgsTrackingLocked -> noteFgsFgsStart).

    @Test
    fun `an upgrade start applies no reset, as AOSP skips that branch`() {
        val b = budget()
        b.noteStart()
        clock.advance(HOUR)
        b.noteStop()
        clock.advance(25 * HOUR)

        assertTrue("a real start would reset here", b.canStart())
        assertTrue(b.canUpgrade())
        b.noteUpgradeStart()

        assertEquals("the platform keeps the 1h, so must we", HOUR, b.usedMs())
    }

    @Test
    fun `an upgrade refuses once the unreset total is spent, even after 24h`() {
        val b = budget()
        exhaust(b)
        clock.advance(DAY)

        assertTrue("a real start would reset", b.canStart())
        assertFalse("an upgrade would not", b.canUpgrade())
    }

    @Test
    fun `an upgrade re-anchors the 24h window like any time-limited start`() {
        val b = budget()
        b.noteStart()
        clock.advance(HOUR)
        b.noteStop()
        clock.advance(23 * HOUR)
        b.noteUpgradeStart()
        clock.advance(10 * MINUTE)
        b.noteStop()
        clock.advance(2 * HOUR) // 26h after the real start, <3h after the upgrade

        assertFalse(b.isRealStartDue())
        b.noteStart()
        assertEquals(HOUR + 10 * MINUTE, b.usedMs())
    }

    @Test
    fun `a real start is due once the last session start is over 24h old`() {
        val b = budget()
        b.noteStart()
        clock.advance(HOUR)
        b.noteStop()
        clock.advance(DAY - HOUR)
        assertFalse("AOSP resets strictly after 24h", b.isRealStartDue())

        clock.advance(1)
        assertTrue(b.isRealStartDue())
        b.noteStart()
        assertEquals(0L, b.usedMs())
        assertFalse(b.isRealStartDue())
    }

    @Test
    fun `no real start is due when there is nothing to reset`() {
        val b = budget()
        clock.advance(2 * DAY)
        assertFalse(b.isRealStartDue())
    }

    @Test
    fun `app open after a platform timeout needs a real start before any upgrade`() {
        val b = budget()
        exhaust(b)
        b.onAppForeground()
        b.noteStart()
        clock.advance(MARGIN)
        b.noteOnTimeout()
        b.noteStop()

        b.onAppForeground()

        assertTrue("the platform resets only at a real start", b.isRealStartDue())
        assertFalse("an upgrade would hit the unreset platform total", b.canUpgrade())
        b.noteStart()
        assertFalse(b.isRealStartDue())
        b.noteStop()
        assertTrue(b.canUpgrade())
    }

    @Test
    fun `the pending real start survives a restart`() {
        val b = budget()
        exhaust(b)
        b.onAppForeground()
        b.noteStart()
        clock.advance(MARGIN)
        b.noteOnTimeout()
        b.noteStop()
        b.onAppForeground()

        assertTrue(budget().isRealStartDue())
    }

    private class FakeClock : DataSyncBudgetClock {
        var uptime = 1_000_000L
        var elapsed = 5_000_000L
        var bootCount: Int? = 7

        fun advance(ms: Long) {
            uptime += ms
            elapsed += ms
        }

        fun reboot(newBootCount: Int?) {
            uptime = 10_000L
            elapsed = 10_000L
            bootCount = newBootCount
        }

        override fun uptimeMs(): Long = uptime
        override fun elapsedRealtimeMs(): Long = elapsed
        override fun bootCount(): Int? = bootCount
    }

    private class InMemoryStore : DataSyncBudgetStore {
        private var record = DataSyncBudgetRecord()
        override fun load(): DataSyncBudgetRecord = record
        override fun save(record: DataSyncBudgetRecord) {
            this.record = record
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        const val LIMIT = 6 * HOUR
        const val MARGIN = 5 * MINUTE
        const val CHECKPOINT = MINUTE
    }
}
