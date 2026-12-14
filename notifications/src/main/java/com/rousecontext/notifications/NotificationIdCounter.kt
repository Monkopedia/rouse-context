package com.rousecontext.notifications

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.first

/**
 * Monotonic notification id allocator persisted in DataStore.
 *
 * Fixes issue #331: the previous in-memory [java.util.concurrent.atomic.AtomicInteger]
 * counter reset to 0 on every process cold start. Because this app is woken
 * from FCM on demand and frequently torn down between tool calls, two
 * notifications posted in separate processes both landed on id
 * [PerToolCallNotifier.BASE_ID] + 0 and the second overwrote the first.
 *
 * Each call to [next] reads the current value, writes back value+1 (wrapping
 * at [WRAP_AT]), and returns the read value. DataStore's [DataStore.edit]
 * guarantees atomicity across concurrent callers within a process, and the
 * write is durable on disk so subsequent processes continue the sequence.
 *
 * Wraparound is bounded at [WRAP_AT] (10,000) so ids stay within the
 * [PerToolCallNotifier.BASE_ID]..[PerToolCallNotifier.BASE_ID] + 9999 window
 * and never collide with other modules' notification id allocations. In
 * practice 10,000 per-call notifications between wraparounds is far more than
 * any realistic retention horizon — by the time we wrap, the earliest ids have
 * long since been dismissed or auto-cancelled.
 *
 * Issue #813: the outreach launch-request and `send_notification` families
 * use the same allocator under their own [keyName], each adding its own
 * base id so the three `base until base + WRAP_AT` windows never overlap.
 * Issue #929: [AuthRequestNotifier] uses one too, folded into its own
 * smaller window.
 */
class NotificationIdCounter(
    private val dataStore: DataStore<Preferences>,
    keyName: String = PER_TOOL_CALL_KEY
) {
    private val counterKey = intPreferencesKey(keyName)

    /**
     * Atomically read, increment, and return the next counter value.
     *
     * Returns the value BEFORE the increment, so a fresh counter returns 0
     * on the first call.
     */
    suspend fun next(): Int {
        var captured = 0
        dataStore.edit { prefs ->
            val current = prefs[counterKey] ?: 0
            captured = current
            prefs[counterKey] = (current + 1) % WRAP_AT
        }
        return captured
    }

    /**
     * Test-only: force the next [next] call to return [value]. Useful for
     * exercising the wraparound path without invoking [next] 10,000 times.
     */
    internal suspend fun seedForTest(value: Int) {
        dataStore.edit { prefs ->
            prefs[counterKey] = value
        }
    }

    /**
     * Read the current counter value without advancing it. Intended for
     * debugging/diagnostics only; production code should call [next].
     */
    suspend fun peek(): Int = dataStore.data.first()[counterKey] ?: 0

    companion object {
        /**
         * Size of the id window each counter family is confined to; callers
         * add their own base id (see [PerToolCallNotifier.BASE_ID]).
         */
        const val WRAP_AT: Int = 10_000

        /** Key for [PerToolCallNotifier] ids. Predates #813; do not rename. */
        const val PER_TOOL_CALL_KEY = "per_tool_call_counter"

        /** Key for [LaunchRequestNotifier] ids. */
        const val LAUNCH_REQUEST_KEY = "launch_request_counter"

        /** Key for the outreach `send_notification` tool's ids. */
        const val OUTREACH_NOTIFICATION_KEY = "outreach_notification_counter"

        /** Key for [AuthRequestNotifier] ids. */
        const val AUTH_REQUEST_KEY = "auth_request_counter"
    }
}
