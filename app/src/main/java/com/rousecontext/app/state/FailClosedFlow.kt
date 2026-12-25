package com.rousecontext.app.state

import android.util.Log
import com.rousecontext.api.CrashReporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen

private const val RETRY_BASE_MS = 1_000L
private const val RETRY_MAX_MS = 60_000L
private const val RETRY_MAX_SHIFT = 6

/** Reports per source per process; see [failClosed]. */
internal const val MAX_FAIL_CLOSED_REPORTS = 3

/** 1s, 2s, 4s ... capped at 60s, given the consecutive failures (>= 1). */
internal fun defaultFailClosedRetryDelayMs(failures: Int): Long {
    val shift = (failures - 1).coerceIn(0, RETRY_MAX_SHIFT)
    return (RETRY_BASE_MS shl shift).coerceAtMost(RETRY_MAX_MS)
}

/**
 * Keeps a settings/state flow alive across read failures (#976, #979).
 *
 * A failure emits [deny] (so a readiness gate waiting on the first value
 * still releases, #751/#756), then re-collects after [retryDelayMs]. A
 * successful emission resets the failure streak. The first failure of each
 * streak is logged under [tag] with [message] and reported to
 * [crashReporter], at most [MAX_FAIL_CLOSED_REPORTS] times per flow, so a
 * source that loads and then fails over and over cannot flood the crash
 * pipeline. Cancellation is never retried: `retryWhen` does not see
 * cancellation of the collecting scope, and an upstream
 * [CancellationException] is rethrown rather than treated as a failed read
 * (#674).
 */
internal fun <T> Flow<T>.failClosed(
    deny: T,
    crashReporter: CrashReporter,
    tag: String,
    message: String,
    retryDelayMs: (failures: Int) -> Long = ::defaultFailClosedRetryDelayMs
): Flow<T> = flow {
    var failures = 0
    var reports = 0
    emitAll(
        this@failClosed.onEach { failures = 0 }
            .retryWhen { cause, _ ->
                if (cause is CancellationException) return@retryWhen false
                if (failures == 0 && reports < MAX_FAIL_CLOSED_REPORTS) {
                    reports++
                    Log.w(tag, message, cause)
                    crashReporter.logCaughtException(cause)
                }
                failures++
                emit(deny)
                delay(retryDelayMs(failures))
                true
            }
    )
}
