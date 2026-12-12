package com.rousecontext.work

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.SystemClock
import android.provider.Settings

/**
 * Rouse's own accounting of Android's `dataSync` foreground-service time limit
 * (#826), so [TunnelForegroundService] can stop a few minutes BEFORE Android's
 * limit instead of depending on `Service.onTimeout` reaching the main thread
 * inside the platform's ~10s crash grace (`fgs_crash_extra_wait_duration`).
 *
 * ## What it mirrors (AOSP `ActiveServices` / `ServiceRecord.TimeLimitedFgsInfo`,
 * android15-release and android16-release, read 2026-12-01)
 *
 * - **Which types:** `dataSync` and `mediaProcessing` are the only time-limited
 *   types (`getTimeLimitedFgsType`). Rouse only ever uses `dataSync` or the foss
 *   opt-in `specialUse`, which has no limit. Enforced on API 35+ for apps
 *   targeting 35+ (`FGS_INTRODUCE_TIME_LIMITS`); see [isTimeLimited].
 * - **Runtime clock:** the platform accumulates runtime in `uptimeMillis`, so
 *   we do too. Same clock, so there is no drift to absorb; it is monotonic and
 *   unaffected by wall-clock changes. No wall-clock time is used anywhere.
 * - **Reset:** NOT a rolling 24h window. The total is reset only at a
 *   `startForeground`, and only when the *previous* session started more than
 *   24h earlier (`elapsedRealtime`), or the app is TOP at that moment, or it
 *   was TOP after a platform timeout. Sessions that start less than 24h apart
 *   keep accumulating indefinitely. We mirror the 24h rule exactly and do NOT
 *   mirror the TOP resets: under-counting is the dangerous direction, and our
 *   early stops never record a platform timeout for the third rule to key off.
 * - **shortService wakes (#921):** a `shortService` start, and a change from
 *   `shortService` to `dataSync`, skip the branch that applies those resets,
 *   though the change still counts as a session start for the 24h anchor
 *   (`maybeUpdateFgsTrackingLocked` → `noteFgsFgsStart`). Hence
 *   [noteUpgradeStart]/[canUpgrade] apply no reset, and [isRealStartDue] tells
 *   the service when a wake must be a real `dataSync` start so the platform
 *   can reset at all.
 * - **Reboot:** the platform's record lives in system_server memory, so a
 *   reboot clears it. We detect a reboot from `Settings.Global.BOOT_COUNT`, or
 *   from `elapsedRealtime` going backwards where the count is unavailable.
 *
 * The record is persisted (see [SharedPreferencesDataSyncBudgetStore]) so it
 * survives process death, which is the common case for a push-woken service.
 * If the process dies mid-session, the open segment is closed at its last
 * checkpoint plus one [checkpointIntervalMs] — the platform counted up to the
 * process death, which is at most that late.
 *
 * ## Recovery after a pause (hybrid; owner, 2026-12-01)
 *
 * Android also resets when the app reaches the foreground after a *recorded*
 * platform timeout. Our early stop means no timeout is ever recorded, so on
 * its own that reset could never fire. Hence:
 * 1. First exhaustion: stop at limit minus margin (the service's watchdog).
 * 2. The user opens the app while the budget is spent ([onAppForeground]):
 *    a persisted override allows the next start and suppresses the early stop
 *    ([isEarlyStopSuppressed]), so that session runs into Android's own limit
 *    and `onTimeout`. Accounting keeps running throughout.
 * 3. `onTimeout` ([noteOnTimeout]), or Android refusing a start for the limit
 *    ([notePlatformRefusal]), clears the override, so wakes refuse again
 *    until the next app open, and the next [onAppForeground] resets the total,
 *    mirroring the platform's "TOP after a recorded timeout" reset.
 *
 * Callers on API < 35 or with a non-limited type must not consult this at all;
 * [isTimeLimited] is the gate.
 */
