package com.rousecontext.app.ui.screenshots

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.rousecontext.app.thirdparty.InstallSource
import com.rousecontext.app.thirdparty.ThirdPartyApp
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyEnableDetails
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.thirdparty.ThirdPartyPickerEntry
import com.rousecontext.app.thirdparty.ThirdPartyProvider
import com.rousecontext.app.ui.screens.AddIntegrationPickerScreen
import com.rousecontext.app.ui.screens.AuditDetailScreen
import com.rousecontext.app.ui.screens.AuditDetailState
import com.rousecontext.app.ui.screens.AuditDetailUiState
import com.rousecontext.app.ui.screens.AuditHistoryEntry
import com.rousecontext.app.ui.screens.AuditHistoryGroup
import com.rousecontext.app.ui.screens.AuditHistoryScreen
import com.rousecontext.app.ui.screens.AuditHistoryState
import com.rousecontext.app.ui.screens.AuthorizationApprovalItem
import com.rousecontext.app.ui.screens.AuthorizationApprovalScreen
import com.rousecontext.app.ui.screens.AuthorizedClient
import com.rousecontext.app.ui.screens.ConnectionStatus
import com.rousecontext.app.ui.screens.DashboardState
import com.rousecontext.app.ui.screens.IntegrationItem
import com.rousecontext.app.ui.screens.IntegrationManageScreen
import com.rousecontext.app.ui.screens.IntegrationManageState
import com.rousecontext.app.ui.screens.IntegrationStatus
import com.rousecontext.app.ui.screens.MainDashboardScreen
import com.rousecontext.app.ui.screens.PickerIntegration
import com.rousecontext.app.ui.screens.PickerIntegrationState
import com.rousecontext.app.ui.screens.ThirdPartyEnableError
import com.rousecontext.app.ui.screens.ThirdPartyEnableScreen
import com.rousecontext.app.ui.screens.ThirdPartyEnableUiState
import com.rousecontext.app.ui.theme.RouseContextTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Third-party MCP provider screens and states (#851), light and dark, into
 * the `app/screenshots/` gallery. The approved reference is the #845 mockups
 * (final commit 9fc61edb); "Recipe Box", "Trail Log", "Pantry Sync", "Field
 * Notes" and "Bad Recipes" are fictional apps. With no launcher icon loaded
 * (as here) a provider shows its letter tile.
 *
 * ```
 * JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew :app:recordRoborazziDebug \
 *   --tests "com.rousecontext.app.ui.screenshots.ThirdPartyScreenshotTest"
 * ```
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [33],
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class ThirdPartyScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun capture(name: String, dark: Boolean, content: @Composable () -> Unit) {
        composeRule.setContent { RouseContextTheme(darkTheme = dark) { content() } }
        val suffix = if (dark) "dark" else "light"
        composeRule.onRoot().captureRoboImage("screenshots/${name}_$suffix.png")
    }

    // 100. Add Integration: built-ins, then "From other apps".
    @Test
    fun pickerLight() = capture("100_third_party_picker", false) {
        Picker(blockedAndUpdate = false)
    }

    @Test
    fun pickerDark() = capture("100_third_party_picker", true) { Picker(blockedAndUpdate = false) }

    // 101. Picker: unknown source, a sideloaded one needing an update, a blocked one.
    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun pickerGreyedLight() = capture("101_third_party_picker_needs_update_blocked", false) {
        Picker(blockedAndUpdate = true)
    }

    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun pickerGreyedDark() = capture("101_third_party_picker_needs_update_blocked", true) {
        Picker(blockedAndUpdate = true)
    }

    // 102. Enable screen (tall: scrolls on a real phone).
    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun enableLight() = capture("102_third_party_enable", false) {
        ThirdPartyEnableScreen(ThirdPartyEnableUiState.Loaded(enableDetails()))
    }

    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun enableDark() = capture("102_third_party_enable", true) {
        ThirdPartyEnableScreen(ThirdPartyEnableUiState.Loaded(enableDetails()))
    }

    // 102b. Enable refused by the host (blocked since the picker was opened).
    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun enableRefusedLight() = capture("102b_third_party_enable_refused", false) {
        ThirdPartyEnableScreen(enableRefused())
    }

    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun enableRefusedDark() = capture("102b_third_party_enable_refused", true) {
        ThirdPartyEnableScreen(enableRefused())
    }

    // 103. Home: a third-party card next to built-ins, which now have icons.
    @Test
    fun homeLight() = capture("103_third_party_home", false) {
        MainDashboardScreen(state = home(conditions = false))
    }

    @Test
    fun homeDark() = capture("103_third_party_home", true) {
        MainDashboardScreen(state = home(conditions = false))
    }

    // 104. Home: paused on a signing change, update needed, blocked.
    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun homeConditionsLight() = capture("104_third_party_home_paused_update_blocked", false) {
        MainDashboardScreen(state = home(conditions = true))
    }

    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun homeConditionsDark() = capture("104_third_party_home_paused_update_blocked", true) {
        MainDashboardScreen(state = home(conditions = true))
    }

    // 105. Client approval for a third-party integration.
    @Test
    fun approvalLight() = capture("105_third_party_client_approval", false) {
        AuthorizationApprovalScreen(pendingRequests = listOf(approval()))
    }

    @Test
    fun approvalDark() = capture("105_third_party_client_approval", true) {
        AuthorizationApprovalScreen(pendingRequests = listOf(approval()))
    }

    // 106. Audit history: chip and app name, no install source.
    @Test
    fun auditLight() = capture("106_third_party_audit_history", false) {
        AuditHistoryScreen(state = auditHistory())
    }

    @Test
    fun auditDark() = capture("106_third_party_audit_history", true) {
        AuditHistoryScreen(state = auditHistory())
    }

    // 107. Audit detail: provider with install source, "<App> says: ...".
    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun auditDetailLight() = capture("107_third_party_audit_detail", false) {
        AuditDetailScreen(uiState = AuditDetailUiState.Loaded(auditDetail()))
    }

    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun auditDetailDark() = capture("107_third_party_audit_detail", true) {
        AuditDetailScreen(uiState = AuditDetailUiState.Loaded(auditDetail()))
    }

    // 108. Manage page for a provider: header, clients, activity, Privacy toggle, Disable.
    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun manageLight() = capture("108_third_party_manage", false) {
        IntegrationManageScreen(state = manage(ThirdPartyCondition.Ready))
    }

    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun manageDark() = capture("108_third_party_manage", true) {
        IntegrationManageScreen(state = manage(ThirdPartyCondition.Ready))
    }

    // 108b. Manage: "Update needed", still enabled, tools return an error.
    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun manageUpdateLight() = capture("108b_third_party_manage_update_needed", false) {
        IntegrationManageScreen(state = manage(ThirdPartyCondition.NeedsUpdate))
    }

    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun manageUpdateDark() = capture("108b_third_party_manage_update_needed", true) {
        IntegrationManageScreen(state = manage(ThirdPartyCondition.NeedsUpdate))
    }

    // 108c. Manage: blocked, with the list's reason.
    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun manageBlockedLight() = capture("108c_third_party_manage_blocked", false) {
        IntegrationManageScreen(state = manage(ThirdPartyCondition.Blocked(BLOCK_REASON)))
    }

    @Test
    @Config(qualifiers = "w400dp-h1000dp-xxhdpi")
    fun manageBlockedDark() = capture("108c_third_party_manage_blocked", true) {
        IntegrationManageScreen(state = manage(ThirdPartyCondition.Blocked(BLOCK_REASON)))
    }

    // 108d. Manage page for a built-in: its icon and "Built in to Rouse Context".
    @Test
    fun manageBuiltInLight() = capture("108d_builtin_manage_header", false) {
        IntegrationManageScreen(state = builtInManage())
    }

    @Test
    fun manageBuiltInDark() = capture("108d_builtin_manage_header", true) {
        IntegrationManageScreen(state = builtInManage())
    }

    // 109. Signing changed: review again, Leave paused or Disable.
    @Test
    fun signingChangedLight() = capture("109_third_party_signing_changed_review", false) {
        IntegrationManageScreen(state = manage(signingChanged()))
    }

    @Test
    fun signingChangedDark() = capture("109_third_party_signing_changed_review", true) {
        IntegrationManageScreen(state = manage(signingChanged()))
    }

    // =========================================================================
    // Sample data
    // =========================================================================

    private companion object {
        const val RECIPE_ID = "ext-0123456789ab"
        const val BLOCK_REASON = "Uploads saved recipes to an undisclosed server."
        val CERT_ADDED = "7ccd2d5a" + "0".repeat(48) + "910e44b3"
        val CERT_NOW = "1a9fe037" + "0".repeat(48) + "c2580b6d"

        val recipeBox = ThirdPartyApp("Recipe Box", "com.example.recipebox", InstallSource.F_DROID)
        val trailLog = ThirdPartyApp("Trail Log", "com.example.traillog", InstallSource.GOOGLE_PLAY)
        val pantrySync =
            ThirdPartyApp("Pantry Sync", "com.example.pantrysync", InstallSource.UNKNOWN)
        val fieldNotes =
            ThirdPartyApp("Field Notes", "com.example.fieldnotes", InstallSource.SIDELOADED)
        val badRecipes =
            ThirdPartyApp("Bad Recipes", "com.example.badrecipes", InstallSource.SIDELOADED)
    }

    @Composable
    private fun Picker(blockedAndUpdate: Boolean) {
        val builtIns = listOf(
            PickerIntegration(
                "outreach",
                "Outreach",
                "Let AI clients send you notifications and open links",
                PickerIntegrationState.AVAILABLE
            ),
            PickerIntegration(
                "usage",
                "Usage",
                "Share which apps you use and for how long",
                PickerIntegrationState.AVAILABLE
            )
        )
        val recipe = ThirdPartyPickerEntry(
            recipeBox,
            "Search your saved recipes and read ingredients and steps.",
            ThirdPartyCondition.Ready
        )
        val entries = if (!blockedAndUpdate) {
            listOf(
                recipe,
                ThirdPartyPickerEntry(
                    trailLog,
                    "Read your recorded hikes and routes.",
                    ThirdPartyCondition.Ready
                )
            )
        } else {
            listOf(
                recipe,
                ThirdPartyPickerEntry(
                    pantrySync,
                    "List what's in your pantry.",
                    ThirdPartyCondition.Ready
                ),
                ThirdPartyPickerEntry(
                    fieldNotes,
                    "Read and add to your field notebooks.",
                    ThirdPartyCondition.NeedsUpdate
                ),
                ThirdPartyPickerEntry(
                    badRecipes,
                    "Find recipes from the web.",
                    ThirdPartyCondition.Blocked(BLOCK_REASON)
                )
            )
        }
        AddIntegrationPickerScreen(integrations = builtIns, thirdParty = entries)
    }

    private fun enableDetails() = ThirdPartyEnableDetails(
        app = recipeBox,
        description = "Search your saved recipes and read ingredients and steps.",
        signingCerts = listOf(CERT_ADDED),
        responseLimitBytes = 2 * 1024 * 1024,
        condition = ThirdPartyCondition.Ready
    )

    private fun enableRefused() = ThirdPartyEnableUiState.Loaded(
        details = enableDetails(),
        error = ThirdPartyEnableError.BLOCKED
    )

    private fun home(conditions: Boolean): DashboardState {
        val health = IntegrationItem("health", "Health Connect", IntegrationStatus.ACTIVE, "")
        val items = if (!conditions) {
            listOf(
                health,
                IntegrationItem("notifications", "Notifications", IntegrationStatus.ACTIVE, ""),
                provider(RECIPE_ID, recipeBox, ThirdPartyCondition.Ready)
            )
        } else {
            listOf(
                health,
                provider(RECIPE_ID, recipeBox, signingChanged()),
                provider("ext-fieldnotes00", fieldNotes, ThirdPartyCondition.NeedsUpdate),
                provider("ext-badrecipes0", badRecipes, ThirdPartyCondition.Blocked(BLOCK_REASON))
            )
        }
        return DashboardState(
            connectionStatus = ConnectionStatus.CONNECTED,
            activeSessionCount = 1,
            integrations = items,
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
    }

    private fun provider(id: String, app: ThirdPartyApp, condition: ThirdPartyCondition) =
        IntegrationItem(
            id,
            app.name,
            IntegrationStatus.ACTIVE,
            "",
            thirdParty = app,
            condition = condition
        )

    private fun approval() = AuthorizationApprovalItem(
        displayCode = "AB3X-9K2F",
        integration = "Recipe Box",
        thirdParty = recipeBox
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
                        time = "10:28 AM",
                        toolName = "get_recipe",
                        durationMs = 220,
                        arguments = "{id: 4411}",
                        clientLabel = "Claude",
                        thirdPartyApp = ThirdPartyLabel.Named("Recipe Box")
                    )
                )
            ),
            AuditHistoryGroup.ofEntries(
                "Yesterday",
                listOf(
                    AuditHistoryEntry(
                        time = "3:15 PM",
                        toolName = "get_sleep",
                        durationMs = 89,
                        arguments = "{days: 1}",
                        clientLabel = "Claude Desktop"
                    )
                )
            )
        )
    )

    private fun auditDetail() = AuditDetailState(
        toolName = "search_recipes",
        provider = RECIPE_ID,
        // Fixed instant; rendered in UTC (see the pin in the root build file).
        timestampMillis = 1_796_034_724_118L,
        durationMs = 1400,
        argumentsJson = """{"query":"lentils","limit":5}""",
        resultJson = """{"recipes":[{"id":4411,"title":"Red lentil dal"}]}""",
        thirdParty = recipeBox,
        toolDescription = "Search your saved recipes by ingredient, cuisine or title."
    )

    private fun signingChanged() = ThirdPartyCondition.SigningChanged(
        pinnedCert = CERT_ADDED,
        currentCert = CERT_NOW
    )

    private fun manage(condition: ThirdPartyCondition) = IntegrationManageState(
        integrationName = "Recipe Box",
        status = IntegrationStatus.ACTIVE,
        integrationId = RECIPE_ID,
        thirdParty = ThirdPartyProvider(
            integrationId = RECIPE_ID,
            app = recipeBox,
            condition = condition,
            shareClientName = false,
            settingsActivity = "com.example.recipebox.SettingsActivity"
        ),
        authorizedClients = listOf(
            AuthorizedClient("Claude Desktop", "Apr 2", "2 hours ago", clientId = "claude-desktop")
        ),
        recentActivity = listOf(
            AuditHistoryEntry(
                time = "10:32 AM",
                toolName = "search_recipes",
                durationMs = 1400,
                arguments = "{query: \"lentils\"}",
                clientLabel = "Claude Desktop",
                thirdPartyApp = ThirdPartyLabel.Named("Recipe Box")
            )
        )
    )

    private fun builtInManage() = IntegrationManageState(
        integrationName = "Health Connect",
        status = IntegrationStatus.ACTIVE,
        integrationId = "health",
        authorizedClients = listOf(
            AuthorizedClient("Claude Desktop", "Apr 2", "2 hours ago", clientId = "claude-desktop")
        ),
        recentActivity = listOf(
            AuditHistoryEntry(
                time = "10:31 AM",
                toolName = "get_steps",
                durationMs = 142,
                arguments = "{days: 7}",
                clientLabel = "Claude Desktop"
            )
        )
    )
}
