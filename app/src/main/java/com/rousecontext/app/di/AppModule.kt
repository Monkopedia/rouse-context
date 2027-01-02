package com.rousecontext.app.di

import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.rousecontext.api.ExternalIntegrations
import com.rousecontext.api.IntegrationStateStore
import com.rousecontext.api.LaunchRequestNotifierApi
import com.rousecontext.api.McpIntegration
import com.rousecontext.api.NotificationSettingsProvider
import com.rousecontext.app.BuildConfig
import com.rousecontext.app.MainActivity
import com.rousecontext.app.McpUrlProvider
import com.rousecontext.app.auth.DeviceCredentialProvider
import com.rousecontext.app.cert.AndroidKeystoreDeviceKeyManager
import com.rousecontext.app.cert.BundledConscrypt
import com.rousecontext.app.cert.FileCertificateStore
import com.rousecontext.app.cert.FileCtKeyFactCache
import com.rousecontext.app.cert.FileMtlsCertSource
import com.rousecontext.app.cert.LazyWebSocketFactory
import com.rousecontext.app.delivery.BackgroundDelivery
import com.rousecontext.app.health.IntegrationHealthRepository
import com.rousecontext.app.receivers.AuthApprovalReceiver
import com.rousecontext.app.registry.ExternalProviderPackageMonitor
import com.rousecontext.app.registry.HealthConnectIntegration
import com.rousecontext.app.registry.IntegrationProviderRegistry
import com.rousecontext.app.registry.NotificationIntegration
import com.rousecontext.app.registry.OutreachIntegration
import com.rousecontext.app.registry.UsageIntegration
import com.rousecontext.app.session.CachingSniPolicy
import com.rousecontext.app.session.CertStoreTlsCertProvider
import com.rousecontext.app.session.SharedMcpSessionFactory
import com.rousecontext.app.state.AppStatePreferences
import com.rousecontext.app.state.DataStoreExternalProviderRecordStore
import com.rousecontext.app.state.DataStoreIntegrationStateStore
import com.rousecontext.app.state.DataStoreNotificationSettingsProvider
import com.rousecontext.app.state.DeviceRegistrationStatus
import com.rousecontext.app.state.IntegrationSettingsStore
import com.rousecontext.app.state.NotificationPermissionRefresher
import com.rousecontext.app.state.OAuthHostnameProvider
import com.rousecontext.app.state.PendingIntegrationSetup
import com.rousecontext.app.state.PreferencesSnapshotHolder
import com.rousecontext.app.state.SecurityAlertGate
import com.rousecontext.app.state.StoredNotificationHistoryRetention
import com.rousecontext.app.state.ThemePreference
import com.rousecontext.app.state.notificationPermissionFlow
import com.rousecontext.app.support.BatteryOptimization
import com.rousecontext.app.support.BugReportUriBuilder
import com.rousecontext.app.support.CrashReportingPreference
import com.rousecontext.app.support.batteryExemptFlow
import com.rousecontext.app.thirdparty.AndroidInstalledAppInfo
import com.rousecontext.app.thirdparty.ExternalProviderDirectory
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.thirdparty.thirdPartyNotificationBody
import com.rousecontext.app.token.RoomTokenStore
import com.rousecontext.app.token.RoomTransactionRunner
import com.rousecontext.app.token.TokenDatabase
import com.rousecontext.app.token.TokenTransactionRunner
import com.rousecontext.app.token.createUnknownClientLabeler
import com.rousecontext.app.ui.viewmodels.AddIntegrationViewModel
import com.rousecontext.app.ui.viewmodels.AuditHistoryViewModel
import com.rousecontext.app.ui.viewmodels.AuthorizationApprovalViewModel
import com.rousecontext.app.ui.viewmodels.BackgroundDeliveryViewModel
import com.rousecontext.app.ui.viewmodels.CrashReportConsentViewModel
import com.rousecontext.app.ui.viewmodels.HealthConnectSetupViewModel
import com.rousecontext.app.ui.viewmodels.IntegrationManageViewModel
import com.rousecontext.app.ui.viewmodels.IntegrationSetupViewModel
import com.rousecontext.app.ui.viewmodels.MainDashboardViewModel
import com.rousecontext.app.ui.viewmodels.NotificationPreferencesViewModel
import com.rousecontext.app.ui.viewmodels.NotificationSetupViewModel
import com.rousecontext.app.ui.viewmodels.OnboardingViewModel
import com.rousecontext.app.ui.viewmodels.OutreachSetupViewModel
import com.rousecontext.app.ui.viewmodels.SettingsViewModel
import com.rousecontext.app.ui.viewmodels.ThirdPartyEnableViewModel
import com.rousecontext.app.ui.viewmodels.UsageSetupViewModel
import com.rousecontext.bridge.McpSessionFactory
import com.rousecontext.bridge.SessionHandler
import com.rousecontext.bridge.TlsCertProvider
import com.rousecontext.integrations.external.AndroidProviderEnvironment
import com.rousecontext.integrations.external.ExternalProviderManager
import com.rousecontext.integrations.external.ProviderBlocklistCheck
import com.rousecontext.integrations.health.HealthConnectRepository
import com.rousecontext.integrations.health.RealHealthConnectRepository
import com.rousecontext.integrations.notifications.NotificationDatabase
import com.rousecontext.integrations.notifications.NotificationKeyHasher
import com.rousecontext.mcp.core.AuditListener
import com.rousecontext.mcp.core.McpSession
import com.rousecontext.mcp.core.ProviderRegistry
import com.rousecontext.mcp.core.TokenStore
import com.rousecontext.mcp.core.UnknownClientLabeler
import com.rousecontext.mcp.health.HealthRecordingAuditListener
import com.rousecontext.mcp.health.IntegrationHealthMonitor
import com.rousecontext.notifications.AndroidSecurityCheckNotifier
import com.rousecontext.notifications.AuthRequestNotifier
import com.rousecontext.notifications.FieldEncryptor
import com.rousecontext.notifications.LaunchRequestNotifier
import com.rousecontext.notifications.NotificationIdCounter
import com.rousecontext.notifications.PerToolCallNotifier
import com.rousecontext.notifications.SecurityCheckNotifier
import com.rousecontext.notifications.SessionSummaryNotifier
import com.rousecontext.notifications.audit.AuditDatabase
import com.rousecontext.notifications.audit.PerCallObserver
import com.rousecontext.notifications.audit.RoomAuditListener
import com.rousecontext.notifications.create
import com.rousecontext.tunnel.CertKeyHistory
import com.rousecontext.tunnel.CertProvisioningFlow
import com.rousecontext.tunnel.CertRenewalFlow
import com.rousecontext.tunnel.CertificateStore
import com.rousecontext.tunnel.CertspotterCtLogFetcher
import com.rousecontext.tunnel.CompositeCtLogFetcher
import com.rousecontext.tunnel.CrtShCertificateResolver
import com.rousecontext.tunnel.CsrGenerator
import com.rousecontext.tunnel.CtLogFetcher
import com.rousecontext.tunnel.CtLogMonitor
import com.rousecontext.tunnel.DeviceKeyManager
import com.rousecontext.tunnel.FileProviderBlocklistStore
import com.rousecontext.tunnel.HttpCtLogFetcher
import com.rousecontext.tunnel.OnboardingFlow
import com.rousecontext.tunnel.ProviderBlocklist
import com.rousecontext.tunnel.RelayApiClient
import com.rousecontext.tunnel.SelfCertVerifier
import com.rousecontext.tunnel.TlsAcceptor
import com.rousecontext.tunnel.TlsStack
import com.rousecontext.tunnel.TunnelClient
import com.rousecontext.tunnel.TunnelClientImpl
import com.rousecontext.tunnel.createMtlsRelayHttpClient
import com.rousecontext.work.AndroidDataSyncBudgetClock
import com.rousecontext.work.AndroidKeystoreSigner
import com.rousecontext.work.BatteryExemptionProbe
import com.rousecontext.work.CertRenewalFlowRenewer
import com.rousecontext.work.CertRenewalPreferences
import com.rousecontext.work.CertRenewalWorker
import com.rousecontext.work.CertRenewer
import com.rousecontext.work.CtLogMonitorSource
import com.rousecontext.work.DataStoreSpuriousWakeRecorder
import com.rousecontext.work.DataSyncBudget
import com.rousecontext.work.DeviceKeystoreSigner
import com.rousecontext.work.FcmTokenRegistrar
import com.rousecontext.work.IdleTimeoutManager
import com.rousecontext.work.IntegrationSecretsSynchronizer
import com.rousecontext.work.NotificationHistoryRetention
import com.rousecontext.work.RealWakeLockHandle
import com.rousecontext.work.SecurityCheckPreferences
import com.rousecontext.work.SecurityCheckScheduler
import com.rousecontext.work.SecurityCheckSource
import com.rousecontext.work.SessionActivityAuditListener
import com.rousecontext.work.SessionActivityTracker
import com.rousecontext.work.SharedPreferencesDataSyncBudgetStore
import com.rousecontext.work.SpuriousWakePreferences
import com.rousecontext.work.SpuriousWakeRecorder
import com.rousecontext.work.StoredCertVerifierSource
import com.rousecontext.work.WakelockManager
import com.rousecontext.work.gracefulTunnelShutdown
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.binds
import org.koin.dsl.module

