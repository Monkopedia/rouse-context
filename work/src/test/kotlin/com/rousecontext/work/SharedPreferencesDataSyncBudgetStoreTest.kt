package com.rousecontext.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The budget record must round-trip through SharedPreferences so it survives
 * a process death (#826). SharedPreferences, not DataStore: the record is read
 * synchronously on the push thread before `startForegroundService` and in
 * `onCreate` right after `startForeground`, where nothing may suspend.
 */
@RunWith(RobolectricTestRunner::class)
class SharedPreferencesDataSyncBudgetStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun prefs() =
        context.getSharedPreferences(DataSyncBudget.PREFS_NAME, Context.MODE_PRIVATE)

    @Test
    fun `empty prefs load the default record`() {
        prefs().edit().clear().commit()
        assertEquals(DataSyncBudgetRecord(), SharedPreferencesDataSyncBudgetStore(prefs()).load())
    }

    @Test
    fun `every field round-trips`() {
        val record = DataSyncBudgetRecord(
            bootCount = 12,
            savedAtElapsedMs = 9_000L,
            sessionStartElapsedMs = 8_000L,
            totalRuntimeMs = 7_000L,
            openSegmentStartUptimeMs = 6_000L,
            lastCheckpointUptimeMs = 6_500L,
            earlyStopSuppressed = true,
            platformTimedOut = true,
            realStartDue = true,
            lastOnTimeout = DataSyncBudget.OnTimeoutReport(
                elapsedRealtimeMs = 1L,
                uptimeMs = 2L,
                usedMs = 3L,
                deltaToLimitMs = -4L
            )
        )
        SharedPreferencesDataSyncBudgetStore(prefs()).save(record)
        assertEquals(record, SharedPreferencesDataSyncBudgetStore(prefs()).load())
    }

    @Test
    fun `cleared nullable fields round-trip as null`() {
        val store = SharedPreferencesDataSyncBudgetStore(prefs())
        store.save(DataSyncBudgetRecord(openSegmentStartUptimeMs = 5L, lastCheckpointUptimeMs = 6L))
        store.save(DataSyncBudgetRecord(bootCount = null))
        assertEquals(DataSyncBudgetRecord(), SharedPreferencesDataSyncBudgetStore(prefs()).load())
    }
}
