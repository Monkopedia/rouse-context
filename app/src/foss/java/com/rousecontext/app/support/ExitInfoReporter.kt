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
 * from the platform. Opting in stores an [ExitBaseline]: the time, and the ids
 * of the exits already listed. An exit counts only if it is later than that time
 * and not one of those, so changing the clock cannot make an old crash look new.
 * Where the clock leaves it unclear whether a crash came first, it is not
 * reported. A user who opted in on a version without this class has no baseline;
 * the first launch stores one and sends nothing.
 *
 * ## Once per exit
 *
 * Exits are handled oldest first, and each one's id is stored as soon as the
 * relay has answered. If a report does not get through, this stops there and the
 * next launch tries that exit again. Nothing is written to a queue: the platform
 * keeps the last 16 exits itself. So an exit pushed out of those 16 before any
 * launch gets through is lost. If the relay took a report but its answer never
 * arrived, or the process died before the id was stored, it is sent again; the
 * relay then groups it with the first one by fingerprint.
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
        val exits = history.exits().sortedBy { it.id.timestampMs }
        val baseline = preferences.exitBaseline()
        // A baseline in the future means the clock was moved back. Left alone, it
        // would silence reporting until the clock caught up.
        if (baseline == null || baseline.sinceMs > now()) {
            preferences.restartExitBaseline(exits.map { it.id })
            return
        }
        val (pending, done) = exits.partition { isPending(it, baseline) }
        // Stored, not just skipped: one stamped in the future would otherwise
        // qualify once the clock got there.
        preferences.markExitsSeen(done.map { it.id })
        for (exit in pending) {
            if (!isStillPending(exit)) continue
            if (report(exit) == SendOutcome.RETRY) return
            preferences.markExitsSeen(listOf(exit.id))
        }
    }

    /**
     * Read again before every send. The user may have opted out since the last
     * one, or opted out and back in, which makes the rest older than the opt-in.
     */
    private suspend fun isStillPending(exit: ProcessExit): Boolean {
        if (!isCollectionEnabled()) return false
        val baseline = preferences.exitBaseline() ?: return false
        return isPending(exit, baseline)
    }

    private fun isPending(exit: ProcessExit, baseline: ExitBaseline): Boolean =
        exit.reason in REPORTED_REASONS && baseline.isPending(exit.id, now())

    private suspend fun report(exit: ProcessExit): SendOutcome {
        val stackTrace = stackTrace(exit) ?: return SendOutcome.DONE
        return sender.send(
            NativeCrashReport.payload(stackTrace, device, versionAt(exit.id.timestampMs))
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
        /** Adding one also needs a branch in [stackTrace]. */
        val REPORTED_REASONS = setOf(ApplicationExitInfo.REASON_CRASH_NATIVE)
        const val TAG = "ExitInfoReporter"
    }
}