/**
 * crt.sh issuer names that are legitimate for Rouse Context certificates.
 * Any CT log entry with an issuer outside this set triggers a security alert.
 *
 * Post-#213 the relay issues via Google Trust Services (WR/WE intermediates).
 * Let's Encrypt intermediates are retained here because any pre-#213 device
 * cert is still legitimate until its natural 90-day expiry. Update when
 * either CA rotates intermediates.
 */
internal val EXPECTED_CERT_ISSUERS: Set<String> = setOf(
    // Google Trust Services (primary, post-#213)
    "C=US, O=Google Trust Services, CN=WR1",
    "C=US, O=Google Trust Services, CN=WR2",
    "C=US, O=Google Trust Services, CN=WR3",
    "C=US, O=Google Trust Services, CN=WR4",
    "C=US, O=Google Trust Services, CN=WE1",
    "C=US, O=Google Trust Services, CN=WE2",
    "C=US, O=Google Trust Services, CN=WE3",
    "C=US, O=Google Trust Services, CN=WE4",
    // Let's Encrypt (transitional — legacy device certs valid until expiry)
    "C=US, O=Let's Encrypt, CN=R3",
    "C=US, O=Let's Encrypt, CN=R10",
    "C=US, O=Let's Encrypt, CN=R11",
    "C=US, O=Let's Encrypt, CN=R12",
    "C=US, O=Let's Encrypt, CN=R13",
    "C=US, O=Let's Encrypt, CN=R14",
    "C=US, O=Let's Encrypt, CN=E1",
    "C=US, O=Let's Encrypt, CN=E5",
    "C=US, O=Let's Encrypt, CN=E6",
    "C=US, O=Let's Encrypt, CN=E7",
    "C=US, O=Let's Encrypt, CN=E8",
    "C=US, O=Let's Encrypt, CN=E9"
)

