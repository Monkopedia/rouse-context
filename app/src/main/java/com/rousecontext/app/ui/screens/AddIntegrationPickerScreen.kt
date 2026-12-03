package com.rousecontext.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyPickerEntry
import com.rousecontext.app.ui.components.AppIconTile
import com.rousecontext.app.ui.components.BuiltInIconTile
import com.rousecontext.app.ui.components.SectionHeader
import com.rousecontext.app.ui.components.ThirdPartySourceLine
import com.rousecontext.app.ui.components.appBarColors
import com.rousecontext.app.ui.theme.RouseContextTheme

enum class PickerIntegrationState { AVAILABLE }

@Immutable
data class PickerIntegration(
    val id: String,
    val name: String,
    val description: String,
    val state: PickerIntegrationState
)

/**
 * Content-only variant used inside the persistent Scaffold in AppNavigation.
 *
 * Built-in integrations come first; installed third-party providers follow
 * under "From other apps" (#851). A provider that needs an update or is on the
 * relay blocklist is greyed out and can't be opened.
 */
@Composable
fun AddIntegrationPickerContent(
    integrations: List<PickerIntegration> = emptyList(),
    onSetUp: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    thirdParty: List<ThirdPartyPickerEntry> = emptyList(),
    onThirdParty: (packageName: String) -> Unit = {}
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = dimensionResource(R.dimen.spacing_lg))
    ) {
        item { Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_sm))) }
        items(integrations, key = { it.id }) { integration ->
            BuiltInPickerCard(integration = integration, onClick = { onSetUp(integration.id) })
        }
        if (thirdParty.isNotEmpty()) {
            item {
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_lg)))
                SectionHeader(stringResource(R.string.third_party_picker_section))
                Text(
                    stringResource(R.string.third_party_picker_section_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_sm)))
            }
            items(thirdParty, key = { it.app.packageName }) { entry ->
                ThirdPartyPickerCard(
                    entry = entry,
                    onClick = { onThirdParty(entry.app.packageName) }
                )
            }
        }
        item { Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_lg))) }
    }
}

@Composable
private fun BuiltInPickerCard(integration: PickerIntegration, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = dimensionResource(R.dimen.spacing_xs))
            .clickable(onClick = onClick),
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    ) {
        Row(
            modifier = Modifier.padding(dimensionResource(R.dimen.spacing_lg)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BuiltInIconTile(integration.id)
            Spacer(modifier = Modifier.width(dimensionResource(R.dimen.spacing_md)))
            Column {
                Text(
                    text = integration.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = integration.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ThirdPartyPickerCard(entry: ThirdPartyPickerEntry, onClick: () -> Unit) {
    val enabled = entry.canEnable
    val alpha = if (enabled) 1f else DISABLED_ALPHA
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = dimensionResource(R.dimen.spacing_xs))
            .clickable(enabled = enabled, onClick = onClick),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = BORDER_ALPHA)
        )
    ) {
        Column(modifier = Modifier.padding(dimensionResource(R.dimen.spacing_lg))) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.alpha(alpha)
            ) {
                AppIconTile(entry.app)
                Spacer(modifier = Modifier.width(dimensionResource(R.dimen.spacing_md)))
                Column(modifier = Modifier.weight(1f)) {
                    Text(entry.app.name, style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(2.dp))
                    ThirdPartySourceLine(entry.app.installSource)
                }
            }
            if (entry.description.isNotBlank()) {
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_sm)))
                Text(
                    stringResource(R.string.third_party_says, entry.app.name, entry.description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.alpha(alpha)
                )
            }
            val note = when (val condition = entry.condition) {
                ThirdPartyCondition.NeedsUpdate ->
                    Icons.Default.SystemUpdate to
                        stringResource(R.string.third_party_needs_update_note)
                is ThirdPartyCondition.Blocked ->
                    Icons.Default.Block to (
                        condition.reason?.let {
                            stringResource(R.string.third_party_blocked_note_reason, it)
                        } ?: stringResource(R.string.third_party_blocked_note)
                        )
                else -> null
            }
            if (note != null) {
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_sm)))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        note.first,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(dimensionResource(R.dimen.spacing_sm)))
                    Text(
                        note.second,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

private const val DISABLED_ALPHA = 0.45f
private const val BORDER_ALPHA = 0.5f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddIntegrationPickerScreen(
    integrations: List<PickerIntegration> = emptyList(),
    onSetUp: (String) -> Unit = {},
    onCancel: () -> Unit = {},
    thirdParty: List<ThirdPartyPickerEntry> = emptyList(),
    onThirdParty: (String) -> Unit = {}
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.screen_add_integration_title)) },
                colors = appBarColors(),
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        AddIntegrationPickerContent(
            integrations = integrations,
            onSetUp = onSetUp,
            modifier = Modifier.padding(padding),
            thirdParty = thirdParty,
            onThirdParty = onThirdParty
        )
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AddIntegrationPickerPreview() {
    RouseContextTheme(darkTheme = true) {
        AddIntegrationPickerScreen(
            integrations = listOf(
                PickerIntegration(
                    id = "notifications",
                    name = "Notifications",
                    description = "Let AI clients read your notifications",
                    state = PickerIntegrationState.AVAILABLE
                ),
                PickerIntegration(
                    id = "outreach",
                    name = "Outreach",
                    description = "Let AI clients send messages on your behalf",
                    state = PickerIntegrationState.AVAILABLE
                ),
                PickerIntegration(
                    id = "usage",
                    name = "Usage Stats",
                    description = "Let AI see your app usage patterns and screen time",
                    state = PickerIntegrationState.AVAILABLE
                ),
                PickerIntegration(
                    id = "health",
                    name = "Health Connect",
                    description = "Share step count, heart rate, and sleep data with AI clients",
                    state = PickerIntegrationState.AVAILABLE
                )
            )
        )
    }
}
