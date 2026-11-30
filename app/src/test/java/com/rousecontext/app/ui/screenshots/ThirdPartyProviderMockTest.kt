package com.rousecontext.app.ui.screenshots

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.takahirom.roborazzi.captureRoboImage
import com.rousecontext.app.ui.components.ClientPill
import com.rousecontext.app.ui.components.ListDivider
import com.rousecontext.app.ui.components.SectionHeader
import com.rousecontext.app.ui.components.SwitchRow
import com.rousecontext.app.ui.components.appBarColors
import com.rousecontext.app.ui.components.navBarContainerColor
import com.rousecontext.app.ui.components.navBarItemColors
import com.rousecontext.app.ui.theme.LocalExtendedColors
import com.rousecontext.app.ui.theme.RouseContextTheme
import com.rousecontext.app.ui.theme.SuccessGreen
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * MOCKUPS ONLY -- proposal for third-party MCP providers (#843) and the
 * integration health budgets warning surface (#844). Nothing here is wired
 * into navigation or production code; every composable is private to this
 * file and exists only to render PNGs for owner review.
 *
 * Opt-in: the tests are skipped unless `ROUSE_MOCKUPS=1` is set, so they never
 * render during CI's `verifyRoborazziDebug` and never touch the golden gallery
 * in `app/screenshots/` or the coverage tally in
 * `scripts/check-roborazzi-coverage.sh`. Output goes to
 * `app/mockups/third-party/` instead.
 *
 * ```
 * ROUSE_MOCKUPS=1 JAVA_HOME=/usr/lib/jvm/java-21-openjdk \
 *   ./gradlew :app:recordRoborazziDebug \
 *   --tests "com.rousecontext.app.ui.screenshots.ThirdPartyProviderMockTest"
 * ```
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [33],
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class ThirdPartyProviderMockTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun onlyWhenRequested() {
        assumeTrue(
            "mockups render only with ROUSE_MOCKUPS=1",
            System.getenv("ROUSE_MOCKUPS") == "1"
        )
    }

    private fun capture(name: String, dark: Boolean, content: @Composable () -> Unit) {
        composeRule.setContent { RouseContextTheme(darkTheme = dark) { content() } }
        val suffix = if (dark) "dark" else "light"
        composeRule.onRoot().captureRoboImage("mockups/third-party/${name}_$suffix.png")
    }

    // 1. Add Integration picker: built-ins first, then "From other apps".
    @Test fun pickerDark() = capture("01_picker_from_other_apps", true) {
        PickerMock(needsUpdate = false)
    }

    @Test fun pickerLight() = capture("01_picker_from_other_apps", false) {
        PickerMock(needsUpdate = false)
    }

    // 2. Provider enable screen (tall: scrolls on a real phone).
    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun enableDark() = capture("02_enable_provider", true) { EnableMock() }

    @Test
    @Config(qualifiers = "w400dp-h900dp-xxhdpi")
    fun enableLight() = capture("02_enable_provider", false) { EnableMock() }

    // 3. Home with a third-party card next to built-ins.
    @Test fun homeDark() = capture("03_home_third_party_card", true) {
        HomeMock(HomeVariant.NORMAL)
    }

    @Test fun homeLight() = capture("03_home_third_party_card", false) {
        HomeMock(HomeVariant.NORMAL)
    }

    // 4a. Client approval for a third-party integration.
    @Test fun approvalDark() = capture("04a_client_approval", true) { ApprovalMock() }

    @Test fun approvalLight() = capture("04a_client_approval", false) { ApprovalMock() }

    // 4b. Per-call notifications: built-in vs third-party, side by side.
    @Test fun notificationDark() = capture("04b_per_call_notification", true) {
        NotificationsMock(dark = true)
    }

    @Test fun notificationLight() = capture("04b_per_call_notification", false) {
        NotificationsMock(dark = false)
    }

    // 5a. Audit history with third-party entries.
    @Test fun auditDark() = capture("05a_audit_history", true) { AuditHistoryMock() }

    @Test fun auditLight() = capture("05a_audit_history", false) { AuditHistoryMock() }

    // 5b. Audit detail for one third-party call.
    @Test fun auditDetailDark() = capture("05b_audit_detail", true) { AuditDetailMock() }

    @Test fun auditDetailLight() = capture("05b_audit_detail", false) { AuditDetailMock() }

    // 6a. Home with Misbehaving badges (built-in and third-party).
    @Test fun misbehavingHomeDark() = capture("06a_home_misbehaving", true) {
        HomeMock(HomeVariant.MISBEHAVING)
    }

    @Test fun misbehavingHomeLight() = capture("06a_home_misbehaving", false) {
        HomeMock(HomeVariant.MISBEHAVING)
    }

    // 6b. Budget detail: third-party, over the latency budget.
    @Test
    fun budgetThirdPartyDark() = capture("06b_budget_detail_slow", true) {
        BudgetDetailMock(recipeBoxSlow())
    }

    @Test
    fun budgetThirdPartyLight() = capture("06b_budget_detail_slow", false) {
        BudgetDetailMock(recipeBoxSlow())
    }

    // 6c. Budget detail: built-in Health, over the response-size budget.
    @Test
    fun budgetBuiltInDark() = capture("06c_budget_detail_builtin_large", true) {
        BudgetDetailMock(healthLarge())
    }

    @Test
    fun budgetBuiltInLight() = capture("06c_budget_detail_builtin_large", false) {
        BudgetDetailMock(healthLarge())
    }

    // 7. "Needs an update": greyed in the picker.
    @Test fun needsUpdatePickerDark() = capture("07_picker_needs_update", true) {
        PickerMock(needsUpdate = true)
    }

    @Test fun needsUpdatePickerLight() = capture("07_picker_needs_update", false) {
        PickerMock(needsUpdate = true)
    }

    // 7+8. Home with an enabled provider that needs an update and one paused on a signing change.
    @Test fun blockedHomeDark() = capture("08a_home_update_and_paused", true) {
        HomeMock(HomeVariant.BLOCKED)
    }

    @Test fun blockedHomeLight() = capture("08a_home_update_and_paused", false) {
        HomeMock(HomeVariant.BLOCKED)
    }

    // 8. "Signing changed -- review again".
    @Test
    fun signingChangedDark() = capture("08b_signing_changed_review", true) { SigningChangedMock() }

    @Test
    fun signingChangedLight() = capture("08b_signing_changed_review", false) {
        SigningChangedMock()
    }
}

// ---------------------------------------------------------------------------
// Sample data. "Recipe Box" / "Example Dev" and "Field Notes" / "Sample Labs"
// are fictional.
// ---------------------------------------------------------------------------

private const val APP = "Recipe Box"
private const val DEV = "Example Dev"
private const val PKG = "com.example.recipebox"
private const val FP_SHORT = "7C:CD:2D:5A … 91:0E:44:B3"
private const val FP_NEW_SHORT = "1A:9F:E0:37 … C2:58:0B:6D"
private val RecipeBoxTint = Color(0xFF2E7D6B)
private val FieldNotesTint = Color(0xFF6A5ACD)

private data class BudgetLine(
    val label: String,
    val value: String,
    val budget: String,
    val over: Boolean
)

private data class BudgetDetail(
    val name: String,
    val developer: String?,
    val iconLetter: String?,
    val headline: String,
    val explanation: String,
    val lines: List<BudgetLine>,
    val errors: List<Pair<String, String>>
)

private fun recipeBoxSlow() = BudgetDetail(
    name = APP,
    developer = DEV,
    iconLetter = "R",
    headline = "Slow: 1 in 20 calls takes 7.8 s or longer",
    explanation = "Budget: 95% of calls should finish within 5 s. Nothing is blocked; " +
        "a call that runs past 30 s is cut off and the AI gets an error.",
    lines = listOf(
        BudgetLine("Latency (p95)", "7.8 s", "5 s", over = true),
        BudgetLine("Latency (p50 / max)", "1.2 s / 30 s", "—", over = false),
        BudgetLine("Avg response", "210 KB", "1 MB", over = false),
        BudgetLine("Largest response", "1.9 MB", "8 MB cap", over = false),
        BudgetLine("Errors + timeouts", "2 of 20 (10%)", "20%", over = false),
        BudgetLine("App crashes", "0", "—", over = false)
    ),
    errors = listOf(
        "10:41 AM" to "search_recipes: timed out after 30 s (cut off)",
        "Yesterday 8:02 PM" to "get_recipe: \"Recipe not found: 4411\""
    )
)

private fun healthLarge() = BudgetDetail(
    name = "Health Connect",
    developer = null,
    iconLetter = null,
    headline = "Large responses: 1.6 MB on average",
    explanation = "Budget: responses should average under 1 MB. This is a built-in " +
        "integration, so this is our bug. Nothing is blocked.",
    lines = listOf(
        BudgetLine("Latency (p95)", "640 ms", "5 s", over = false),
        BudgetLine("Avg response", "1.6 MB", "1 MB", over = true),
        BudgetLine("Largest response", "3.1 MB", "4 MB cap", over = false),
        BudgetLine("Errors + timeouts", "0 of 20", "20%", over = false)
    ),
    errors = emptyList()
)

// ---------------------------------------------------------------------------
// Shared bits
// ---------------------------------------------------------------------------

/** A stand-in for the provider's launcher icon (we'd load the real one). */
@Composable
private fun AppIcon(letter: String, tint: Color, size: Int = 40) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape((size / 4).dp))
            .background(tint),
        contentAlignment = Alignment.Center
    ) {
        Text(
            letter,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = (size / 2).sp
        )
    }
}

