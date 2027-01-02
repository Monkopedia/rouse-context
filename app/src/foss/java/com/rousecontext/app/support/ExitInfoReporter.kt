package com.rousecontext.app.support

import android.os.Build
import androidx.annotation.RequiresApi
import com.rousecontext.app.state.AppStatePreferences
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

@RequiresApi(Build.VERSION_CODES.R)
@Suppress("UnusedPrivateProperty")
class ExitInfoReporter(
    private val history: ExitHistory,
    private val preferences: AppStatePreferences,
    private val isCollectionEnabled: suspend () -> Boolean,
    private val sender: ReportSender,
    private val device: ReportDevice,
    private val versionAt: (timestampMs: Long) -> ReportAppVersion?,
    private val now: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : PastExitReporter {
    override suspend fun reportPastExits() = Unit
}
