package com.rousecontext.app.support

import java.io.InputStream
import kotlin.math.abs

/**
 * Which process death an exit record is about. Wall-clock time alone will not
 * do: the clock can be changed.
 */
data class ExitId(val timestampMs: Long, val pid: Int) {
    /**
     * Android can describe one native crash by its exit record or, once that is
     * gone, by its tombstone, with times up to ten seconds apart
     * (`NativeTombstoneManager.TombstoneFile.matches`).
     */
    fun isSameExitAs(other: ExitId): Boolean =
        pid == other.pid && abs(timestampMs - other.timestampMs) <= MAX_TIME_DIFFERENCE_MS

    private companion object {
        const val MAX_TIME_DIFFERENCE_MS = 10_000
    }
}

/**
 * One earlier death of this app's process, reduced to what reporting needs.
 *
 * @param reason an `ApplicationExitInfo.REASON_*` value.
 * @param openTrace opens the platform's trace for this exit, or returns null if
 *   it kept none. For a native crash this is a protobuf tombstone on API 31+,
 *   and always null on API 30.
 */
class ProcessExit(val id: ExitId, val reason: Int, val openTrace: () -> InputStream?)

/** Seam over `getHistoricalProcessExitReasons`, which needs API 30. */
fun interface ExitHistory {
    /** Every exit the platform still knows about. Blocking. */
    fun exits(): List<ProcessExit>
}
