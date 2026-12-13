package com.rousecontext.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Issue #747: the notification-history retention setting must actually delete
 * rows older than the selected window, retroactively, on every run.
 */
@RunWith(RobolectricTestRunner::class)
class NotificationRetentionWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @Test
    fun `deletes rows older than the window and keeps newer ones`() = runBlocking {
        val history = FakeHistory(
            retentionDays = 7,
            postedAt = listOf(
                NOW - days(30),
                NOW - days(7) - 1,
                NOW - days(7),
                NOW - days(1),
                NOW
            )
        )

        val result = buildWorker(history).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(NOW - days(7), NOW - days(1), NOW), history.postedAt)
    }

    @Test
    fun `honours every retention option`() = runBlocking {
        for (window in listOf(1, 7, 30, 90)) {
            val history = FakeHistory(
                retentionDays = window,
                postedAt = listOf(NOW - days(window) - 1, NOW - days(window) + 1)
            )

            buildWorker(history).doWork()

            assertEquals(
                "With a $window-day window only the row inside it may remain",
                listOf(NOW - days(window) + 1),
                history.postedAt
            )
        }
    }

    @Test
    fun `prunes the existing backlog on its first run`() = runBlocking {
        // Retroactive per the 2026-11-01 ruling: history captured before the
        // pruning shipped is subject to the window too.
        // The row 23 h old is inside a 1-day window; a cutoff computed in
        // hours instead of days would delete it.
        val insideWindow = NOW - TimeUnit.HOURS.toMillis(23)
        val history = FakeHistory(
            retentionDays = 1,
            postedAt = (2..400).map { NOW - days(it) } + insideWindow
        )

        buildWorker(history).doWork()

        assertEquals(listOf(insideWindow), history.postedAt)
    }

    @Test
    fun `a non-positive window deletes nothing`() = runBlocking {
        // Not a selectable value. A corrupt or zero setting must not be read
        // as "keep nothing" and wipe the whole history.
        for (window in listOf(0, -5)) {
            val history = FakeHistory(retentionDays = window, postedAt = listOf(NOW - days(400)))

            val result = buildWorker(history).doWork()

            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(listOf(NOW - days(400)), history.postedAt)
        }
    }

    @Test
    fun `enqueuePeriodic keeps one unique periodic slot with no network constraint`() {
        val workManager = WorkManager.getInstance(context)

        NotificationRetentionWorker.enqueuePeriodic(context)
        val firstId = workManager
            .getWorkInfosForUniqueWork(NotificationRetentionWorker.WORK_NAME).get().single().id
        NotificationRetentionWorker.enqueuePeriodic(context)

        val infos = workManager
            .getWorkInfosForUniqueWork(NotificationRetentionWorker.WORK_NAME).get()
        assertEquals(1, infos.size)
        assertEquals(
            "Re-enqueueing on every app start must not replace the scheduled work",
            firstId,
            infos.single().id
        )
        assertEquals(NetworkType.NOT_REQUIRED, infos.single().constraints.requiredNetworkType)
    }

    private fun buildWorker(history: NotificationHistoryRetention): NotificationRetentionWorker =
        TestListenableWorkerBuilder<NotificationRetentionWorker>(context).build().apply {
            this.history = history
            clock = { NOW }
        }

    /** Mirrors `NotificationDao.deleteOlderThan`: deletes rows with `postedAt < cutoff`. */
    private class FakeHistory(private val retentionDays: Int, postedAt: List<Long>) :
        NotificationHistoryRetention {
        var postedAt: List<Long> = postedAt
            private set

        override suspend fun retentionDays(): Int = retentionDays

        override suspend fun deleteOlderThan(cutoffMillis: Long): Int {
            val before = postedAt.size
            postedAt = postedAt.filter { it >= cutoffMillis }
            return before - postedAt.size
        }
    }

    private companion object {
        const val NOW = 1_800_000_000_000L

        fun days(n: Int): Long = TimeUnit.DAYS.toMillis(n.toLong())
    }
}
