package com.rousecontext.app.support

import android.app.ApplicationExitInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.rousecontext.app.state.AppStatePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reports native crashes of earlier processes to the relay (issue #516). ACRA
 * hooks uncaught exceptions, so it never sees them.
 *
 * ## Consent
 *
 * Behind the same opt-in as crash reports (#546). Without it nothing is read
 * from the platform. Opting in also stores the current time as the last-seen
 * exit, so a crash from before then is never sent. A user who opted in on a
 * version without this class has no such time; the first launch stores one and
 * sends nothing.
 *
 * ## Once per exit
 *
 * Exits are handled oldest first, and the last-seen time moves past each one as
 * soon as the relay has answered. If a report does not get through, this stops
 * there and the next launch resumes from the same exit. Nothing is written to a
 * queue: the platform keeps the last 16 exits itself. Two limits follow: an exit
 * pushed out of those 16 before any launch gets through is lost, and if the
 * relay took a report but its answer never arrived, it is sent again. The relay
 * then groups it with the first one by fingerprint.
 *
 * ## Only native crashes
 *
 * ANRs are approved on #516 but the opt-in text does not mention freezes, so
 * they wait on #1008. [stackTrace] is where another reason would be added.
 * Low-memory and signal kills were declined: they are normal Android behaviour.
 *
 * @param versionAt the app version running at a time, or null if not known.
 */
@RequiresApi(Build.VERSION_CODES.R)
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

    /** Never throws: this runs at startup, where a failure would kill the app. */
    override suspend fun reportPastExits() = withContext(ioDispatcher) {
        try {
            reportNewExits()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not report past exits", e)
            Unit
        }
    }

    private suspend fun reportNewExits() {
        if (!isCollectionEnabled()) return
        val lastSeen = preferences.lastSeenExitMs()
        // A last-seen time in the future means the clock was moved back. Left
        // alone, it would silence reporting until the clock caught up.
        if (lastSeen == null || lastSeen > now()) {
            preferences.baselineLastSeenExit()
            return
        }
        val newExits = history.exits()
            .filter { it.timestampMs > lastSeen }
            .sortedBy { it.timestampMs }
        for (exit in newExits) {
            // Checked per exit, so turning the switch off stops the rest.
            if (!isCollectionEnabled() || report(exit) == SendOutcome.RETRY) return
            preferences.advanceLastSeenExit(exit.timestampMs)
        }
    }

    private suspend fun report(exit: ProcessExit): SendOutcome {
        val stackTrace = stackTrace(exit) ?: return SendOutcome.DONE
        return sender.send(
            NativeCrashReport.payload(stackTrace, device, versionAt(exit.timestampMs))
        )
    }

    /** What to send about [exit], or null if it is not reported. */
    private fun stackTrace(exit: ProcessExit): String? = when (exit.reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> nativeStackTrace(exit)
        else -> null
    }

    /**
     * Null when there is no usable trace, which is always so on API 30. The
     * signal alone would file every segfault under one issue.
     */
    private fun nativeStackTrace(exit: ProcessExit): String? {
        val crash = try {
            exit.openTrace()?.use(NativeTombstone::parse)
        } catch (_: Exception) {
            // Not only IOException: the system server's failures arrive as
            // unchecked ones, and one bad trace must not block later exits.
            null
        }
        val stackTrace = crash?.let(NativeCrashReport::stackTrace)
        if (stackTrace == null) Log.i(TAG, "Native crash without a usable trace; not reported")
        return stackTrace
    }

    private companion object {
        const val TAG = "ExitInfoReporter"
    }
}
