package com.rousecontext.app.support

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.InputStream

/**
 * One earlier death of this app's process, reduced to what reporting needs.
 *
 * @param reason an [ApplicationExitInfo] `REASON_*` value.
 * @param openTrace opens the platform's trace for this exit, or returns null if
 *   it kept none. For a native crash this is a protobuf tombstone on API 31+,
 *   and always null on API 30.
 */
class ProcessExit(val timestampMs: Long, val reason: Int, val openTrace: () -> InputStream?)

/** Seam over `getHistoricalProcessExitReasons`, which needs API 30. */
fun interface ExitHistory {
    fun exits(): List<ProcessExit>
}

@RequiresApi(Build.VERSION_CODES.R)
class AndroidExitHistory(private val context: Context) : ExitHistory {
    override fun exits(): List<ProcessExit> {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        return activityManager
            .getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS)
            .map { ProcessExit(it.timestamp, it.reason, it::getTraceInputStream) }
    }

    private companion object {
        /** The platform keeps 16 records per package. */
        const val MAX_EXITS = 16
    }
}
