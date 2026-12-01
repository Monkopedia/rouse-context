package com.rousecontext.app.work

import com.rousecontext.app.state.AppStatePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Synchronously-readable view of the persisted
 * [AppStatePreferences.ignoreDailyTimeLimit] flag.
 *
 * [TunnelForegroundService][com.rousecontext.work.TunnelForegroundService] must
 * decide its foreground-service type synchronously inside `onCreate`/
 * `startForeground` (the call must be the first non-trivial work, with no
 * suspension). DataStore reads are async, so the initial value comes from
 * [AppStatePreferences.ignoreDailyTimeLimitSnapshot], a SharedPreferences
 * mirror, and the DataStore flow is then collected on the long-lived app scope
 * to track changes and keep that mirror seeded.
 *
 * Before #826 the initial value was a hard `false` until DataStore's first
 * emission. A push-woken cold start (the common case) reads the type in that
 * window, so an opted-in user ran every such session as `dataSync`, under the
 * 6h cap they had opted out of.
 */
class IgnoreDailyTimeLimitState(
    private val appStatePreferences: AppStatePreferences,
    appScope: CoroutineScope
) {

    @Volatile
    private var enabled: Boolean = appStatePreferences.ignoreDailyTimeLimitSnapshot()

    init {
        appScope.launch {
            appStatePreferences.observeIgnoreDailyTimeLimit().collect { value ->
                enabled = value
                // Seeds the mirror for installs that set the flag before it existed.
                appStatePreferences.mirrorIgnoreDailyTimeLimit(value)
            }
        }
    }

    fun isEnabled(): Boolean = enabled
}