/**
 * Debug-only overrides for the dataSync budget (#826), written by
 * `DebugDataSyncBudgetReceiver` and read once per process. Release builds
 * ignore them.
 */
internal const val DEBUG_BUDGET_LIMIT_KEY = "debug_limit_override_ms"
internal const val DEBUG_BUDGET_MARGIN_KEY = "debug_margin_override_ms"

/**
 * Root Koin module that wires all app dependencies.
 */
val appModule = module {

    // --- Databases ---
    single { TokenDatabase.create(androidContext()) }
    single { get<TokenDatabase>().tokenDao() }
    single<TokenTransactionRunner> { RoomTransactionRunner(get<TokenDatabase>()) }
    single { AuditDatabase.create(androidContext()) }
    single { get<AuditDatabase>().auditDao() }
    single { get<AuditDatabase>().mcpRequestDao() }
    single { NotificationDatabase.create(androidContext()) }
    single { get<NotificationDatabase>().notificationDao() }
    single<NotificationHistoryRetention> {
        StoredNotificationHistoryRetention(settings = get(), dao = get())
    }

    // --- Field encryption ---
    single { FieldEncryptor(androidContext()) }
    // Notification identity HMAC (#830); its own AndroidKeyStore alias.
    single { NotificationKeyHasher() }

    // --- Integration health (#844) ---
    // Last-20-call numbers per integration, in memory and on the phone only.
    single { IntegrationHealthMonitor() }
    single { IntegrationHealthRepository(monitor = get()) }

    // --- Notification permission refresher ---
    single { NotificationPermissionRefresher() }

    // --- Pending-integration carry across the Background delivery detour (#474) ---
    single { PendingIntegrationSetup() }

    // --- Bug report URI builder ---
    single { BugReportUriBuilder(androidContext()) }

    // --- Crash reporting (CrashReporter) ---
    // Bound per-flavor in `distributionModule` (Firebase Crashlytics for
    // `google`, ACRA for `foss`). Issue #233 / #461 / #464.

    // --- Certificate store ---
    single {
        FileCertificateStore(androidContext())
    } binds arrayOf(CertificateStore::class, CertKeyHistory::class)

    // --- Device identity key (Android Keystore, StrongBox/TEE) ---
    single<DeviceKeyManager> { AndroidKeystoreDeviceKeyManager(crashReporter = get()) }

    // --- URL provider ---
    single { McpUrlProvider(get(), BuildConfig.BASE_DOMAIN) }

    // --- Device registration status ---
    // Issue #419 finding #3: use the suspend-factory so awaitReady completes
    // only after the cert store has been consulted. Pre-#419 the status was
    // constructed with initiallyRegistered=false and the cert-store check ran
    // in a background launch{} — leaving complete.value=false during the
    // cold-start window even on already-registered devices.
    single {
        val certStore: CertificateStore = get()
        val appScope: CoroutineScope = get(named("appScope"))
        DeviceRegistrationStatus.create(scope = appScope, crashReporter = get()) {
            certStore.getSubdomain() != null
        }
    }

    // --- Auth / FCM abstractions ---
    // FcmTokenProvider and DeviceCredentialProvider are bound per-flavor in
    // `distributionModule` (Firebase for `google`, keypair for `foss`). The
    // `google` flavor additionally binds AnonymousAuthClient / DeviceAuthTokenProvider
    // which its DeviceCredentialProvider wraps. Issues #461 / #462.

    // --- TLS (#865) ---
    // The bundled Conscrypt every Rouse-owned SSLContext comes from: the relay
    // WebSocket and REST (leg A) and the end-to-end session server (leg B).
    // Fails closed: if the native library does not load, nothing connects or
    // accepts, and the dashboard says so.
    single<TlsStack> { BundledConscrypt.newStack() }

    // --- Onboarding ---
    single { CsrGenerator() }
    single {
        // Issue #237: construct the RelayApiClient with an HTTP client that
        // presents the device's mTLS client certificate on handshakes once
        // it has been provisioned. The default createDefaultClient() carried
        // no KeyManager, so every `/rotate-secret` call after onboarding
        // returned 401 "Valid client certificate required". The
        // FileMtlsCertSource reads the PEM files on every call, so the same
        // long-lived HttpClient transparently moves from "no cert" (during
        // `/register`, `/register/certs`) to "present cert" (`/rotate-secret`,
        // `/renew`) without a rebuild.
        val httpScheme = if (BuildConfig.RELAY_SCHEME == "wss") "https" else "http"
        val certSource = FileMtlsCertSource(androidContext(), get<DeviceKeyManager>())
        val httpClient = createMtlsRelayHttpClient(certSource, tlsStack = get())
        RelayApiClient(
            baseUrl = "$httpScheme://${BuildConfig.RELAY_HOST}",
            httpClient = httpClient,
            subdomainPrefix = if (BuildConfig.DEBUG) "test" else null
        )
    }
    single {
        CertProvisioningFlow(
            csrGenerator = get(),
            relayApiClient = get(),
            certificateStore = get(),
            deviceKeyManager = get(),
            defaultBaseDomain = BuildConfig.BASE_DOMAIN
        )
    }
    single {
        // Issue #389: OnboardingFlow chains cert provisioning so a fresh
        // install lands with all three PEMs on disk rather than a
        // half-configured state (subdomain present, certs missing).
        OnboardingFlow(
            relayApiClient = get<RelayApiClient>(),
            certificateStore = get<CertificateStore>(),
            integrationIds = get<List<McpIntegration>>().map { it.id },
            certProvisioningFlow = get<CertProvisioningFlow>()
        )
    }

    // --- Cert renewal (periodic worker) ---
    single<String>(named(CertRenewalWorker.KOIN_BASE_DOMAIN_NAME)) { BuildConfig.BASE_DOMAIN }
    single {
        CertRenewalFlow(
            csrGenerator = get(),
            relayApiClient = get(),
            certificateStore = get(),
            deviceKeyManager = get()
        )
    }
    single<CertRenewer> { CertRenewalFlowRenewer(get()) }

    // --- Third-party provider blocklist (#852) ---
    // Refreshed from CertRenewalWorker's daily run; #850 calls isBlocked()
    // before binding a provider.
    single {
        ProviderBlocklist(
            fetcher = get<RelayApiClient>(),
            store = FileProviderBlocklistStore(
                File(androidContext().filesDir, "provider_blocklist.json")
            )
        )
    }
    single<DeviceKeystoreSigner> { AndroidKeystoreSigner() }
    // RenewalAuthProvider is bound per-flavor in `distributionModule`
    // (FirebaseRenewalAuthProvider for `google`, a stub for `foss`). Issue #461.

    // --- Token store ---
    singleOf(::RoomTokenStore) bind TokenStore::class

    // --- Unknown-client labeler (monotonic `Unknown (#N)`, see issue #345) ---
    single<UnknownClientLabeler> { createUnknownClientLabeler(androidContext()) }

    // --- Integration state ---
    single<IntegrationStateStore> { DataStoreIntegrationStateStore(androidContext()) }

    // --- Integration settings (per-integration preferences) ---
    single { IntegrationSettingsStore(androidContext()) }

    // --- App-level preferences (first-launch marker, security-check schedule) ---
    single { AppStatePreferences(androidContext()) }

    // --- Crash-reporting consent (#546) ---
    // Owns the "may reports leave the device" decision for both the startup
    // re-affirmation and the two consent surfaces, so they cannot disagree.
    single {
        CrashReportingPreference(
            preferences = get(),
            crashReporter = get(),
            requiresOptIn = get(named("crashReportingRequiresOptIn")),
            exitHistory = getOrNull()
        )
    }

    // --- Worker-owned preferences (DataStore-backed, replaces legacy SharedPrefs) ---
    single { SecurityCheckPreferences(androidContext()) }
    single { CertRenewalPreferences(androidContext()) }
    single { SpuriousWakePreferences(androidContext()) }

    // --- Theme preference ---
    single { ThemePreference(androidContext()) }

    // --- Notification settings ---
    single<NotificationSettingsProvider> { DataStoreNotificationSettingsProvider(androidContext()) }

    // --- Health Connect repository ---
    single<HealthConnectRepository> { RealHealthConnectRepository(androidContext()) }

    // --- Launch-request notifier (Android 14+ background-activity fallback) ---
    single<LaunchRequestNotifierApi> { LaunchRequestNotifier(androidContext()) }

    // --- Integrations ---
    single<McpIntegration>(named("health")) { HealthConnectIntegration(androidContext()) }
    single<McpIntegration>(named("outreach")) {
        OutreachIntegration(
            context = androidContext(),
            settingsStore = get(),
            launchNotifier = get(),
            appScope = get(named("appScope")),
            crashReporter = get()
        )
    }
    single<McpIntegration>(named("notifications")) {
        NotificationIntegration(
            context = androidContext(),
            dao = get(),
            settingsStore = get(),
            appScope = get(named("appScope")),
            fieldEncryptor = get(),
            crashReporter = get()
        )
    }
    single<McpIntegration>(named("usage")) { UsageIntegration(androidContext()) }

    single<List<McpIntegration>> {
        buildList {
            add(get(named("notifications")))
            add(get(named("outreach")))
            add(get(named("usage")))
            add(get(named("health")))
            getKoin().getOrNull<McpIntegration>(named("test"))?.let { add(it) }
        }
    }

    // --- Provider registry ---
    single<ProviderRegistry>(createdAtStart = true) {
        IntegrationProviderRegistry(
            integrations = get(),
            stateStore = get(),
            appScope = get(named("appScope")),
            external = get(),
            crashReporter = get()
        )
    }

    // --- Third-party MCP providers (#850) ---
    // Enabled providers become integrations `ext-<hash>` with their own relay
    // secret, sessions and audit stream. Enable and every bind check the
    // relay-served blocklist (#852/#854).
    single<ProviderBlocklistCheck> {
        val blocklist: ProviderBlocklist = get()
        ProviderBlocklistCheck { blocklist.isBlocked(it) }
    }
    single(createdAtStart = true) {
        val tokenStore: TokenStore = get()
        val healthMonitor: IntegrationHealthMonitor = get()
        val appScope: CoroutineScope = get(named("appScope"))
        // Off the main thread: package-manager reads, token revocation (Room)
        // and the provider connections' timers. Still a child of appScope.
        val providerScope = CoroutineScope(appScope.coroutineContext + Dispatchers.IO)
        ExternalProviderManager(
            store = DataStoreExternalProviderRecordStore(androidContext()),
            environment = AndroidProviderEnvironment(androidContext(), providerScope),
            scope = providerScope,
            clientVersion = BuildConfig.VERSION_NAME,
            blocklist = get(),
            onRemoved = { integrationId ->
                // The app is gone: its URL dies with the relay secret, and no
                // client keeps a token for an integration that no longer exists.
                tokenStore.listTokens(integrationId).forEach {
                    tokenStore.revokeByClientId(integrationId, it.clientId)
                }
                healthMonitor.forget(integrationId)
            },
            onBinderDeath = { integrationId ->
                healthMonitor.recordBinderDeath(integrationId, System.currentTimeMillis())
            },
            log = { Log.i("ExternalProviders", it) }
        ).also { it.start() }
    } bind ExternalIntegrations::class
    // The UI's view of providers (#851): identity, condition, enable/disable.
    single { AndroidInstalledAppInfo(androidContext().packageManager) }
    single<ThirdPartyDirectory> {
        val blocklist: ProviderBlocklist = get()
        ExternalProviderDirectory(
            manager = get(),
            appInfo = get<AndroidInstalledAppInfo>(),
            blockReason = { blocklist.blockReason(it) }
        )
    }
    single(createdAtStart = true) {
        val appScope: CoroutineScope = get(named("appScope"))
        val appInfo: AndroidInstalledAppInfo = get()
        ExternalProviderPackageMonitor(
            context = androidContext(),
            manager = get(),
            onPackageChanged = appInfo::invalidate,
            scope = CoroutineScope(appScope.coroutineContext + Dispatchers.IO)
        ).also { it.start() }
    }

    // --- Integration-secrets synchronizer (issue #285) ---
    // Listens to IntegrationStateStore enable/disable flips and auto-pushes
    // the updated set to the relay. Without this, disabling an integration
    // from Settings would flip a local DataStore flag but leave the relay's
    // valid-secrets cache unchanged — leaked AI-client URLs would stay live.
    // Must be `createdAtStart` so the observer is running before any UI
    // touches the state store.
    single(createdAtStart = true) {
        IntegrationSecretsSynchronizer(
            integrations = get(),
            stateStore = get(),
            relayApiClient = get(),
            certStore = get(),
            appScope = get(named("appScope")),
            crashReporter = get(),
            external = get()
        ).also { it.start() }
    }

    // --- Preferences snapshot holder (live reactive view of all prefs) ---
    single {
        PreferencesSnapshotHolder(
            integrationStateStore = get(),
            integrationSettingsStore = get(),
            notificationSettingsProvider = get(),
            integrations = get(),
            appScope = get(named("appScope"))
        )
    }

    // --- Per-tool-call notification id counter (persisted — see issue #331) ---
    single { NotificationIdCounter.create(androidContext()) }

    // --- Per-tool-call notifier (EACH_USAGE mode) ---
    single {
        val integrations: List<McpIntegration> = get()
        PerToolCallNotifier(
            context = androidContext(),
            settingsProvider = get(),
            integrationDisplayNames = integrations.associate { it.id to it.displayName },
            activityClass = MainActivity::class.java,
            idCounter = get(),
            thirdPartyBody = thirdPartyNotificationBody(androidContext(), get())
        )
    } bind PerCallObserver::class

    // Per-cycle substantiveness signal shared between the session layer (which
    // flags it on each tools/call) and the IdleTimeoutManager (which reads it to
    // pick the long idle vs short quick-disconnect timeout). See issue: adaptive
    // idle timeout for the Android 15 dataSync budget.
    single { SessionActivityTracker() }

    // Read at every tunnel-service start (#921): a battery-exempt app runs quick
    // wakes as shortService, since only the exemption guarantees the later
    // upgrade to dataSync is allowed from the background.
    single<BatteryExemptionProbe> {
        val context = androidContext()
        BatteryExemptionProbe { BatteryOptimization.isExempt(context) }
    }

    // --- Audit listener ---
    // Wrap the Room-backed listener so each tools/call also promotes the current
    // wake cycle to "substantive" for the adaptive idle timeout.
    // Outermost: every tools/call also feeds the integration-health numbers (#844).
    single<AuditListener> {
        HealthRecordingAuditListener(
            delegate = SessionActivityAuditListener(
                delegate = RoomAuditListener(
                    dao = get(),
                    fieldEncryptor = get(),
                    perCallObserver = get(),
                    mcpRequestDao = get()
                ),
                tracker = get()
            ),
            monitor = get()
        )
    }

    // --- Auth request notifier ---
    single {
        AuthRequestNotifier(
            context = androidContext(),
            receiverClass = AuthApprovalReceiver::class.java,
            approveAction = AuthApprovalReceiver.ACTION_APPROVE,
            denyAction = AuthApprovalReceiver.ACTION_DENY,
            activityClass = MainActivity::class.java,
            extraDisplayCode = AuthApprovalReceiver.EXTRA_DISPLAY_CODE,
            extraNotificationId = AuthApprovalReceiver.EXTRA_NOTIFICATION_ID
        )
    }

    // --- Session summary poster ---
    single {
        SessionSummaryNotifier(
            context = androidContext(),
            auditDao = get(),
            settingsProvider = get(),
            activityClass = MainActivity::class.java
        )
    }

    // --- Security checks (SecurityCheckWorker dependencies) ---
    // crt.sh (primary) flaps with 502/503 for minutes at a time, outlasting
    // HttpCtLogFetcher's retry window. Certspotter is queried as a fallback so a
    // crt.sh outage becomes a silent successful check instead of a false
    // "Could not reach CT log service" warning. See CompositeCtLogFetcher.
    // Certspotter is also the primary source of certificate keys and SCT log times
    // for the CT key check (#754), so crt.sh entries rarely need a per-cert download.
    single { CertspotterCtLogFetcher() }
    single<CtLogFetcher> {
        CompositeCtLogFetcher(
            primary = HttpCtLogFetcher(),
            fallback = get<CertspotterCtLogFetcher>()
        )
    }
    single {
        CtLogMonitor(
            certificateStore = get(),
            ctLogFetcher = get(),
            expectedIssuers = EXPECTED_CERT_ISSUERS,
            baseDomain = BuildConfig.BASE_DOMAIN,
            keyHistory = get(),
            certResolver = CrtShCertificateResolver(),
            keyFactSource = get<CertspotterCtLogFetcher>(),
            keyFactCache = FileCtKeyFactCache(androidContext())
        )
    }
    single { SelfCertVerifier(certificateStore = get()) }
    single<SecurityCheckSource>(named("selfCert")) {
        StoredCertVerifierSource(certificateStore = get(), verifier = get())
    }
    single<SecurityCheckSource>(named("ctLog")) {
        CtLogMonitorSource(monitor = get())
    }
    single<SecurityCheckNotifier> { AndroidSecurityCheckNotifier(androidContext()) }

    // --- OAuth hostname provider ---
    // Resolves the public OAuth metadata hostname lazily at first use, avoiding
    // blocking DataStore reads at Koin graph construction time. In practice the
    // resolved hostname is only used as a fallback when the inbound request has
    // no Host header; real traffic overrides via the Host header.
    single {
        OAuthHostnameProvider(
            certStore = get(),
            baseDomain = BuildConfig.BASE_DOMAIN,
            integrations = get()
        )
    }

    // --- MCP session ---
    // TODO: With per-integration hostnames, each integration needs its own McpSession.
    // For now, create a single session for the first enabled integration.
    single {
        val notifier: AuthRequestNotifier = get()
        val integrations: List<McpIntegration> = get()
        val hostnameProvider: OAuthHostnameProvider = get()
        // Default to first integration id
        val defaultIntegration = integrations.firstOrNull()?.id ?: "health"
        val appScope: CoroutineScope = get(named("appScope"))
        // Start with a placeholder hostname; OAuthHostnameProvider resolves the
        // real one asynchronously and we never read it outside suspend contexts.
        val initialHostname = "localhost"
        // Kick off async resolution so logs/metrics can see the hostname if needed;
        // the fallback "localhost" is only used for responses lacking a Host header.
        appScope.launch {
            hostnameProvider.resolve()
        }
        McpSession(
            registry = get(),
            tokenStore = get(),
            auditListener = get(),
            hostname = initialHostname,
            integration = defaultIntegration,
            // The version every MCP client is told in the `initialize`
            // handshake. See #603.
            serverVersion = BuildConfig.VERSION_NAME,
            // Route by the TLS SNI the client connected with and check its
            // secret label against the stored one, never by the client-chosen
            // Host header. See #812.
            // Caches the parsed secrets file, re-reading it when the store's
            // secrets change (#895).
            sniPolicy = CachingSniPolicy(get<CertificateStore>()),
            unknownClientLabeler = get(),
            securityAlertCheck = run {
                // Issue #419 finding #1: wrap the combined alert flow in a
                // SecurityAlertGate that only reports its value after the
                // underlying DataStore flows have emitted their first values.
                // The previous `stateIn(initialValue = false)` capture returned
                // `false` during the cold-start window between process spawn
                // and first emission, bypassing the alert gate.
                val securityPrefs = get<SecurityCheckPreferences>()
                val alertFlow = combine(
                    securityPrefs.observeSelfCertResult(),
                    securityPrefs.observeCtLogResult()
                ) { self, ct -> self == "alert" || ct == "alert" }
                val gate = SecurityAlertGate(source = alertFlow, scope = appScope)
                val capture: suspend () -> Boolean = { gate.isAlerting() }
                capture
            },
            log = { level, msg ->
                when (level) {
                    com.rousecontext.mcp.core.LogLevel.DEBUG -> Log.d("McpRouting", msg)
                    com.rousecontext.mcp.core.LogLevel.INFO -> Log.i("McpRouting", msg)
                    com.rousecontext.mcp.core.LogLevel.WARN -> Log.w("McpRouting", msg)
                    com.rousecontext.mcp.core.LogLevel.ERROR -> Log.e("McpRouting", msg)
                }
            }
        ).also { session ->
            session.start(port = 0)
            session.authorizationCodeManager.onNewRequest = { displayCode, integration ->
                notifier.postIn(appScope, displayCode, integration)
            }
            // #606: the RFC 8628 device flow had no notification hook at all, so a
            // headless client's request never reached the user. `integration` here
            // is the one the request resolved to (TLS-SNI derived since #812, see
            // McpRouting.resolveIntegration) -- NOT `defaultIntegration` above,
            // which would mislabel approvals for any non-first integration.
            session.deviceCodeManager.onNewRequest = { userCode, integration ->
                notifier.postIn(appScope, userCode, integration)
            }
        }
    }

    // --- Session handler (TLS accept + bridge to MCP) ---
    // Uses the consolidated :core:bridge implementation; adapters below wire
    // the existing CertificateStore and McpSession singletons to the
    // TlsCertProvider / McpSessionFactory abstractions consumed by SessionHandler.
    single<TlsCertProvider> {
        CertStoreTlsCertProvider(
            certStore = get<CertificateStore>(),
            deviceKeyManager = get<DeviceKeyManager>(),
            tlsStack = get()
        )
    }
    single<McpSessionFactory> {
        SharedMcpSessionFactory(session = get<McpSession>())
    }
    single<SessionHandler> {
        SessionHandler(
            certProvider = get(),
            mcpSessionFactory = get(),
            // The server engine is a bundled-Conscrypt one (#865), whose ALPN
            // setter works on every API level; the default SSLParameters path
            // does not exist below Android 29 (#864).
            tlsAccept = { sslContext, stream ->
                TlsAcceptor(sslContext, bundledAlpn = BundledConscrypt::advertiseAlpn)
                    .accept(stream)
            }
        )
    }

    // --- FCM token registration ---
    single { FcmTokenRegistrar(tunnelClient = get()) }

    // --- Tunnel & work ---
    single<String>(named("relayUrl")) {
        "${BuildConfig.RELAY_SCHEME}://${BuildConfig.RELAY_HOST}:${BuildConfig.RELAY_PORT}/ws"
    }

    single { LazyWebSocketFactory(androidContext(), get<DeviceKeyManager>(), get()) }

    single<TunnelClient> {
        TunnelClientImpl(
            scope = get(named("appScope")),
            webSocketFactory = get<LazyWebSocketFactory>(),
            log = { level, msg ->
                when (level) {
                    com.rousecontext.tunnel.LogLevel.DEBUG -> Log.d("TunnelClient", msg)
                    com.rousecontext.tunnel.LogLevel.INFO -> Log.i("TunnelClient", msg)
                    com.rousecontext.tunnel.LogLevel.WARN -> Log.w("TunnelClient", msg)
                    com.rousecontext.tunnel.LogLevel.ERROR -> Log.e("TunnelClient", msg)
                }
            },
            stateMachineLog = { level, msg ->
                when (level) {
                    com.rousecontext.tunnel.LogLevel.DEBUG -> Log.d("ConnectionStateMachine", msg)
                    com.rousecontext.tunnel.LogLevel.INFO -> Log.i("ConnectionStateMachine", msg)
                    com.rousecontext.tunnel.LogLevel.WARN -> Log.w("ConnectionStateMachine", msg)
                    com.rousecontext.tunnel.LogLevel.ERROR -> Log.e("ConnectionStateMachine", msg)
                }
            },
            muxDemuxLog = { level, msg ->
                when (level) {
                    com.rousecontext.tunnel.LogLevel.DEBUG -> Log.d("MuxDemux", msg)
                    com.rousecontext.tunnel.LogLevel.INFO -> Log.i("MuxDemux", msg)
                    com.rousecontext.tunnel.LogLevel.WARN -> Log.w("MuxDemux", msg)
                    com.rousecontext.tunnel.LogLevel.ERROR -> Log.e("MuxDemux", msg)
                }
            }
        )
    }

    single {
        val pm = androidContext().getSystemService(PowerManager::class.java)
        val wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "rousecontext:tunnel"
        )
        WakelockManager(RealWakeLockHandle(wakeLock))
    }

    // Rouse's own accounting of Android's dataSync FGS limit (#826): the tunnel
    // service stops a few minutes before the platform's limit, and wakes are
    // refused once it is spent. Debug builds accept a shorter limit/margin
    // (DebugDataSyncBudgetReceiver) so the path can be exercised on a device.
    single {
        val prefs = androidContext().getSharedPreferences(
            DataSyncBudget.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val debug = BuildConfig.DEBUG
        DataSyncBudget(
            store = SharedPreferencesDataSyncBudgetStore(prefs),
            clock = AndroidDataSyncBudgetClock(androidContext()),
            limitMs = if (debug) {
                prefs.getLong(DEBUG_BUDGET_LIMIT_KEY, DataSyncBudget.DEFAULT_LIMIT_MS)
            } else {
                DataSyncBudget.DEFAULT_LIMIT_MS
            },
            marginMs = if (debug) {
                prefs.getLong(DEBUG_BUDGET_MARGIN_KEY, DataSyncBudget.DEFAULT_MARGIN_MS)
            } else {
                DataSyncBudget.DEFAULT_MARGIN_MS
            }
        )
    }

    single<SpuriousWakeRecorder> {
        DataStoreSpuriousWakeRecorder(prefs = get())
    }

    single {
        val tunnelClient: TunnelClient = get()
        val mcpSession: McpSession = get()
        val recorder: SpuriousWakeRecorder = get()
        val appStatePreferences: AppStatePreferences = get()
        IdleTimeoutManager(
            // Read the user's idle-timeout setting fresh each wake cycle.
            // Disabled => null => the timer never arms (the service then runs
            // until the FGS dataSync budget or an FCM idle-stop intervenes).
            // A substantive cycle (issued a tools/call) earns the long "Idle
            // timeout"; a discovery-only or spurious wake gets the short "Quick
            // disconnect" timeout so it does not hold the foreground service up
            // and burn the Android 15 dataSync budget (6h/24h).
            timeoutProvider = { substantive ->
                when {
                    appStatePreferences.idleTimeoutDisabled() -> null
                    substantive -> appStatePreferences.idleTimeoutMinutes() * 60_000L
                    else -> appStatePreferences.quickDisconnectSeconds() * 1_000L
                }
            },
            onTimeout = {
                gracefulTunnelShutdown(mcpSession, tunnelClient)
            },
            recorder = recorder,
            activityTracker = get(),
            // OAuth in progress (#774): a device-code client polls /token while
            // the owner approves on the phone. Neither poll completes an MCP
            // request, so hold the tunnel while an approval is pending (capped
            // per wake cycle, since creating one needs no token) and count only
            // the owner's approve/deny as activity, so the code exchange that
            // follows finds the tunnel up.
            authorizationPending = {
                mcpSession.deviceCodeManager.pendingCodes().isNotEmpty() ||
                    mcpSession.authorizationCodeManager.pendingRequests().isNotEmpty()
            },
            ownerDecisions = merge(
                mcpSession.deviceCodeManager.ownerDecisions,
                mcpSession.authorizationCodeManager.ownerDecisions
            )
        )
    }

    // --- ViewModels ---
    viewModel {
        val refresher: NotificationPermissionRefresher = get()
        MainDashboardViewModel(
            integrations = get(),
            stateStore = get(),
            tokenStore = get(),
            auditDao = get(),
            urlProvider = get(),
            tunnelClient = get(),
            fieldEncryptor = get(),
            certRenewalBanner = com.rousecontext.app.cert.certRenewalBannerFlow(get()),
            notificationsEnabled = notificationPermissionFlow(
                context = androidContext(),
                triggers = refresher.ticks
            ),
            spuriousWakesFlow = SettingsViewModel.spuriousWakeStatsFlow(get()),
            deliveryActivation = get<BackgroundDelivery>().activation,
            batteryOptimizationExempt = batteryExemptFlow(
                context = androidContext(),
                triggers = refresher.ticks
            ),
            deliveryWakeSupported = get<BackgroundDelivery>().isSupported,
            thirdParty = get(),
            secureTlsAvailable = get<TlsStack>().let { stack ->
                // The first read loads Conscrypt's native library; keep it off main.
                flow { emit(stack.isAvailable) }.flowOn(Dispatchers.IO)
            },
            integrationHealth = get<IntegrationHealthRepository>().states
        )
    }
    viewModel { AddIntegrationViewModel(get(), get(), get(), thirdParty = get()) }
    viewModel {
        IntegrationManageViewModel(
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            thirdParty = get(),
            integrationHealth = get<IntegrationHealthRepository>().states
        )
    }
    viewModel { AuditHistoryViewModel(get(), get(), get(), get(), thirdParty = get()) }
    viewModel { ThirdPartyEnableViewModel(directory = get()) }
    viewModel {
        SettingsViewModel(
            notificationSettingsProvider = get(),
            themePreference = get(),
            relayApiClient = get(),
            certStore = get(),
            integrations = get(),
            securityCheckPreferences = get(),
            appStatePreferences = get(),
            batteryExemptProvider = { BatteryOptimization.isExempt(androidContext()) },
            spuriousWakesFlow = SettingsViewModel.spuriousWakeStatsFlow(get()),
            backgroundDelivery = get(),
            canIgnoreDailyLimit = get(named("canIgnoreDailyLimit")),
            crashReportingPreference = get(),
            integrationStateStore = get(),
            externalIntegrations = get(),
            applySecurityCheckSchedule = { interval ->
                val hours = interval.hours
                if (hours == null) {
                    SecurityCheckScheduler.cancelPeriodic(androidContext())
                } else {
                    SecurityCheckScheduler.enqueuePeriodic(
                        androidContext(),
                        intervalHours = hours,
                        flexHours = SecurityCheckScheduler.flexFor(hours)
                    )
                }
            }
        )
    }
    viewModel { CrashReportConsentViewModel(crashReportingPreference = get()) }
    viewModel {
        AuthorizationApprovalViewModel(
            get<McpSession>().authorizationCodeManager,
            get<McpSession>().deviceCodeManager,
            androidContext().getSystemService(NotificationManager::class.java),
            thirdParty = get()
        )
    }
    viewModel { HealthConnectSetupViewModel(get(), get()) }
    viewModel { NotificationSetupViewModel(androidContext(), get(), get()) }
    viewModel { OutreachSetupViewModel(androidContext(), get(), get()) }
    viewModel { UsageSetupViewModel(androidContext(), get()) }
    viewModel {
        IntegrationSetupViewModel(
            stateStore = get(),
            certProvisioningFlow = get(),
            lazyWebSocketFactory = get(),
            registrationStatus = get(),
            relayApiClient = get(),
            certStore = get(),
            integrationIds = get<List<McpIntegration>>().map { it.id },
            credentialProvider = { get<DeviceCredentialProvider>().forProvisioning() },
            crashReporter = get(),
            externalIntegrations = get()
        )
    }
    viewModel {
        OnboardingViewModel(get(), get(), get(), get(), get(), get(), get(named("appScope")))
    }
    viewModel { NotificationPreferencesViewModel(get()) }
    viewModel { BackgroundDeliveryViewModel(get()) }
}
