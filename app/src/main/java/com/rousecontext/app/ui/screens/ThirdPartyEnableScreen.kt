package com.rousecontext.app.ui.screens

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyEnableDetails
import com.rousecontext.app.ui.components.AppIconTile
import com.rousecontext.app.ui.components.ErrorState
import com.rousecontext.app.ui.components.LoadingIndicator
import com.rousecontext.app.ui.components.SectionHeader
import com.rousecontext.app.ui.components.SwitchRow
import com.rousecontext.app.ui.components.ThirdPartyChip
import com.rousecontext.app.ui.components.appBarColors
import com.rousecontext.app.ui.components.formattedSize
import com.rousecontext.app.ui.components.installSourceLong
import com.rousecontext.app.ui.components.shortFingerprint

/** Why enabling a provider was refused. */
enum class ThirdPartyEnableError { BLOCKED, NEEDS_UPDATE, NOT_FOUND, ID_COLLISION }

/** State of the third-party provider enable screen (#851). */
@Immutable
sealed interface ThirdPartyEnableUiState {
    data object Loading : ThirdPartyEnableUiState
    data object NotFound : ThirdPartyEnableUiState
    data class Loaded(
        val details: ThirdPartyEnableDetails,
        /** Default off (#843): the provider sees an opaque client id. */
        val shareClientName: Boolean = false,
        val enabling: Boolean = false,
        val error: ThirdPartyEnableError? = null
    ) : ThirdPartyEnableUiState
}

/**
 * Content-only enable screen, inside the persistent Scaffold. Shows what the
 * platform verifies about the app (install source, package, signing
 * certificate), the "separate app" statement, its declared response limit,
 * what it says it does, and the client-name toggle.
 */
@Composable
fun ThirdPartyEnableContent(
    state: ThirdPartyEnableUiState,
    onShareClientNameChange: (Boolean) -> Unit = {},
    onEnable: () -> Unit = {},
    onCancel: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    when (state) {
        ThirdPartyEnableUiState.Loading -> LoadingIndicator(modifier)
        ThirdPartyEnableUiState.NotFound -> ErrorState(
            message = stringResource(R.string.third_party_enable_gone),
            modifier = modifier
        )
        is ThirdPartyEnableUiState.Loaded -> LoadedEnable(
            state = state,
            onShareClientNameChange = onShareClientNameChange,
            onEnable = onEnable,
            onCancel = onCancel,
            modifier = modifier
        )
    }
}

@Composable
private fun LoadedEnable(
    state: ThirdPartyEnableUiState.Loaded,
    onShareClientNameChange: (Boolean) -> Unit,
    onEnable: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val details = state.details
    val name = details.app.name
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconTile(details.app, size = 56.dp)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(name, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(4.dp))
                    ThirdPartyChip()
                }
            }
            Spacer(Modifier.height(16.dp))
            NotPartOfRouseCard(name)
            Spacer(Modifier.height(20.dp))
            SectionHeader(stringResource(R.string.third_party_enable_about))
            KeyValue(
                stringResource(R.string.third_party_enable_install_source),
                installSourceLong(details.app.installSource)
            )
            Spacer(Modifier.height(8.dp))
            KeyValue(
                stringResource(R.string.third_party_enable_package),
                details.app.packageName,
                mono = true
            )
            Spacer(Modifier.height(8.dp))
            KeyValue(
                stringResource(R.string.third_party_enable_certificate),
                details.signingCerts.map { shortFingerprint(it) }.joinToString("\n"),
                mono = true
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.third_party_enable_certificate_note, name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(20.dp))
            SectionHeader(stringResource(R.string.third_party_enable_limits))
            Text(
                stringResource(
                    R.string.third_party_enable_limit,
                    formattedSize(details.responseLimitBytes.toLong())
                ),
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.third_party_enable_limit_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (details.description.isNotBlank()) {
                Spacer(Modifier.height(20.dp))
                SectionHeader(stringResource(R.string.third_party_enable_what_it_says))
                Text(
                    stringResource(R.string.third_party_says_quoted, name, details.description),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Spacer(Modifier.height(12.dp))
        }
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            Box(Modifier.padding(vertical = 4.dp)) {
                ShareClientNameToggle(
                    appName = name,
                    checked = state.shareClientName,
                    onCheckedChange = onShareClientNameChange
                )
            }
        }
        val problem = enableProblem(state)
        if (problem != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                problem,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.common_cancel))
            }
            Button(
                onClick = onEnable,
                enabled = !state.enabling && details.condition == ThirdPartyCondition.Ready,
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.common_enable))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** The refusal to show under the toggle, from the last attempt or the provider's condition. */
@Composable
private fun enableProblem(state: ThirdPartyEnableUiState.Loaded): String? {
    val name = state.details.app.name
    val error = state.error ?: when (state.details.condition) {
        is ThirdPartyCondition.Blocked -> ThirdPartyEnableError.BLOCKED
        ThirdPartyCondition.NeedsUpdate -> ThirdPartyEnableError.NEEDS_UPDATE
        else -> null
    } ?: return null
    return stringResource(
        when (error) {
            ThirdPartyEnableError.BLOCKED -> R.string.third_party_enable_failed_blocked
            ThirdPartyEnableError.NEEDS_UPDATE -> R.string.third_party_enable_failed_needs_update
            ThirdPartyEnableError.NOT_FOUND -> R.string.third_party_enable_not_found
            ThirdPartyEnableError.ID_COLLISION -> R.string.third_party_enable_failed_collision
        },
        name
    )
}

@Composable
private fun NotPartOfRouseCard(appName: String) {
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
                stringResource(R.string.third_party_not_us, appName),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

/** A label above a value, as on the enable and review screens. */
@Composable
internal fun ColumnScope.KeyValue(key: String, value: String, mono: Boolean = false) {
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

/** "Share your AI client's name with this app" (#843): off by default. */
@Composable
internal fun ShareClientNameToggle(
    appName: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    SwitchRow(
        title = stringResource(R.string.third_party_share_name_title),
        checked = checked,
        onCheckedChange = onCheckedChange,
        subtitle = if (checked) {
            stringResource(R.string.third_party_share_name_on, appName)
        } else {
            stringResource(R.string.third_party_share_name_off, appName)
        }
    )
}

/** Full-screen variant with its own top bar, for previews and screenshots. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThirdPartyEnableScreen(
    state: ThirdPartyEnableUiState,
    onShareClientNameChange: (Boolean) -> Unit = {},
    onEnable: () -> Unit = {},
    onCancel: () -> Unit = {}
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val name = (state as? ThirdPartyEnableUiState.Loaded)?.details?.app?.name
                    Text(
                        if (name != null) {
                            stringResource(R.string.third_party_enable_title, name)
                        } else {
                            stringResource(R.string.destination_title_add_integration)
                        }
                    )
                },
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
        ThirdPartyEnableContent(
            state = state,
            onShareClientNameChange = onShareClientNameChange,
            onEnable = onEnable,
            onCancel = onCancel,
            modifier = Modifier.padding(padding)
        )
    }
}