class DataSyncBudget(
    private val store: DataSyncBudgetStore,
    private val clock: DataSyncBudgetClock,
    val limitMs: Long = DEFAULT_LIMIT_MS,
    val marginMs: Long = DEFAULT_MARGIN_MS,
    val checkpointIntervalMs: Long = DEFAULT_CHECKPOINT_INTERVAL_MS
) {

    /**
     * True while a session started by THIS process is open. An open segment in
     * the persisted record without this flag belongs to a process that died.
     */
    @Volatile
    private var runningHere = false

    /** Runtime counted against the limit right now, live session included. */
    @Synchronized
    fun usedMs(): Long {
        val record = effectiveRecord()
        val live = record.openSegmentStartUptimeMs
            ?.let { (clock.uptimeMs() - it).coerceAtLeast(0) }
            ?: 0L
        return record.totalRuntimeMs + live
    }

    fun remainingMs(): Long = limitMs - usedMs()

    /** Time until the session must stop to stay [marginMs] ahead of the platform. */
    fun msUntilEarlyStop(): Long = remainingMs() - marginMs

    /**
     * Whether a new `dataSync` start is allowed. Applies the 24h reset the
     * platform would apply at that start, without persisting it.
     */
    @Synchronized
    fun canStart(): Boolean {
        val record = effectiveRecord()
        if (isDueForReset(record)) return true
        return record.earlyStopSuppressed || isUnspent(record)
    }

    /** True while the hybrid override lets the session run to Android's own limit. */
    @Synchronized
    fun isEarlyStopSuppressed(): Boolean = effectiveRecord().earlyStopSuppressed

    /**
     * The app came to the foreground (Android's TOP). After a recorded platform
     * timeout this resets the budget, as the platform will at the next start;
     * otherwise, if the budget is spent, it sets the override (step 2 above).
     */
    @Synchronized
    fun onAppForeground() {
        val record = effectiveRecord()
        when {
            record.platformTimedOut -> save(
                record.copy(
                    totalRuntimeMs = 0L,
                    openSegmentStartUptimeMs = record.openSegmentStartUptimeMs?.let {
                        clock.uptimeMs()
                    },
                    earlyStopSuppressed = false,
                    platformTimedOut = false,
                    // The platform applies this reset at its next real
                    // time-limited start only (#921): see isRealStartDue.
                    realStartDue = true
                )
            )
            !record.earlyStopSuppressed && !isUnspent(record) && !isDueForReset(record) ->
                save(record.copy(earlyStopSuppressed = true))
        }
    }

    private fun isUnspent(record: DataSyncBudgetRecord): Boolean {
        val live = record.openSegmentStartUptimeMs
            ?.let { (clock.uptimeMs() - it).coerceAtLeast(0) }
            ?: 0L
        return limitMs - record.totalRuntimeMs - live - marginMs > 0
    }

    /**
     * Whether a `shortService` wake may change to `dataSync` (#921). Unlike
     * [canStart], no reset applies: AOSP evaluates its reset rules only in the
     * time-limited branch of `setServiceForegroundInnerLocked`, which a
     * SHORT_SERVICE -> dataSync change skips. Refused while a reset is owed to
     * a real start ([isRealStartDue] after a timeout), since our total already
     * assumed it.
     */
    @Synchronized
    fun canUpgrade(): Boolean {
        val record = effectiveRecord()
        if (record.realStartDue) return false
        return record.earlyStopSuppressed || isUnspent(record)
    }

    /**
     * Whether the next start must be a real `dataSync` start, not a
     * `shortService` one (#921), because only a real start lets the platform
     * reset its total: either the 24h rule applies and there is runtime to
     * reset, or the app was opened after a platform timeout.
     *
     * The 24h anchor is the latest time-limited session start, upgrades
     * included: AOSP's `maybeUpdateFgsTrackingLocked` calls `noteFgsFgsStart`
     * for a SHORT_SERVICE -> dataSync change too, which re-sets
     * `mFirstFgsStartRealtime`. Our anchor is read just after `startForeground`
     * returns, so it is never earlier than the platform's: when we see more
     * than 24h, the platform does as well.
     */
    @Synchronized
    fun isRealStartDue(): Boolean {
        val record = effectiveRecord()
        return record.realStartDue || (isDueForReset(record) && record.totalRuntimeMs > 0)
    }

    /** Call right after a successful real `startForeground` with a time-limited type. */
    @Synchronized
    fun noteStart() {
        var record = closeOpenSegment(effectiveRecord(), clock.uptimeMs())
        if (isDueForReset(record)) {
            record = record.copy(
                totalRuntimeMs = 0L,
                earlyStopSuppressed = false,
                platformTimedOut = false
            )
        }
        openSession(record.copy(realStartDue = false))
    }

    /**
     * Call right after a `shortService` wake changed to a time-limited type
     * (#921). Counts from here and re-anchors the 24h window, as AOSP does,
     * but applies no reset: the platform skips its reset rules on that change.
     */
    @Synchronized
    fun noteUpgradeStart() {
        openSession(closeOpenSegment(effectiveRecord(), clock.uptimeMs()))
    }

    private fun openSession(record: DataSyncBudgetRecord) {
        val now = clock.uptimeMs()
        save(
            record.copy(
                sessionStartElapsedMs = clock.elapsedRealtimeMs(),
                openSegmentStartUptimeMs = now,
                lastCheckpointUptimeMs = now
            )
        )
        runningHere = true
    }

    /** Persist proof the session is still alive, bounding the loss on process death. */
    @Synchronized
    fun checkpoint() {
        if (!runningHere) return
        save(effectiveRecord().copy(lastCheckpointUptimeMs = clock.uptimeMs()))
    }

    /** Close the live session. Idempotent; safe from every stop path. */
    @Synchronized
    fun noteStop() {
        if (!runningHere) return
        runningHere = false
        save(closeOpenSegment(store.load(), clock.uptimeMs()))
    }

    /**
     * Record that the platform called `onTimeout`, with how far that was from
     * our own computed limit. A negative [OnTimeoutReport.deltaToLimitMs] means
     * the platform's limit came first (we under-counted, or an OEM shortened the
     * limit); with the early stop working, any `onTimeout` at all is a signal.
     */
    @Synchronized
    fun noteOnTimeout(
        elapsedRealtimeMs: Long = clock.elapsedRealtimeMs(),
        uptimeMs: Long = clock.uptimeMs()
    ): OnTimeoutReport {
        val used = usedMs()
        val report = OnTimeoutReport(
            elapsedRealtimeMs = elapsedRealtimeMs,
            uptimeMs = uptimeMs,
            usedMs = used,
            deltaToLimitMs = used - limitMs
        )
        save(
            effectiveRecord().copy(
                lastOnTimeout = report,
                earlyStopSuppressed = false,
                platformTimedOut = true
            )
        )
        return report
    }

    /**
     * Android refused a time-limited `startForeground` because its limit is
     * spent. It only does that once it has recorded a timeout, so this marks
     * the same state as [noteOnTimeout]: the override ends, and the next app
     * open resets. Keeps a lost `onTimeout` from leaving the override stuck.
     */
    @Synchronized
    fun notePlatformRefusal() {
        save(effectiveRecord().copy(earlyStopSuppressed = false, platformTimedOut = true))
    }

    fun lastOnTimeout(): OnTimeoutReport? = store.load().lastOnTimeout

    private fun save(record: DataSyncBudgetRecord) {
        store.save(
            record.copy(
                bootCount = clock.bootCount(),
                savedAtElapsedMs = clock.elapsedRealtimeMs()
            )
        )
    }

    /** The persisted record with reboot and dead-process corrections applied. */
    private fun effectiveRecord(): DataSyncBudgetRecord {
        val record = store.load()
        if (isAfterReboot(record)) {
            return DataSyncBudgetRecord(lastOnTimeout = record.lastOnTimeout)
        }
        if (record.openSegmentStartUptimeMs != null && !runningHere) {
            val lastAlive = record.lastCheckpointUptimeMs ?: record.openSegmentStartUptimeMs
            val assumedEnd = minOf(clock.uptimeMs(), lastAlive + checkpointIntervalMs)
            return closeOpenSegment(record, assumedEnd)
        }
        return record
    }

    private fun isAfterReboot(record: DataSyncBudgetRecord): Boolean {
        if (record == DataSyncBudgetRecord(lastOnTimeout = record.lastOnTimeout)) return false
        val bootCount = clock.bootCount()
        if (bootCount != null && record.bootCount != null) {
            return bootCount != record.bootCount
        }
        return clock.elapsedRealtimeMs() < record.savedAtElapsedMs
    }

    private fun isDueForReset(record: DataSyncBudgetRecord): Boolean {
        if (record.openSegmentStartUptimeMs != null) return false
        val sessionStart = record.sessionStartElapsedMs ?: return false
        return clock.elapsedRealtimeMs() - sessionStart > RESET_WINDOW_MS
    }

    private fun closeOpenSegment(record: DataSyncBudgetRecord, endUptimeMs: Long) =
        record.openSegmentStartUptimeMs?.let { start ->
            record.copy(
                totalRuntimeMs = record.totalRuntimeMs + (endUptimeMs - start).coerceAtLeast(0),
                openSegmentStartUptimeMs = null,
                lastCheckpointUptimeMs = null
            )
        } ?: record

    /** An `onTimeout` delivery, kept for crash-report breadcrumbs. No PII. */
    data class OnTimeoutReport(
        val elapsedRealtimeMs: Long,
        val uptimeMs: Long,
        val usedMs: Long,
        val deltaToLimitMs: Long
    ) {
        fun toBreadcrumb(): String = "fgs_onTimeout elapsedRealtimeMs=$elapsedRealtimeMs " +
            "uptimeMs=$uptimeMs ourUsedMs=$usedMs deltaToLimitMs=$deltaToLimitMs"
    }

    companion object {
        const val PREFS_NAME = "datasync_budget"

        /** Android's default `data_sync_fgs_timeout_duration`: 6 hours. */
        const val DEFAULT_LIMIT_MS = 6 * 60 * 60_000L

        /**
         * Stop this far ahead of the platform limit. Five minutes is 1.4% of
         * the budget and covers, with room to spare: the platform's 10s crash
         * grace, a main-thread stall delaying our own stop timer (the worst
         * seen, #542, was ~60s), and the one-checkpoint over-count assumed when
         * a process dies mid-session.
         */
        const val DEFAULT_MARGIN_MS = 5 * 60_000L

        const val DEFAULT_CHECKPOINT_INTERVAL_MS = 60_000L

        /** AOSP resets when the previous session started more than 24h ago. */
        const val RESET_WINDOW_MS = 24 * 60 * 60_000L

        /**
         * AOSP's message when it refuses a start because the time limit was
         * recorded as exhausted (ActiveServices, android15/16-release). The
         * same exception type is also thrown for background-start
         * restrictions, which say nothing about the time limit.
         */
        const val TIME_LIMIT_REFUSAL_MARKER = "Time limit already exhausted"

        /** First API level that enforces the `dataSync` limit (Android 15). */
        const val FIRST_LIMITED_SDK = 35

        /** Whether [fgsType] is subject to the `dataSync` time limit on [sdkInt]. */
        fun isTimeLimited(fgsType: Int, sdkInt: Int): Boolean {
            val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            return sdkInt >= FIRST_LIMITED_SDK && (fgsType and dataSync) == dataSync
        }
    }
}