/** The "Third-party" label used on every surface. Outlined + puzzle piece, never amber. */
@Composable
private fun ThirdPartyChip() {
    val fg = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, fg.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Outlined.Extension,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(12.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text("Third-party", style = MaterialTheme.typography.labelSmall, color = fg)
    }
}

/** "Third-party · by Example Dev" line. */
@Composable
private fun Attribution(developer: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        ThirdPartyChip()
        Spacer(Modifier.width(8.dp))
        Text(
            "by $developer",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun WarningBadge(text: String) {
    val ext = LocalExtendedColors.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(ext.warningContainer)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = ext.onWarningContainer,
            modifier = Modifier.size(12.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = ext.onWarningContainer)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MockScaffold(
    title: String,
    back: Boolean,
    bottomNav: Int? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                colors = appBarColors(),
                navigationIcon = {
                    if (back) {
                        IconButton(onClick = {}) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                }
            )
        },
        bottomBar = { if (bottomNav != null) MockNavBar(bottomNav) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            content = content
        )
    }
}

@Composable
private fun MockNavBar(selected: Int) {
    NavigationBar(containerColor = navBarContainerColor()) {
        val colors = navBarItemColors()
        listOf(
            Icons.Default.Home to "Home",
            Icons.Default.History to "Audit",
            Icons.Default.Settings to "Settings"
        ).forEachIndexed { i, (icon, label) ->
            NavigationBarItem(
                selected = i == selected,
                onClick = {},
                icon = { Icon(icon, contentDescription = label) },
                label = { Text(label) },
                colors = colors
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 1 / 7. Add Integration picker
// ---------------------------------------------------------------------------

@Composable
private fun PickerMock(needsUpdate: Boolean) {
    MockScaffold("Add Integration", back = true) {
        Spacer(Modifier.height(8.dp))
        BuiltInPickerCard("Outreach", "Let AI clients send you notifications and open links")
        BuiltInPickerCard("Usage", "Share which apps you use and for how long")
        Spacer(Modifier.height(16.dp))
        SectionHeader("From other apps")
        Text(
            "Made by other developers, not Rouse Context. Each one is like adding " +
                "another connector to your AI.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        ThirdPartyPickerCard(
            name = APP,
            developer = DEV,
            letter = "R",
            tint = RecipeBoxTint,
            description = "Search your saved recipes and read ingredients and steps.",
            disabledNote = null
        )
        if (needsUpdate) {
            ThirdPartyPickerCard(
                name = "Field Notes",
                developer = "Sample Labs",
                letter = "F",
                tint = FieldNotesTint,
                description = "Read and add to your field notebooks.",
                disabledNote = "Needs an update. It was built for an older version of " +
                    "Rouse Context. Ask Sample Labs to update it."
            )
        }
    }
}

@Composable
private fun BuiltInPickerCard(name: String, description: String) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                name,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ThirdPartyPickerCard(
    name: String,
    developer: String,
    letter: String,
    tint: Color,
    description: String,
    disabledNote: String?
) {
    val enabled = disabledNote == null
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.alpha(if (enabled) 1f else 0.45f)
            ) {
                AppIcon(letter, tint)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(2.dp))
                    Attribution(developer)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "$name says: $description",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.alpha(if (enabled) 1f else 0.45f)
            )
            if (disabledNote != null) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Default.SystemUpdate,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        disabledNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 2. Enable screen
// ---------------------------------------------------------------------------

@Composable
private fun EnableMock() {
    MockScaffold("Add $APP", back = true) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon("R", RecipeBoxTint, size = 56)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(APP, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(4.dp))
                    Attribution(DEV)
                }
            }
            Spacer(Modifier.height(16.dp))
            NotUsCard()
            Spacer(Modifier.height(20.dp))
            SectionHeader("What it says it does")
            Text(
                "$APP says: “Search your saved recipes and read ingredients and steps.”",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Its tools are listed when an AI connects, and every call shows up in Audit.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(20.dp))
            SectionHeader("Limits")
            Text("May send responses up to 8 MB.", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Rouse cuts off any call that runs past 30 s or goes over that size.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(20.dp))
            SectionHeader("App identity")
            KeyValue("Package", PKG, mono = true)
            Spacer(Modifier.height(8.dp))
            KeyValue("Signing certificate (SHA-256)", FP_SHORT, mono = true)
            Spacer(Modifier.height(4.dp))
            Text(
                "If this ever changes, $APP is paused until you check it again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
        }
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            Box(Modifier.padding(vertical = 4.dp)) {
                SwitchRow(
                    title = "Share your AI client's name with this app",
                    checked = false,
                    onCheckedChange = {},
                    subtitle = "Off: $APP sees an anonymous id, like client-3f9a."
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = {}, modifier = Modifier.weight(1f)) { Text("Cancel") }
            Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("Enable") }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun NotUsCard() {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                "Made by $DEV, not Rouse Context. Connecting it is like adding any other " +
                    "connector to your AI.",
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Composable
private fun KeyValue(key: String, value: String, mono: Boolean = false) {
    Text(
        key,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Text(
        value,
        style = MaterialTheme.typography.bodyMedium,
        fontFamily = if (mono) FontFamily.Monospace else null
    )
}

// ---------------------------------------------------------------------------
// 3 / 6a / 8a. Home
// ---------------------------------------------------------------------------

private enum class HomeVariant { NORMAL, MISBEHAVING, BLOCKED }

private enum class RowState { ACTIVE, MISBEHAVING, NEEDS_UPDATE, PAUSED }

private data class HomeRowData(
    val name: String,
    val state: RowState,
    val developer: String? = null,
    val letter: String? = null,
    val tint: Color = RecipeBoxTint,
    val note: String? = null
)

@Composable
private fun HomeMock(variant: HomeVariant) {
    val rows = when (variant) {
        HomeVariant.NORMAL -> listOf(
            HomeRowData("Health Connect", RowState.ACTIVE),
            HomeRowData("Notifications", RowState.ACTIVE),
            HomeRowData(APP, RowState.ACTIVE, DEV, "R")
        )
        HomeVariant.MISBEHAVING -> listOf(
            HomeRowData("Health Connect", RowState.MISBEHAVING, note = "Large responses"),
            HomeRowData("Notifications", RowState.ACTIVE),
            HomeRowData(APP, RowState.MISBEHAVING, DEV, "R", note = "Slow")
        )
        HomeVariant.BLOCKED -> listOf(
            HomeRowData("Health Connect", RowState.ACTIVE),
            HomeRowData(
                APP,
                RowState.PAUSED,
                DEV,
                "R",
                note = "Signing changed — review again"
            ),
            HomeRowData(
                "Field Notes",
                RowState.NEEDS_UPDATE,
                "Sample Labs",
                "F",
                FieldNotesTint,
                note = "Needs an update"
            )
        )
    }
    MockScaffold("Rouse Context", back = false, bottomNav = 0) {
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Default.Circle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(10.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text("Connected (1 active session)", style = MaterialTheme.typography.bodyLarge)
        }
        Spacer(Modifier.height(16.dp))
        SectionHeader("Integrations")
        Card(Modifier.fillMaxWidth()) {
            Column {
                rows.forEachIndexed { i, row ->
                    HomeRow(row)
                    if (i < rows.lastIndex) ListDivider()
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        AddIntegrationCardMock()
        Spacer(Modifier.height(16.dp))
        SectionHeader("Recent Activity")
        Card(Modifier.fillMaxWidth()) {
            Column {
                AuditRow(
                    "recipebox/search_recipes",
                    "1.4s",
                    "{query: \"lentils\"}",
                    "10:32 AM",
                    "Claude",
                    true
                )
                ListDivider()
                AuditRow("health/get_steps", "142ms", "{days: 7}", "10:31 AM", "Claude", false)
            }
        }
    }
}

@Composable
private fun HomeRow(row: HomeRowData) {
    val dimmed = row.state == RowState.NEEDS_UPDATE || row.state == RowState.PAUSED
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier
                .weight(1f)
                .alpha(if (dimmed) 0.5f else 1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (row.letter != null) {
                AppIcon(row.letter, row.tint, size = 28)
            } else {
                Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.Circle,
                        contentDescription = null,
                        modifier = Modifier.size(10.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(row.name, style = MaterialTheme.typography.bodyLarge)
                if (row.developer != null) {
                    Spacer(Modifier.height(2.dp))
                    Attribution(row.developer)
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        HomeRowTrailing(row)
    }
}

@Composable
private fun HomeRowTrailing(row: HomeRowData) {
    when (row.state) {
        RowState.ACTIVE -> Text(
            "Active",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        RowState.MISBEHAVING -> Column(horizontalAlignment = Alignment.End) {
            WarningBadge("Misbehaving")
            if (row.note != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    row.note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        RowState.PAUSED -> StatusWithIcon(Icons.Default.PauseCircle, "Paused", "Review")
        RowState.NEEDS_UPDATE -> StatusWithIcon(Icons.Default.SystemUpdate, "Off", "Needs update")
    }
}

@Composable
private fun StatusWithIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    sub: String
) {
    val ext = LocalExtendedColors.current
    Column(horizontalAlignment = Alignment.End) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                contentDescription = null,
                tint = ext.warningAccent,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = ext.warningAccent)
        }
        Text(
            sub,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AddIntegrationCardMock() {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "Add Integration",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** Mirrors ToolCallRow, plus the Third-party chip and an optional hard-cap marker. */
@Composable
private fun AuditRow(
    tool: String,
    duration: String,
    args: String,
    time: String,
    client: String?,
    thirdParty: Boolean,
    capNote: String? = null
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                tool,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            if (client != null) {
                Spacer(Modifier.width(8.dp))
                ClientPill(client)
            }
        }
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Top) {
            Row(Modifier.weight(1f)) {
                Text(
                    duration,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    args,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                time,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 4.dp)
            )
        }
        if (thirdParty) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ThirdPartyChip()
                Spacer(Modifier.width(6.dp))
                Text(
                    "$APP · by $DEV",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (capNote != null) {
            Spacer(Modifier.height(6.dp))
            WarningBadge(capNote)
        }
    }
}

// ---------------------------------------------------------------------------
// 4a. Client approval
// ---------------------------------------------------------------------------

@Composable
private fun ApprovalMock() {
    MockScaffold("Approve AI Client", back = true) {
        Spacer(Modifier.weight(1f))
        Card(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIcon("R", RecipeBoxTint, size = 28)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        APP,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(6.dp))
                Attribution(DEV)
                Spacer(Modifier.height(20.dp))
                Text(
                    "AB3X-9K2F",
                    fontSize = 40.sp,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "Confirm this code matches the one shown by the AI client.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Approving lets this AI client use tools made by $DEV, not Rouse Context.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(20.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = {},
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                        )
                    ) { Text("Deny", color = MaterialTheme.colorScheme.error) }
                    Button(
                        onClick = {},
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SuccessGreen,
                            contentColor = Color.White
                        )
                    ) { Text("Approve") }
                }
            }
        }
        Spacer(Modifier.weight(1f))
    }
}

// ---------------------------------------------------------------------------
// 4b. Per-call notifications (shade-style, mirrors :notifications' NotificationCard)
// ---------------------------------------------------------------------------

@Composable
private fun NotificationsMock(dark: Boolean) {
    val bg = if (dark) Color(0xFF1B1B1F) else Color(0xFFF2F2F7)
    Column(
        Modifier
            .fillMaxSize()
            .background(bg)
            .padding(16.dp)
    ) {
        ShadeLabel("Built-in (today)", dark)
        ShadeNotification(
            dark = dark,
            title = "Claude used Get Steps",
            lines = listOf("Health Connect"),
            thirdPartyLine = null
        )
        Spacer(Modifier.height(20.dp))
        ShadeLabel("Third-party", dark)
        ShadeNotification(
            dark = dark,
            title = "Claude used Search Recipes",
            lines = listOf("$APP says: “Search your saved recipes by ingredient.”"),
            thirdPartyLine = "$APP · Third-party, by $DEV"
        )
        Spacer(Modifier.height(20.dp))
        ShadeLabel("Third-party, hit a hard cap (#844)", dark)
        ShadeNotification(
            dark = dark,
            title = "Claude used Search Recipes — cut off",
            lines = listOf("Took longer than 30 s. The AI got an error."),
            thirdPartyLine = "$APP · Third-party, by $DEV"
        )
    }
}

@Composable
private fun ShadeLabel(text: String, dark: Boolean) {
    Text(
        text,
        fontSize = 12.sp,
        color = if (dark) Color(0xFF8E9099) else Color(0xFF6F7580),
        modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)
    )
}

@Composable
private fun ShadeNotification(
    dark: Boolean,
    title: String,
    lines: List<String>,
    thirdPartyLine: String?
) {
    val card = if (dark) Color(0xFF2C2C30) else Color.White
    val primary = if (dark) Color(0xFFE2E2E6) else Color(0xFF1A1C1E)
    val secondary = if (dark) Color(0xFF8E9099) else Color(0xFF6F7580)
    val action = if (dark) Color(0xFF8AB4F8) else Color(0xFF1A73E8)
    val divider = if (dark) Color(0xFF3C3C40) else Color(0xFFE0E0E4)
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = card)
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(action)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "Rouse Context",
                    fontSize = 12.sp,
                    color = secondary,
                    fontWeight = FontWeight.Medium
                )
                if (thirdPartyLine != null) {
                    Text(" · Third-party", fontSize = 12.sp, color = secondary)
                }
                Spacer(Modifier.weight(1f))
                Text("now", fontSize = 12.sp, color = secondary)
            }
            Spacer(Modifier.height(8.dp))
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = primary)
            Spacer(Modifier.height(2.dp))
            if (thirdPartyLine != null) {
                Text(thirdPartyLine, fontSize = 14.sp, color = secondary)
                Spacer(Modifier.height(2.dp))
            }
            lines.forEach { Text(it, fontSize = 14.sp, color = secondary, lineHeight = 18.sp) }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = divider, thickness = 0.5.dp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = {}) {
                    Text(
                        "MANAGE",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = action
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 5a / 5b. Audit
// ---------------------------------------------------------------------------

@Composable
private fun AuditHistoryMock() {
    MockScaffold("Audit History", back = false, bottomNav = 1) {
        Spacer(Modifier.height(16.dp))
        SectionHeader("Today")
        Card(Modifier.fillMaxWidth()) {
            Column {
                AuditRow(
                    "recipebox/search_recipes",
                    "1.4s",
                    "{query: \"lentils\"}",
                    "10:32 AM",
                    "Claude",
                    true
                )
                ListDivider()
                AuditRow("health/get_steps", "142ms", "{days: 7}", "10:31 AM", "Claude", false)
                ListDivider()
                AuditRow(
                    "recipebox/search_recipes",
                    "30.0s",
                    "{query: \"all\"}",
                    "10:29 AM",
                    "Claude",
                    true,
                    capNote = "Cut off: ran past 30 s, AI got an error"
                )
                ListDivider()
                AuditRow("recipebox/get_recipe", "220ms", "{id: 4411}", "10:28 AM", "Claude", true)
            }
        }
        Spacer(Modifier.height(16.dp))
        SectionHeader("Yesterday")
        Card(Modifier.fillMaxWidth()) {
            AuditRow("health/get_sleep", "89ms", "{days: 1}", "3:15 PM", "Claude Desktop", false)
        }
    }
}

@Composable
private fun AuditDetailMock() {
    MockScaffold("Audit Detail", back = true) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(20.dp))
            DetailField("Tool") {
                Text("recipebox/search_recipes", style = MaterialTheme.typography.headlineSmall)
            }
            DetailField("Provider") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIcon("R", RecipeBoxTint, size = 24)
                    Spacer(Modifier.width(8.dp))
                    Text(APP, style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(Modifier.height(4.dp))
                Attribution(DEV)
            }
            DetailField("Tool description") {
                Text(
                    "$APP says: “Search your saved recipes by ingredient, cuisine or title.”",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            DetailField("Timestamp") {
                Text("2026-11-30 10:32:04.118", style = MaterialTheme.typography.bodyLarge)
            }
            DetailField("Duration / size") {
                Text("1.4 s · response 38 KB", style = MaterialTheme.typography.bodyLarge)
            }
            DetailField("Arguments") { CodeBox("{\n  \"query\": \"lentils\",\n  \"limit\": 5\n}") }
            DetailField("Result") {
                CodeBox(
                    "{\n  \"recipes\": [\n    { \"id\": 4411, \"title\": \"Red lentil dal\" },\n    …\n  ]\n}"
                )
            }
        }
    }
}

@Composable
private fun DetailField(label: String, content: @Composable ColumnScope.() -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary
    )
    Spacer(Modifier.height(4.dp))
    Column(content = content)
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun CodeBox(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(16.dp)
    ) {
        Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    }
}

// ---------------------------------------------------------------------------
// 6b / 6c. Budget detail
// ---------------------------------------------------------------------------

@Composable
private fun BudgetDetailMock(d: BudgetDetail) {
    val ext = LocalExtendedColors.current
    MockScaffold(d.name, back = true) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(16.dp))
            if (d.developer != null && d.iconLetter != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(d.iconLetter, RecipeBoxTint, size = 32)
                    Spacer(Modifier.width(12.dp))
                    Attribution(d.developer)
                }
            } else {
                Text(
                    "Built in to Rouse Context",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(12.dp))
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = ext.warningContainer)
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = null,
                        tint = ext.onWarningContainer,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            "Misbehaving",
                            style = MaterialTheme.typography.labelMedium,
                            color = ext.onWarningContainer
                        )
                        Text(
                            d.headline,
                            style = MaterialTheme.typography.titleSmall,
                            color = ext.onWarningContainer
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            d.explanation,
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.onWarningContainer
                        )
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            SectionHeader("Last 20 calls")
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
                    Text("", Modifier.weight(1f))
                    Text(
                        "Now",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(96.dp),
                        textAlign = TextAlign.End
                    )
                    Text(
                        "Budget",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(64.dp),
                        textAlign = TextAlign.End
                    )
                }
                d.lines.forEach { BudgetRow(it) }
                Spacer(Modifier.height(8.dp))
            }
            Spacer(Modifier.height(20.dp))
            SectionHeader("Last errors")
            Card(Modifier.fillMaxWidth()) {
                if (d.errors.isEmpty()) {
                    Text(
                        "No errors in the last 20 calls.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    d.errors.forEachIndexed { i, (time, msg) ->
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                time,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (i < d.errors.lastIndex) ListDivider()
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "These numbers stay on this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun BudgetRow(line: BudgetLine) {
    val ext = LocalExtendedColors.current
    val valueColor = if (line.over) ext.warningAccent else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            line.label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        Text(
            line.value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (line.over) FontWeight.Bold else FontWeight.Normal,
            color = valueColor,
            modifier = Modifier.width(96.dp),
            textAlign = TextAlign.End
        )
        Text(
            line.budget,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(64.dp),
            textAlign = TextAlign.End
        )
    }
}

// ---------------------------------------------------------------------------
// 8b. Signing changed
// ---------------------------------------------------------------------------

@Composable
private fun SigningChangedMock() {
    val ext = LocalExtendedColors.current
    MockScaffold("Review $APP", back = true) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon("R", RecipeBoxTint, size = 56)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(APP, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(4.dp))
                    Attribution(DEV)
                }
            }
            Spacer(Modifier.height(16.dp))
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = ext.warningContainer)
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Default.PauseCircle,
                        contentDescription = null,
                        tint = ext.onWarningContainer,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            "Signing changed — review again",
                            style = MaterialTheme.typography.titleSmall,
                            color = ext.onWarningContainer
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "The app installed as $APP is now signed with a different " +
                                "certificate. It's paused, and AI clients get an error from it, " +
                                "until you decide.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.onWarningContainer
                        )
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            SectionHeader("Signing certificate (SHA-256)")
            KeyValue("When you enabled it", FP_SHORT, mono = true)
            Spacer(Modifier.height(8.dp))
            KeyValue("Now", FP_NEW_SHORT, mono = true)
            Spacer(Modifier.height(8.dp))
            KeyValue("Package", PKG, mono = true)
            Spacer(Modifier.height(16.dp))
            Text(
                "This is normal if $DEV moved to a new signing key, or you installed $APP " +
                    "from a different store. If you didn't expect it, keep it paused and " +
                    "uninstall the app.",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(12.dp))
            NotUsCard()
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = {}, modifier = Modifier.weight(1f)) { Text("Keep paused") }
            Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("Trust new key") }
        }
        Spacer(Modifier.height(16.dp))
    }
}
