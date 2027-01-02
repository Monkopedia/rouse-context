package com.rousecontext.app.state

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.rousecontext.app.support.ExitBaseline
import com.rousecontext.app.support.ExitId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.appStateDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "app_state")

/**
 * Typed DataStore accessor for app-level state: first-launch marker,
 * security-check schedule knobs. Replaces the legacy `rouse_settings`
 * SharedPreferences file (see issue #116).
 */
class AppStatePreferences(
    private val context: Context,
    private val now: () -> Long = System::currentTimeMillis
) {

    private val dataStore get() = context.appStateDataStore

    suspend fun securityCheckIntervalHours(): Int =
        dataStore.data.first()[KEY_SECURITY_CHECK_INTERVAL_HOURS]
            ?: DEFAULT_INTERVAL_HOURS

    fun observeSecurityCheckIntervalHours(): Flow<Int> = dataStore.data.map {
        it[KEY_SECURITY_CHECK_INTERVAL_HOURS] ?: DEFAULT_INTERVAL_HOURS
    }

    suspend fun setSecurityCheckIntervalHours(value: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_SECURITY_CHECK_INTERVAL_HOURS] = value
        }
    }

    suspend fun idleTimeoutMinutes(): Int =
        dataStore.data.first()[KEY_IDLE_TIMEOUT_MINUTES] ?: DEFAULT_IDLE_TIMEOUT_MINUTES

    fun observeIdleTimeoutMinutes(): Flow<Int> = dataStore.data.map {
        it[KEY_IDLE_TIMEOUT_MINUTES] ?: DEFAULT_IDLE_TIMEOUT_MINUTES
    }

    suspend fun setIdleTimeoutMinutes(value: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_IDLE_TIMEOUT_MINUTES] = value
        }
    }

    suspend fun quickDisconnectSeconds(): Int =
        dataStore.data.first()[KEY_QUICK_DISCONNECT_SECONDS] ?: DEFAULT_QUICK_DISCONNECT_SECONDS

    fun observeQuickDisconnectSeconds(): Flow<Int> = dataStore.data.map {
        it[KEY_QUICK_DISCONNECT_SECONDS] ?: DEFAULT_QUICK_DISCONNECT_SECONDS
    }

    suspend fun setQuickDisconnectSeconds(value: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_QUICK_DISCONNECT_SECONDS] = value
        }
    }

    suspend fun idleTimeoutDisabled(): Boolean =
        dataStore.data.first()[KEY_IDLE_TIMEOUT_DISABLED] ?: false

    fun observeIdleTimeoutDisabled(): Flow<Boolean> = dataStore.data.map {
        it[KEY_IDLE_TIMEOUT_DISABLED] ?: false
    }

    suspend fun setIdleTimeoutDisabled(value: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_IDLE_TIMEOUT_DISABLED] = value
        }
    }

    /**
     * Whether the user has opted into "Ignore daily time limit" (foss only).
     * When ON, the tunnel foreground service runs as `specialUse` instead of
     * `dataSync`, removing Android 15's 6h/24h cap. Idle timeouts still apply.
     * Default OFF. See [com.rousecontext.work.FgsTypeSelector].
     */
    suspend fun ignoreDailyTimeLimit(): Boolean =
        dataStore.data.first()[KEY_IGNORE_DAILY_TIME_LIMIT] ?: false

    fun observeIgnoreDailyTimeLimit(): Flow<Boolean> = dataStore.data.map {
        it[KEY_IGNORE_DAILY_TIME_LIMIT] ?: false
    }

    suspend fun setIgnoreDailyTimeLimit(value: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_IGNORE_DAILY_TIME_LIMIT] = value
        }
        mirrorIgnoreDailyTimeLimit(value)
    }

    /**
     * Synchronous read of [ignoreDailyTimeLimit] for the foreground-service
     * type decision, which happens in `onCreate` where nothing may suspend
     * (#826). Backed by a SharedPreferences mirror that [setIgnoreDailyTimeLimit]
     * writes and that [com.rousecontext.app.work.IgnoreDailyTimeLimitState]
     * re-seeds from DataStore, so a cold, push-woken process sees the stored
     * value instead of a default. DataStore stays the source of truth.
     */
    fun ignoreDailyTimeLimitSnapshot(): Boolean =
        syncMirror.getBoolean(KEY_IGNORE_DAILY_TIME_LIMIT.name, false)

    /** Bring the synchronous mirror in line with [value] (a no-op when equal). */
    fun mirrorIgnoreDailyTimeLimit(value: Boolean) {
        val key = KEY_IGNORE_DAILY_TIME_LIMIT.name
        if (!syncMirror.contains(key) || syncMirror.getBoolean(key, false) != value) {
            syncMirror.edit().putBoolean(key, value).apply()
        }
    }

    private val syncMirror
        get() = context.getSharedPreferences(SYNC_MIRROR_FILE, Context.MODE_PRIVATE)

    /**
     * Whether the user has turned crash reporting ON. Default OFF: on the FOSS
     * distribution nothing is ever sent unless the user asks for it (issue
     * #546). Read on every launch by
     * [com.rousecontext.app.support.CrashReportingPreference], which is what
     * makes the choice survive a restart.
     */
    suspend fun crashReportingOptIn(): Boolean =
        dataStore.data.first()[KEY_CRASH_REPORTING_OPT_IN] ?: false

    fun observeCrashReportingOptIn(): Flow<Boolean> = dataStore.data.map {
        it[KEY_CRASH_REPORTING_OPT_IN] ?: false
    }

    /**
     * Store the choice. Turning it on also starts a new [exitBaseline] in the
     * same write, so crashes from before the user agreed are not reported (#516;
     * [ExitBaseline] describes the one exception). Turning it on when it already
     * is leaves that alone, or a crash still waiting to be reported would be lost.
     *
     * @param presentExits exits the platform lists now, or null if not known.
     *   Then no baseline is stored, and the next launch has to start one.
     */
    suspend fun setCrashReportingOptIn(value: Boolean, presentExits: List<ExitId>? = null) {
        dataStore.edit { prefs ->
            val wasOn = prefs[KEY_CRASH_REPORTING_OPT_IN] ?: false
            prefs[KEY_CRASH_REPORTING_OPT_IN] = value
            if (!value) {
                prefs.remove(KEY_EXIT_BASELINE)
            } else if (!wasOn && presentExits != null) {
                prefs[KEY_EXIT_BASELINE] =
                    ExitBaseline(now(), emptyList()).plusSeen(presentExits).encode()
            }
        }
    }

    /** Null if there is none yet, or the user has not opted in. */
    suspend fun exitBaseline(): ExitBaseline? =
        dataStore.data.first()[KEY_EXIT_BASELINE]?.let(ExitBaseline::decode)

    /**
     * Start counting from now, with [presentExits] and everything seen before
     * done with. Does nothing unless opted in.
     */
    suspend fun restartExitBaseline(presentExits: List<ExitId>) {
        dataStore.edit { prefs ->
            if (prefs[KEY_CRASH_REPORTING_OPT_IN] != true) return@edit
            val known = prefs[KEY_EXIT_BASELINE]?.let(ExitBaseline::decode)?.seen.orEmpty()
            prefs[KEY_EXIT_BASELINE] = ExitBaseline(now(), known).plusSeen(presentExits).encode()
        }
    }

    /** Record that [exits] must not be reported (again). */
    suspend fun markExitsSeen(exits: List<ExitId>) {
        dataStore.edit { prefs ->
            val current = prefs[KEY_EXIT_BASELINE]?.let(ExitBaseline::decode) ?: return@edit
            prefs[KEY_EXIT_BASELINE] = current.plusSeen(exits).encode()
        }
    }

    /**
     * Whether the first-run crash-reporting consent sheet has already been
     * shown. Set on EVERY exit from that sheet — Turn on, Not now, swipe, back
     * — so the app asks exactly once and Settings is the only other route in.
     */
    suspend fun crashReportingConsentAsked(): Boolean =
        dataStore.data.first()[KEY_CRASH_REPORTING_CONSENT_ASKED] ?: false

    suspend fun markCrashReportingConsentAsked() {
        dataStore.edit { prefs ->
            prefs[KEY_CRASH_REPORTING_CONSENT_ASKED] = true
        }
    }

    suspend fun hasLaunchedBefore(): Boolean =
        dataStore.data.first()[KEY_HAS_LAUNCHED_BEFORE] ?: false

    suspend fun markLaunched() {
        dataStore.edit { prefs ->
            prefs[KEY_HAS_LAUNCHED_BEFORE] = true
        }
    }

    /**
     * Test-only helper: restores initial state. Not referenced from production code.
     */
    internal suspend fun reset() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_SECURITY_CHECK_INTERVAL_HOURS)
            prefs.remove(KEY_HAS_LAUNCHED_BEFORE)
            prefs.remove(KEY_IDLE_TIMEOUT_MINUTES)
            prefs.remove(KEY_IDLE_TIMEOUT_DISABLED)
            prefs.remove(KEY_QUICK_DISCONNECT_SECONDS)
            prefs.remove(KEY_IGNORE_DAILY_TIME_LIMIT)
            prefs.remove(KEY_CRASH_REPORTING_OPT_IN)
            prefs.remove(KEY_CRASH_REPORTING_CONSENT_ASKED)
            prefs.remove(KEY_EXIT_BASELINE)
        }
        syncMirror.edit().clear().commit()
    }

    /** Test-only helper: the state of a user who opted in before #516 shipped. */
    internal suspend fun clearExitBaselineForTest() {
        dataStore.edit { it.remove(KEY_EXIT_BASELINE) }
    }

    companion object {
        const val DEFAULT_INTERVAL_HOURS = 12

        /** SharedPreferences file holding synchronously-readable mirrors (#826). */
        private const val SYNC_MIRROR_FILE = "app_state_sync_mirror"

        /** Default idle timeout in minutes. Mirrors the historical `IDLE_TIMEOUT_MS` (5 min). */
        const val DEFAULT_IDLE_TIMEOUT_MINUTES = 5

        /**
         * Default quick-disconnect timeout in seconds, applied after a wake with
         * no active session (discovery-only or spurious). Short so a lightweight
         * wake does not burn the Android 15 dataSync budget (6h/24h).
         */
        const val DEFAULT_QUICK_DISCONNECT_SECONDS = 30

        private val KEY_SECURITY_CHECK_INTERVAL_HOURS =
            intPreferencesKey("security_check_interval_hours")
        private val KEY_HAS_LAUNCHED_BEFORE = booleanPreferencesKey("has_launched_before")
        private val KEY_IDLE_TIMEOUT_MINUTES = intPreferencesKey("idle_timeout_minutes")
        private val KEY_IDLE_TIMEOUT_DISABLED = booleanPreferencesKey("idle_timeout_disabled")
        private val KEY_QUICK_DISCONNECT_SECONDS = intPreferencesKey("quick_disconnect_seconds")
        private val KEY_IGNORE_DAILY_TIME_LIMIT =
            booleanPreferencesKey("ignore_daily_time_limit")
        private val KEY_CRASH_REPORTING_OPT_IN =
            booleanPreferencesKey("crash_reporting_opt_in")
        private val KEY_CRASH_REPORTING_CONSENT_ASKED =
            booleanPreferencesKey("crash_reporting_consent_asked")
        private val KEY_EXIT_BASELINE = stringPreferencesKey("exit_baseline")
    }
}
