package com.rousecontext.app.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.McpIntegration
import com.rousecontext.api.NotificationSettingsProvider
import com.rousecontext.api.PostSessionMode
import com.rousecontext.app.delivery.BackgroundDelivery
import com.rousecontext.app.delivery.NoOpBackgroundDelivery
import com.rousecontext.app.state.AppStatePreferences
import com.rousecontext.app.state.ThemeMode
import com.rousecontext.app.state.ThemePreference
import com.rousecontext.app.support.CrashReportingPreference
import com.rousecontext.app.ui.screens.BackgroundDeliveryRowState
import com.rousecontext.app.ui.screens.PostSessionModeOption
import com.rousecontext.app.ui.screens.SecurityCheckIntervalOption
import com.rousecontext.app.ui.screens.SettingsState
import com.rousecontext.app.ui.screens.ThemeModeOption
import com.rousecontext.app.ui.screens.TrustOverallStatus
import com.rousecontext.app.ui.screens.TrustStatusState
import com.rousecontext.tunnel.CertificateStore
import com.rousecontext.tunnel.RelayApiClient
import com.rousecontext.tunnel.RelayApiResult
import com.rousecontext.work.SecurityCheckPreferences
import com.rousecontext.work.SecurityCheckWorker
import com.rousecontext.work.SpuriousWakePreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Snapshot of spurious-wake telemetry surfaced in Settings.
 *
 * @property rolling24h count of spurious wakes within the last 24 hours
 * @property total lifetime count of all completed wake cycles
 */
private data class Quint<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

/** Connection-section settings read together from DataStore. */
private data class IdleSettings(
    val minutes: Int,
    val disabled: Boolean,
    val quickSeconds: Int,
    val ignoreDailyTimeLimit: Boolean
)

data class SpuriousWakeStats(val rolling24h: Int, val total: Long) {
    companion object {
        val EMPTY = SpuriousWakeStats(rolling24h = 0, total = 0L)
    }
}

/**
 * Reads and writes settings: idle timeout, notification mode,
 * battery optimization status, trust status from security checks.
 */