/** The persisted state behind [DataSyncBudget]. Clock values are per-boot. */
data class DataSyncBudgetRecord(
    val bootCount: Int? = null,
    val savedAtElapsedMs: Long = 0L,
    /** elapsedRealtime of the latest session start (AOSP `mFirstFgsStartRealtime`). */
    val sessionStartElapsedMs: Long? = null,
    /** Uptime runtime of closed sessions since the last reset. */
    val totalRuntimeMs: Long = 0L,
    val openSegmentStartUptimeMs: Long? = null,
    val lastCheckpointUptimeMs: Long? = null,
    /** Hybrid step 2: the user opened the app while spent; run to Android's limit. */
    val earlyStopSuppressed: Boolean = false,
    /** Android called `onTimeout` since the last reset; the next app open resets. */
    val platformTimedOut: Boolean = false,
    /**
     * The app was opened after a platform timeout and [totalRuntimeMs] was
     * already reset for it, but Android resets only at its next real
     * time-limited start (#921). Until then no `shortService` start or upgrade.
     */
    val realStartDue: Boolean = false,
    val lastOnTimeout: DataSyncBudget.OnTimeoutReport? = null
)

interface DataSyncBudgetStore {
    fun load(): DataSyncBudgetRecord
    fun save(record: DataSyncBudgetRecord)
}

