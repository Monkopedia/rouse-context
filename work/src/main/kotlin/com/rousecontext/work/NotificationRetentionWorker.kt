package com.rousecontext.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * The captured notification history and its retention setting, as the
 * [NotificationRetentionWorker] sees them. Implemented in `:app`, which owns
 * both the settings store and the notification database.
 */
interface NotificationHistoryRetention {
    /** The selected retention window in days, with the app's default applied when unset. */
    suspend fun retentionDays(): Int

    /** Deletes rows posted before [cutoffMillis]; returns how many were deleted. */
    suspend fun deleteOlderThan(cutoffMillis: Long): Int
}

/**
 * Periodically deletes captured notifications older than the user's retention
 * window (issue #747). Every run prunes the whole table, so history captured
 * before this worker shipped, or before the window was shortened, is deleted
 * too.
 *
 * The window is read on each run, so changing the setting needs no
 * rescheduling. The run is local database work and needs no network.
 */
class NotificationRetentionWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    /** Injected by [KoinWorkerFactory] in production, set directly in tests. */
    lateinit var history: NotificationHistoryRetention

    /** Overridable in tests. */
    var clock: () -> Long = System::currentTimeMillis

    override suspend fun doWork(): Result {
        val days = history.retentionDays()
        if (days < 1) {
            // Not a selectable value: never read it as "keep nothing".
            Log.w(TAG, "Ignoring invalid retention of $days days")
            return Result.success()
        }
        val deleted = history.deleteOlderThan(clock() - TimeUnit.DAYS.toMillis(days.toLong()))
        Log.d(TAG, "Pruned $deleted notification(s) older than $days days")
        return Result.success()
    }

    companion object {
        private const val TAG = "NotificationRetention"
        const val WORK_NAME = "notification-retention"
        private const val INTERVAL_HOURS = 12L

        /**
         * Enqueue the periodic prune. Safe to call on every app start: KEEP
         * leaves an already-scheduled run alone. The first run happens soon
         * after the first enqueue.
         */
        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<NotificationRetentionWorker>(
                INTERVAL_HOURS,
                TimeUnit.HOURS
            ).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
