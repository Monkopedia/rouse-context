package com.rousecontext.app.support

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.R)
class AndroidExitHistory(private val context: Context) : ExitHistory {
    override fun exits(): List<ProcessExit> {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        return activityManager
            .getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS)
            .map {
                ProcessExit(ExitId(it.timestamp, it.pid), it.reason, it::getTraceInputStream)
            }
    }

    private companion object {
        /**
         * The platform keeps 16 exit records per app, and fills the rest of the
         * list from stored tombstones. Ask for more than both together: an exit
         * left out of the list at opt-in could turn up later and look new.
         */
        const val MAX_EXITS = 256
    }
}