interface DataSyncBudgetClock {
    fun uptimeMs(): Long
    fun elapsedRealtimeMs(): Long

    /** `Settings.Global.BOOT_COUNT`, or null where it cannot be read. */
    fun bootCount(): Int?
}

class AndroidDataSyncBudgetClock(private val contentResolver: ContentResolver) :
    DataSyncBudgetClock {
    constructor(context: Context) : this(context.contentResolver)

    override fun uptimeMs(): Long = SystemClock.uptimeMillis()
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun bootCount(): Int? = Settings.Global.getInt(
        contentResolver,
        Settings.Global.BOOT_COUNT,
        -1
    ).takeIf { it >= 0 }
}

/**
 * SharedPreferences, not DataStore: the record is read synchronously on the push
 * thread before `startForegroundService` and in `onCreate` right after
 * `startForeground`, where nothing may suspend. Writes use `commit()` so a
 * process death right after a stop or an `onTimeout` cannot lose them.
 */
class SharedPreferencesDataSyncBudgetStore(private val prefs: SharedPreferences) :
    DataSyncBudgetStore {

    override fun load(): DataSyncBudgetRecord {
        val timeoutUsed = prefs.longOrNull(KEY_TIMEOUT_USED)
        return DataSyncBudgetRecord(
            bootCount = if (prefs.contains(
                    KEY_BOOT_COUNT
                )
            ) {
                prefs.getInt(KEY_BOOT_COUNT, 0)
            } else {
                null
            },
            savedAtElapsedMs = prefs.getLong(KEY_SAVED_AT, 0L),
            sessionStartElapsedMs = prefs.longOrNull(KEY_SESSION_START),
            totalRuntimeMs = prefs.getLong(KEY_TOTAL, 0L),
            openSegmentStartUptimeMs = prefs.longOrNull(KEY_OPEN_START),
            lastCheckpointUptimeMs = prefs.longOrNull(KEY_CHECKPOINT),
            earlyStopSuppressed = prefs.getBoolean(KEY_OVERRIDE, false),
            platformTimedOut = prefs.getBoolean(KEY_TIMED_OUT, false),
            realStartDue = prefs.getBoolean(KEY_REAL_START_DUE, false),
            lastOnTimeout = timeoutUsed?.let {
                DataSyncBudget.OnTimeoutReport(
                    elapsedRealtimeMs = prefs.getLong(KEY_TIMEOUT_ELAPSED, 0L),
                    uptimeMs = prefs.getLong(KEY_TIMEOUT_UPTIME, 0L),
                    usedMs = it,
                    deltaToLimitMs = prefs.getLong(KEY_TIMEOUT_DELTA, 0L)
                )
            }
        )
    }

    override fun save(record: DataSyncBudgetRecord) {
        val editor = prefs.edit()
        if (record.bootCount != null) {
            editor.putInt(KEY_BOOT_COUNT, record.bootCount)
        } else {
            editor.remove(KEY_BOOT_COUNT)
        }
        editor.putLong(KEY_SAVED_AT, record.savedAtElapsedMs)
        editor.putLongOrRemove(KEY_SESSION_START, record.sessionStartElapsedMs)
        editor.putLong(KEY_TOTAL, record.totalRuntimeMs)
        editor.putLongOrRemove(KEY_OPEN_START, record.openSegmentStartUptimeMs)
        editor.putLongOrRemove(KEY_CHECKPOINT, record.lastCheckpointUptimeMs)
        editor.putBoolean(KEY_OVERRIDE, record.earlyStopSuppressed)
        editor.putBoolean(KEY_TIMED_OUT, record.platformTimedOut)
        editor.putBoolean(KEY_REAL_START_DUE, record.realStartDue)
        val timeout = record.lastOnTimeout
        editor.putLongOrRemove(KEY_TIMEOUT_ELAPSED, timeout?.elapsedRealtimeMs)
        editor.putLongOrRemove(KEY_TIMEOUT_UPTIME, timeout?.uptimeMs)
        editor.putLongOrRemove(KEY_TIMEOUT_USED, timeout?.usedMs)
        editor.putLongOrRemove(KEY_TIMEOUT_DELTA, timeout?.deltaToLimitMs)
        editor.commit()
    }

    private fun SharedPreferences.longOrNull(key: String): Long? =
        if (contains(key)) getLong(key, 0L) else null

    private fun SharedPreferences.Editor.putLongOrRemove(key: String, value: Long?) {
        if (value != null) putLong(key, value) else remove(key)
    }

    private companion object {
        const val KEY_BOOT_COUNT = "boot_count"
        const val KEY_SAVED_AT = "saved_at_elapsed_ms"
        const val KEY_SESSION_START = "session_start_elapsed_ms"
        const val KEY_TOTAL = "total_runtime_ms"
        const val KEY_OPEN_START = "open_segment_start_uptime_ms"
        const val KEY_CHECKPOINT = "last_checkpoint_uptime_ms"
        const val KEY_OVERRIDE = "early_stop_suppressed"
        const val KEY_TIMED_OUT = "platform_timed_out"
        const val KEY_REAL_START_DUE = "real_start_due"
        const val KEY_TIMEOUT_ELAPSED = "last_on_timeout_elapsed_ms"
        const val KEY_TIMEOUT_UPTIME = "last_on_timeout_uptime_ms"
        const val KEY_TIMEOUT_USED = "last_on_timeout_used_ms"
        const val KEY_TIMEOUT_DELTA = "last_on_timeout_delta_ms"
    }
}
