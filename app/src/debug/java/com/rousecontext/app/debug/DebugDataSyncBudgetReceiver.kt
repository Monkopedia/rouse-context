package com.rousecontext.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.rousecontext.app.di.DEBUG_BUDGET_LIMIT_KEY
import com.rousecontext.app.di.DEBUG_BUDGET_MARGIN_KEY
import com.rousecontext.work.DataSyncBudget

/**
 * Debug-only: shortens Rouse's own dataSync budget (#826) so the early stop can
 * be exercised on a device in minutes instead of six hours. Pair it with a
 * shortened platform limit (`device_config put activity_manager
 * data_sync_fgs_timeout_duration`) so both clocks agree.
 *
 * Read once per process when Koin builds the budget, so force-stop the app
 * after changing it. Only compiled into the `debug` build variant.
 *
 * ```
 * adb shell am broadcast -a com.rousecontext.debug.SET_DATASYNC_BUDGET \
 *   -n com.rousecontext.debug/com.rousecontext.app.debug.DebugDataSyncBudgetReceiver \
 *   --el limit_ms 600000 --el margin_ms 120000      # or: --ez clear true
 * adb shell am force-stop com.rousecontext.debug
 * ```
 * `clear` also wipes the accumulated record.
 */
class DebugDataSyncBudgetReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) {
            Log.w(TAG, "Unknown action: ${intent.action}")
            return
        }
        val prefs = context.getSharedPreferences(DataSyncBudget.PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (intent.getBooleanExtra(EXTRA_CLEAR, false)) {
            editor.clear()
        }
        if (intent.hasExtra(EXTRA_LIMIT_MS)) {
            editor.putLong(DEBUG_BUDGET_LIMIT_KEY, intent.getLongExtra(EXTRA_LIMIT_MS, 0L))
        }
        if (intent.hasExtra(EXTRA_MARGIN_MS)) {
            editor.putLong(DEBUG_BUDGET_MARGIN_KEY, intent.getLongExtra(EXTRA_MARGIN_MS, 0L))
        }
        editor.commit()
        Log.i(TAG, "dataSync budget debug overrides now: ${prefs.all}")
    }

    companion object {
        private const val TAG = "DebugDataSyncBudget"
        private const val ACTION = "com.rousecontext.debug.SET_DATASYNC_BUDGET"
        private const val EXTRA_LIMIT_MS = "limit_ms"
        private const val EXTRA_MARGIN_MS = "margin_ms"
        private const val EXTRA_CLEAR = "clear"
    }
}
