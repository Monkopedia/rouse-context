package com.rousecontext.app.ui.screenshots

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.rousecontext.app.health.HealthWarning
import com.rousecontext.app.health.IntegrationHealthState
import com.rousecontext.app.thirdparty.InstallSource
import com.rousecontext.app.thirdparty.ThirdPartyApp
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.thirdparty.ThirdPartyProvider
import com.rousecontext.app.ui.screens.AuditHistoryEntry
import com.rousecontext.app.ui.screens.AuditHistoryGroup
import com.rousecontext.app.ui.screens.AuditHistoryScreen
import com.rousecontext.app.ui.screens.AuditHistoryState
import com.rousecontext.app.ui.screens.AuthorizedClient
import com.rousecontext.app.ui.screens.ConnectionStatus
import com.rousecontext.app.ui.screens.DashboardState
import com.rousecontext.app.ui.screens.HealthDebugRow
import com.rousecontext.app.ui.screens.IntegrationHealthDebugBody
import com.rousecontext.app.ui.screens.IntegrationItem
import com.rousecontext.app.ui.screens.IntegrationManageScreen
import com.rousecontext.app.ui.screens.IntegrationManageState
import com.rousecontext.app.ui.screens.IntegrationStatus
import com.rousecontext.app.ui.screens.MainDashboardScreen
import com.rousecontext.app.ui.theme.RouseContextTheme
import com.rousecontext.mcp.core.CapHit
import com.rousecontext.mcp.health.CallSample
import com.rousecontext.mcp.health.HealthStats
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Integration health (#844), light and dark, into the `app/screenshots/`
 * gallery. The approved reference is the #845 mockups (06a, 06b, 06c, 05a;
 * approved 2026-11-30). "Recipe Box" is a fictional app.
 *
 * ```
 * JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew :app:recordRoborazziDebug \
 *   --tests "com.rousecontext.app.ui.screenshots.IntegrationHealthScreenshotTest"
 * ```
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [33],
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class IntegrationHealthScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun capture(name: String, dark: Boolean, content: @Composable () -> Unit) {
        composeRule.setContent { RouseContextTheme(darkTheme = dark) { content() } }
        val suffix = if (dark) "dark" else "light"
        composeRule.onRoot().captureRoboImage("screenshots/${name}_$suffix.png")
    }

    // 110. Home: Misbehaving badge on a built-in (Health) and a third-party (#845 06a).
    @Test
    fun homeLight() = capture("110_health_home_misbehaving", false) {
        MainDashboardScreen(state = home())
    }

    @Test
    fun homeDark() = capture("110_health_home_misbehaving", true) {
        MainDashboardScreen(state = home())
    }

    // 111. Manage, third-party: slow, with last errors and crash count (#845 06b).
    @Test
    @Config(qualifiers = "w400dp-h1300dp-xxhdpi")
    fun manageSlowLight() = capture("111_health_manage_third_party_slow", false) {
        IntegrationManageScreen(state = recipeBoxSlow())
    }

    @Test
    @Config(qualifiers = "w400dp-h1300dp-xxhdpi")
    fun manageSlowDark() = capture("111_health_manage_third_party_slow", true) {
        IntegrationManageScreen(state = recipeBoxSlow())
    }

    // 112. Manage, built-in Health: over the response-size budget (#845 06c).
    @Test
    @Config(qualifiers = "w400dp-h1100dp-xxhdpi")
    fun manageLargeLight() = capture("112_health_manage_builtin_large", false) {
        IntegrationManageScreen(state = healthLarge())
    }

    @Test
    @Config(qualifiers = "w400dp-h1100dp-xxhdpi")
    fun manageLargeDark() = capture("112_health_manage_builtin_large", true) {
        IntegrationManageScreen(state = healthLarge())
    }

    // 113. Manage, Notifications: can't save history (#847/#840 follow-up).
    @Test
    fun manageCantSaveLight() = capture("113_health_manage_notifications_cant_save", false) {
        IntegrationManageScreen(state = notificationsCantSave())
    }

    @Test
    fun manageCantSaveDark() = capture("113_health_manage_notifications_cant_save", true) {
        IntegrationManageScreen(state = notificationsCantSave())
    }

    // 114. Audit history: a call cut off by the hard timeout (#845 05a).
    @Test
    fun auditCutOffLight() = capture("114_health_audit_cut_off", false) {
        AuditHistoryScreen(state = auditHistory())
    }

    @Test
    fun auditCutOffDark() = capture("114_health_audit_cut_off", true) {
        AuditHistoryScreen(state = auditHistory())
    }

    // 115. Debug builds: every integration's numbers.
    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun debugLight() = capture("115_health_debug_numbers", false) {
        Surface { IntegrationHealthDebugBody(rows = debugRows()) }
    }

    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun debugDark() = capture("115_health_debug_numbers", true) {
        Surface { IntegrationHealthDebugBody(rows = debugRows()) }
    }

    // =========================================================================
    // Sample data
    // =========================================================================

    private companion object {
        const val RECIPE_ID = "ext-0123456789ab"
        const val MB = 1024 * 1024

        // Fixed instants (rendered in UTC, see the pin in the root build file).
        const val T0 = 1_796_034_724_118L
        const val HOUR = 3_600_000L
        const val MINUTE = 60_000L

        /** "Now" for the Manage goldens: 10:42 AM, so the errors read as today and yesterday. */
        const val NOW = T0 + 10 * MINUTE

        val recipeBox = ThirdPartyApp("Recipe Box", "com.example.recipebox", InstallSource.F_DROID)

        fun sample(
            durationMs: Long,
            responseBytes: Int,
            tool: String = "search_recipes",
            at: Long = T0,
            isError: Boolean = false,
            capHit: CapHit? = null,
            error: String? = null
        ) = CallSample(
            timestampMs = at,
            toolName = tool,
            durationMs = durationMs,
            requestBytes = 120,
            responseBytes = responseBytes,
            isError = isError,
            capHit = capHit,
            errorMessage = error
        )

        /** 20 calls: p95 7.8 s, 2 errors (one a 30 s cut-off), ~210 KB average. */
        fun slowStats(): HealthStats {
            val ok = List(16) { sample(900L + it * 40, 140 * 1024) } +
                sample(1_500, 1_900 * 1024)
            val slow = listOf(sample(7_800, 180 * 1024))
            val errors = listOf(
                sample(
                    220,
                    200,
                    tool = "get_recipe",
                    // Yesterday 8:02 PM.
                    at = T0 - 14 * HOUR - 30 * MINUTE,
                    isError = true,
                    error = "Recipe not found: 4411"
                ),
                sample(
                    30_000,
                    180,
                    // Today 10:41 AM.
                    at = T0 + 9 * MINUTE,
                    isError = true,
                    capHit = CapHit.TIMEOUT,
                    error = "Recipe Box didn't respond within 30 seconds"
                )
            )
            return HealthStats.of(ok + errors + slow, binderDeaths = 0)
        }

        /** 20 calls: p95 640 ms, 1.6 MB average, 3.1 MB largest, no errors. */
        fun largeStats(): HealthStats = HealthStats.of(
            List(19) { sample(300L + it * 20, (1.55 * MB).toInt(), tool = "get_heart_rate") } +
                sample(380, (3.1 * MB).toInt(), tool = "get_heart_rate")
        )
    }

    private fun home() = DashboardState(
        connectionStatus = ConnectionStatus.CONNECTED,
        activeSessionCount = 1,
        integrations = listOf(
            IntegrationItem(
                "health",
                "Health Connect",
                IntegrationStatus.ACTIVE,
                "",
                health = IntegrationHealthState(listOf(HealthWarning.LARGE_RESPONSES), largeStats())
            ),
            IntegrationItem("notifications", "Notifications", IntegrationStatus.ACTIVE, ""),
            IntegrationItem(
                RECIPE_ID,
                recipeBox.name,
                IntegrationStatus.ACTIVE,
                "",
                thirdParty = recipeBox,
                condition = ThirdPartyCondition.Ready,
                health = IntegrationHealthState(listOf(HealthWarning.SLOW), slowStats())
            )
        ),
        recentActivity = listOf(
            AuditHistoryEntry(
                time = "10:32 AM",
                toolName = "search_recipes",
                durationMs = 1400,
                arguments = "{query: \"lentils\"}",
                clientLabel = "Claude",
                thirdPartyApp = ThirdPartyLabel.Named("Recipe Box")
            ),
            AuditHistoryEntry(
                time = "10:31 AM",
                toolName = "get_steps",
                durationMs = 142,
                arguments = "{days: 7}",
                clientLabel = "Claude"
            )
        ),
        hasMoreIntegrationsToAdd = true
    )

    private val clients = listOf(
        AuthorizedClient("Claude Desktop", "Apr 2", "2 hours ago", clientId = "claude-desktop")
    )

    private fun recipeBoxSlow() = IntegrationManageState(
        integrationName = "Recipe Box",
        status = IntegrationStatus.ACTIVE,
        integrationId = RECIPE_ID,
        thirdParty = ThirdPartyProvider(
            integrationId = RECIPE_ID,
            app = recipeBox,
            condition = ThirdPartyCondition.Ready,
            shareClientName = false,
            settingsActivity = "com.example.recipebox.SettingsActivity",
            // Recipe Box declares a 2 MB limit; the detail shows its own cap.
            responseLimitBytes = 2 * MB
        ),
        authorizedClients = clients,
        health = IntegrationHealthState(listOf(HealthWarning.SLOW), slowStats()),
        healthNowMs = NOW
    )

    private fun healthLarge() = IntegrationManageState(
        integrationName = "Health Connect",
        status = IntegrationStatus.ACTIVE,
        integrationId = "health",
        authorizedClients = clients,
        health = IntegrationHealthState(listOf(HealthWarning.LARGE_RESPONSES), largeStats()),
        healthNowMs = NOW
    )

    private fun notificationsCantSave() = IntegrationManageState(
        integrationName = "Notifications",
        status = IntegrationStatus.ACTIVE,
        integrationId = "notifications",
        authorizedClients = clients,
        health = IntegrationHealthState(listOf(HealthWarning.CANT_SAVE_HISTORY))
    )

    private fun auditHistory() = AuditHistoryState(
        groups = listOf(
            AuditHistoryGroup.ofEntries(
                "Today",
                listOf(
                    AuditHistoryEntry(
                        time = "10:32 AM",
                        toolName = "search_recipes",
                        durationMs = 1400,
                        arguments = "{query: \"lentils\"}",
                        clientLabel = "Claude",
                        thirdPartyApp = ThirdPartyLabel.Named("Recipe Box")
                    ),
                    AuditHistoryEntry(
                        time = "10:31 AM",
                        toolName = "get_steps",
                        durationMs = 142,
                        arguments = "{days: 7}",
                        clientLabel = "Claude"
                    ),
                    AuditHistoryEntry(
                        time = "10:29 AM",
                        toolName = "search_recipes",
                        durationMs = 30_000,
                        arguments = "{query: \"all\"}",
                        clientLabel = "Claude",
                        thirdPartyApp = ThirdPartyLabel.Named("Recipe Box"),
                        capHit = CapHit.TIMEOUT
                    ),
                    AuditHistoryEntry(
                        time = "10:20 AM",
                        toolName = "get_heart_rate",
                        durationMs = 2_310,
                        arguments = "{days: 365}",
                        clientLabel = "Claude",
                        capHit = CapHit.RESPONSE_TOO_LARGE
                    )
                )
            )
        )
    )

    private fun debugRows() = listOf(
        HealthDebugRow(
            "health",
            "Health Connect",
            IntegrationHealthState(listOf(HealthWarning.LARGE_RESPONSES), largeStats())
        ),
        HealthDebugRow(
            "notifications",
            "Notifications",
            IntegrationHealthState(listOf(HealthWarning.CANT_SAVE_HISTORY))
        ),
        HealthDebugRow(
            RECIPE_ID,
            "Recipe Box",
            IntegrationHealthState(listOf(HealthWarning.SLOW), slowStats())
        ),
        HealthDebugRow(
            "usage",
            "Usage",
            IntegrationHealthState(emptyList(), HealthStats.of(List(4) { sample(120, 2_048) }))
        )
    )
}