@Suppress("LongParameterList")
class SettingsViewModel(
    private val notificationSettingsProvider: NotificationSettingsProvider,
    private val themePreference: ThemePreference,
    private val relayApiClient: RelayApiClient,
    private val certStore: CertificateStore,
    private val integrations: List<McpIntegration> = emptyList(),
    private val securityCheckPreferences: SecurityCheckPreferences? = null,
    private val appStatePreferences: AppStatePreferences? = null,
    /**
     * Reports whether the app is currently exempt from battery optimization.
     * Read on each refresh so returning from the system battery-settings screen
     * (which triggers a refresh on resume) reflects the new state. Defaults to a
     * conservative "not exempt" when absent (tests only).
     */
    private val batteryExemptProvider: () -> Boolean = { false },
    spuriousWakesFlow: Flow<SpuriousWakeStats> = flowOf(SpuriousWakeStats.EMPTY),
    /**
     * Background-delivery seam (issue #463). On the foss flavor this drives the
     * "Background delivery" Settings row; on google it is [NoOpBackgroundDelivery]
     * ([BackgroundDelivery.isSupported] == false) so the row is absent.
     */
    private val backgroundDelivery: BackgroundDelivery = NoOpBackgroundDelivery,
    /**
     * Capability flag for the foss-only "Ignore daily time limit" toggle. Bound
     * true in the foss DistributionModule, false on google. Gates whether the
     * Settings row is rendered at all — google never sees it.
     */
    private val canIgnoreDailyLimit: Boolean = false,
    /**
     * Crash-reporting consent (issue #546). Absent in tests that don't exercise
     * the Support switch; the row is then hidden and the toggle is a no-op,
     * matching the google distribution.
     */
    private val crashReportingPreference: CrashReportingPreference? = null,
    /**
     * Applies a check-interval choice to WorkManager — enqueue at the chosen
     * cadence, or cancel for [SecurityCheckIntervalOption.NEVER]. A seam rather
     * than a direct `SecurityCheckScheduler` call so the ViewModel stays free of
     * `Context`; bound in `AppModule`. No-op default for tests that don't
     * exercise scheduling.
     */
    private val applySecurityCheckSchedule: (SecurityCheckIntervalOption) -> Unit = {},
    /**
     * Source of each integration's enabled flag. "Generate new address" sends
     * only enabled integrations: sending a disabled one would make the relay
     * mint a secret for it and undo the disable relay-side.
     */
    private val integrationStateStore: IntegrationStateStore,
    /**
     * Enabled third-party providers (#850). They hold relay secrets too, so
     * "Generate new address" must include them or the rotation would drop
     * their URLs.
     */
    private val externalIntegrations: ExternalIntegrations = ExternalIntegrations.None
) : ViewModel() {

    private val refreshTrigger = MutableStateFlow(0)
    private val rotateInProgress = MutableStateFlow(false)
    private val rotateError = MutableStateFlow<String?>(null)

    /**
     * Reactive trust status: recomputed whenever the underlying
     * [SecurityCheckPreferences] values change. Falls back to a single emission
     * of `null` when the accessor is absent (tests only).
     */
    private val trustStatusFlow: Flow<TrustStatusState?> =
        securityCheckPreferences?.let { prefs ->
            combine(
                prefs.observeLastCheckAt(),
                prefs.observeSelfCertResult(),
                prefs.observeCtLogResult(),
                prefs.observeCertFingerprint(),
                prefs.observeSecurityCheckEnabled()
            ) { lastCheck, self, ct, fingerprint, enabled ->
                if (lastCheck == 0L) {
                    null
                } else {
                    // Derived from the live setting, not only from what the
                    // worker last wrote: picking `Never` must read as off
                    // immediately, rather than showing the previous run's
                    // result until an interval that no longer fires elapses.
                    val selfDisplay = displayResult(self, enabled)
                    val ctDisplay = displayResult(ct, enabled)
                    TrustStatusState(
                        lastCheckTime = lastCheck,
                        selfCheckResult = selfDisplay,
                        ctCheckResult = ctDisplay,
                        certFingerprint = fingerprint,
                        overallStatus = computeOverallStatus(selfDisplay, ctDisplay)
                    )
                }
            }
        } ?: flowOf(null)

    /**
     * The check-interval control's current value, decoded from the two
     * preferences that back it: the hour count in [AppStatePreferences] and the
     * enabled flag in [SecurityCheckPreferences]. Combined here rather than in
     * the UI so `Never` and a cadence arrive as one value.
     */
    private val intervalFlow: Flow<SecurityCheckIntervalOption> = combine(
        appStatePreferences?.observeSecurityCheckIntervalHours()
            ?: flowOf(AppStatePreferences.DEFAULT_INTERVAL_HOURS),
        securityCheckPreferences?.observeSecurityCheckEnabled()
            ?: flowOf(SecurityCheckPreferences.DEFAULT_SECURITY_CHECK_ENABLED)
    ) { hours, enabled -> SecurityCheckIntervalOption.from(enabled, hours) }

    /**
     * (idle-timeout minutes, idle-timeout disabled, quick-disconnect seconds,
     * ignore-daily-time-limit) from DataStore, with defaults.
     */
    private val idleTimeoutFlow: Flow<IdleSettings> =
        appStatePreferences?.let { prefs ->
            combine(
                prefs.observeIdleTimeoutMinutes(),
                prefs.observeIdleTimeoutDisabled(),
                prefs.observeQuickDisconnectSeconds(),
                prefs.observeIgnoreDailyTimeLimit()
            ) { minutes, disabled, quickSeconds, ignoreDailyLimit ->
                IdleSettings(minutes, disabled, quickSeconds, ignoreDailyLimit)
            }
        } ?: flowOf(
            IdleSettings(
                minutes = AppStatePreferences.DEFAULT_IDLE_TIMEOUT_MINUTES,
                disabled = false,
                quickSeconds = AppStatePreferences.DEFAULT_QUICK_DISCONNECT_SECONDS,
                ignoreDailyTimeLimit = false
            )
        )

    /**
     * Stored crash-reporting consent (issue #546), driving the Support switch.
     * `false` when there is no consent seam — the google distribution and tests
     * that don't exercise the row, both of which also hide it.
     */
    private val crashReportingFlow: Flow<Boolean> =
        crashReportingPreference?.observeOptIn() ?: flowOf(false)

    val state: StateFlow<SettingsState> = combine(
        combine(
            refreshTrigger,
            themePreference.themeMode,
            rotateInProgress,
            rotateError,
            spuriousWakesFlow
        ) { _, themeMode, rotating, rotateErr, spurious ->
            // Battery-exempt is a point-in-time PowerManager read; re-evaluate it
            // whenever the refresh trigger (or any of these flows) emits, so a
            // resume-driven refresh() picks up a change made in system settings.
            Quint(themeMode, rotating, rotateErr, spurious, batteryExemptProvider())
        },
        // Paired rather than passed separately: `combine` tops out at five
        // flows and the outer call is already using all five.
        combine(
            notificationSettingsProvider.observeSettings(),
            crashReportingFlow
        ) { notificationSettings, crashReporting -> notificationSettings to crashReporting },
        trustStatusFlow,
        intervalFlow,
        idleTimeoutFlow
    ) { tuple, notificationAndCrash, trust, interval, idle ->
        val themeMode = tuple.a
        val rotating = tuple.b
        val rotateErr = tuple.c
        val spurious = tuple.d
        val batteryExempt = tuple.e
        val settings = notificationAndCrash.first
        val crashReportingEnabled = notificationAndCrash.second
        SettingsState(
            idleTimeoutMinutes = idle.minutes,
            idleTimeoutDisabled = idle.disabled,
            quickDisconnectSeconds = idle.quickSeconds,
            canIgnoreDailyLimit = canIgnoreDailyLimit,
            ignoreDailyTimeLimit = idle.ignoreDailyTimeLimit,
            batteryOptimizationExempt = batteryExempt,
            showBatteryWarning = !batteryExempt,
            canControlCrashReporting = crashReportingPreference?.isUserControlled == true,
            crashReportingEnabled = crashReportingEnabled,
            postSessionMode = settings.postSessionMode.toOption(),
            themeMode = themeMode.toOption(),
            securityCheckInterval = interval,
            trustStatus = trust,
            canRotateAddress = !rotating,
            rotationCooldownMessage = rotateErr,
            // foss only: read synchronously here (re-read on each refresh()
            // trigger, e.g. ON_RESUME) so a distributor chosen in the picker is
            // reflected when returning to Settings. Null on google → no row.
            backgroundDelivery = if (backgroundDelivery.isSupported) {
                BackgroundDeliveryRowState(
                    distributorName = backgroundDelivery.activeDistributorName()
                )
            } else {
                null
            },
            spuriousWakesLast24h = spurious.rolling24h,
            totalWakesLifetime = spurious.total,
            isLoading = false,
            errorMessage = null
        )
    }.catch { cause ->
        emit(
            SettingsState(
                isLoading = false,
                errorMessage = cause.message ?: "Could not load settings."
            )
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = SettingsState(isLoading = true)
    )

    /**
     * Toggle state for "Show all MCP messages in audit history". Backed by
     * [NotificationSettingsProvider.observeSettings] so reads reflect any
     * concurrent write (e.g. from the Audit tab).
     */
    val showAllMcpMessages: StateFlow<Boolean> = notificationSettingsProvider
        .observeSettings()
        .map { it.showAllMcpMessages }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = false
        )

    /** Persist the show-all-MCP-messages toggle. */
    fun setShowAllMcpMessages(value: Boolean) {
        viewModelScope.launch {
            notificationSettingsProvider.setShowAllMcpMessages(value)
        }
    }

    fun setIdleTimeout(minutes: Int) {
        viewModelScope.launch {
            appStatePreferences?.setIdleTimeoutMinutes(minutes)
            refresh()
        }
    }

    fun setQuickDisconnect(seconds: Int) {
        viewModelScope.launch {
            appStatePreferences?.setQuickDisconnectSeconds(seconds)
            refresh()
        }
    }

    fun setDisableTimeout(disabled: Boolean) {
        viewModelScope.launch {
            appStatePreferences?.setIdleTimeoutDisabled(disabled)
            refresh()
        }
    }

    /**
     * Persist the foss-only "Ignore daily time limit" toggle. Changes the
     * tunnel FGS type to `specialUse` (no Android 15 6h cap) on the next service
     * start. Does NOT alter idle timeouts.
     */
    fun setIgnoreDailyTimeLimit(enabled: Boolean) {
        viewModelScope.launch {
            appStatePreferences?.setIgnoreDailyTimeLimit(enabled)
            refresh()
        }
    }

    /**
     * Persist the "Send crash reports" switch and apply it immediately, so
     * turning it on covers a crash in this session and turning it off stops
     * collection without waiting for a restart. Issue #546.
     */
    fun setCrashReportingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            crashReportingPreference?.setOptIn(enabled)
        }
    }

    fun setPostSessionMode(mode: PostSessionModeOption) {
        viewModelScope.launch {
            notificationSettingsProvider.setPostSessionMode(mode.toDomain())
            refresh()
        }
    }

    fun setThemeMode(mode: ThemeModeOption) {
        viewModelScope.launch {
            themePreference.setThemeMode(mode.toDomain())
        }
    }

    /**
     * Persist the check-interval choice and apply it to WorkManager now.
     *
     * `Never` writes the enabled flag and cancels the scheduled work; it does
     * NOT overwrite the stored hour count, so switching back restores the
     * user's previous cadence instead of resetting to 12h.
     *
     * The scheduling call is not deferred to the next app start: leaving the
     * periodic work enqueued after the user selected `Never` is precisely the
     * "control that appears to work and changes nothing" shape this is meant to
     * avoid. [SecurityCheckWorker] enforces the flag as well, which is what
     * covers the one-time opportunistic run that this cannot cancel.
     */
    fun setSecurityCheckInterval(interval: SecurityCheckIntervalOption) {
        viewModelScope.launch {
            val hours = interval.hours
            if (hours != null) {
                appStatePreferences?.setSecurityCheckIntervalHours(hours)
            }
            securityCheckPreferences?.setSecurityCheckEnabled(hours != null)
            applySecurityCheckSchedule(interval)
            refresh()
        }
    }

    fun rotateSecret() {
        viewModelScope.launch {
            rotateInProgress.value = true
            rotateError.value = null

            val subdomain = certStore.getSubdomain()
            if (subdomain == null) {
                rotateError.value = "Device not registered"
                rotateInProgress.value = false
                return@launch
            }
            // Only enabled integrations: a disabled one must stay without a
            // secret on the relay. rotateAll makes the relay replace every
            // secret, so every previous URL stops working.
            externalIntegrations.awaitReady()
            val integrationIds = integrations.map { it.id }
                .filter { integrationStateStore.isUserEnabled(it) } +
                externalIntegrations.enabledIds.value.sorted()

            when (
                val result = relayApiClient.updateSecrets(
                    subdomain,
                    integrationIds,
                    rotateAll = true
                )
            ) {
                is RelayApiResult.Success -> {
                    certStore.storeIntegrationSecrets(result.data.secrets)
                }
                is RelayApiResult.RateLimited -> {
                    rotateError.value = "Rate limited. Try again later."
                }
                is RelayApiResult.Error -> {
                    rotateError.value = "Failed: ${result.message}"
                }
                is RelayApiResult.NetworkError -> {
                    rotateError.value = "Network error"
                }
            }
            rotateInProgress.value = false
        }
    }

    fun acknowledgeAlert() {
        viewModelScope.launch {
            securityCheckPreferences?.clearResults()
            refresh()
        }
    }

    fun refresh() {
        viewModelScope.launch {
            refreshTrigger.value++
        }
    }

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L

        /**
         * Build a flow that tracks spurious-wake stats written by
         * [com.rousecontext.work.DataStoreSpuriousWakeRecorder]. Emits on
         * first collection and whenever the underlying DataStore changes.
         */
        fun spuriousWakeStatsFlow(
            preferences: SpuriousWakePreferences,
            clock: () -> Long = { System.currentTimeMillis() }
        ): Flow<SpuriousWakeStats> = preferences.observeCounters().map { counters ->
            val rolling = SpuriousWakePreferences.countWithinWindow(
                counters.serializedTimestamps,
                clock()
            )
            SpuriousWakeStats(rolling24h = rolling, total = counters.total)
        }

        private fun PostSessionMode.toOption(): PostSessionModeOption = when (this) {
            PostSessionMode.SUMMARY -> PostSessionModeOption.SUMMARY
            PostSessionMode.EACH_USAGE -> PostSessionModeOption.EACH_USAGE
            PostSessionMode.SUPPRESS -> PostSessionModeOption.SUPPRESS
        }

        private fun PostSessionModeOption.toDomain(): PostSessionMode = when (this) {
            PostSessionModeOption.SUMMARY -> PostSessionMode.SUMMARY
            PostSessionModeOption.EACH_USAGE -> PostSessionMode.EACH_USAGE
            PostSessionModeOption.SUPPRESS -> PostSessionMode.SUPPRESS
        }

        private fun ThemeMode.toOption(): ThemeModeOption = when (this) {
            ThemeMode.LIGHT -> ThemeModeOption.LIGHT
            ThemeMode.DARK -> ThemeModeOption.DARK
            ThemeMode.AUTO -> ThemeModeOption.AUTO
        }

        private fun ThemeModeOption.toDomain(): ThemeMode = when (this) {
            ThemeModeOption.LIGHT -> ThemeMode.LIGHT
            ThemeModeOption.DARK -> ThemeMode.DARK
            ThemeModeOption.AUTO -> ThemeMode.AUTO
        }

        /**
         * Map a stored per-check result to what the trust card should show.
         *
         * With the checks off, a stored result is neither fresh nor failing —
         * nothing is running to produce one — so it reads as disabled. An
         * `alert` is the exception: the alert gate in `McpSession` still blocks
         * integration requests on the stored value, and relabelling a live
         * block as "turned off" would hide the reason requests are failing.
         */
        internal fun displayResult(stored: String, enabled: Boolean): String =
            if (!enabled && stored != "alert") SecurityCheckWorker.RESULT_DISABLED else stored

        internal fun computeOverallStatus(
            selfResult: String,
            ctResult: String
        ): TrustOverallStatus = when {
            selfResult == "alert" || ctResult == "alert" -> TrustOverallStatus.ALERT
            selfResult == "warning" || ctResult == "warning" -> TrustOverallStatus.WARNING
            selfResult == SecurityCheckWorker.RESULT_DISABLED &&
                ctResult == SecurityCheckWorker.RESULT_DISABLED -> TrustOverallStatus.DISABLED
            else -> TrustOverallStatus.VERIFIED
        }
    }
}
