package com.rousecontext.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyApp
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.ui.components.AppIconTile
import com.rousecontext.app.ui.components.ErrorState
import com.rousecontext.app.ui.components.LoadingIndicator
import com.rousecontext.app.ui.components.ThirdPartyChip
import com.rousecontext.app.ui.components.ThirdPartySourceLine
import com.rousecontext.app.ui.components.appBarColors
import com.rousecontext.app.ui.components.text
import com.rousecontext.app.ui.format.DisplayDateFormat
import com.rousecontext.app.ui.theme.RouseContextTheme

/**
 * UI state for the audit detail screen: loading from Room, loaded with details,
 * or not found (entry was deleted or id is invalid).
 */
sealed interface AuditDetailUiState {
    data object Loading : AuditDetailUiState
    data object NotFound : AuditDetailUiState
    data class Loaded(val data: AuditDetailState) : AuditDetailUiState
}

@Immutable
data class AuditDetailState(
    val toolName: String = "",
    val provider: String = "",
    val timestampMillis: Long = 0L,
    val durationMs: Long = 0L,
    val argumentsJson: String? = null,
    val resultJson: String? = null,
    /** Set when the call went to a third-party provider (#851) that is still enabled. */
    val thirdParty: ThirdPartyApp? = null,
    /**
     * Set for any third-party provider (#880): how to name it when [thirdParty]
     * is null because it was disabled or uninstalled.
     */
    val thirdPartyLabel: ThirdPartyLabel? = null,
    /** That provider's description of the tool, shown as its claim. */
    val toolDescription: String? = null
)

/**
 * Content-only variant used inside the persistent Scaffold in AppNavigation.
 */
@Composable
fun AuditDetailContent(
    uiState: AuditDetailUiState = AuditDetailUiState.Loading,
    modifier: Modifier = Modifier
) {
    AuditDetailBody(uiState = uiState, modifier = modifier)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuditDetailScreen(
    uiState: AuditDetailUiState = AuditDetailUiState.Loading,
    onBack: () -> Unit = {}
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.screen_audit_detail_title)) },
                colors = appBarColors(),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        AuditDetailBody(uiState = uiState, modifier = Modifier.padding(padding))
    }
}

@Composable
private fun AuditDetailBody(uiState: AuditDetailUiState, modifier: Modifier = Modifier) {
    when (uiState) {
        is AuditDetailUiState.Loading -> LoadingIndicator(modifier = modifier)
        is AuditDetailUiState.NotFound -> ErrorState(
            message = stringResource(R.string.screen_audit_detail_not_found),
            modifier = modifier
        )
        is AuditDetailUiState.Loaded -> LoadedAuditDetail(
            state = uiState.data,
            modifier = modifier
        )
    }
}

@Composable
private fun LoadedAuditDetail(state: AuditDetailState, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = dimensionResource(R.dimen.spacing_lg))
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_lg)))

        val unknownTimestamp = stringResource(R.string.screen_audit_detail_timestamp_unknown)
        val nonePlaceholder = stringResource(R.string.screen_audit_detail_none)

        // Tool name & provider
        DetailSection(label = stringResource(R.string.screen_audit_detail_tool)) {
            Text(
                text = state.toolName,
                style = MaterialTheme.typography.headlineSmall
            )
        }

        DetailSection(label = stringResource(R.string.screen_audit_detail_provider)) {
            val app = state.thirdParty
            val label = state.thirdPartyLabel
            if (app == null && label != null) {
                // #880: disabled or uninstalled. Named as in the activity
                // rows, never by its ext-<hash> id.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ThirdPartyChip()
                    Spacer(modifier = Modifier.width(dimensionResource(R.dimen.spacing_sm)))
                    Text(text = label.text(), style = MaterialTheme.typography.bodyLarge)
                }
            } else if (app == null) {
                Text(
                    text = state.provider,
                    style = MaterialTheme.typography.bodyLarge
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIconTile(app, size = PROVIDER_ICON_SIZE)
                    Spacer(modifier = Modifier.width(dimensionResource(R.dimen.spacing_sm)))
                    Text(text = app.name, style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_xs)))
                ThirdPartySourceLine(app.installSource)
            }
        }

        val app = state.thirdParty
        if (app != null && !state.toolDescription.isNullOrBlank()) {
            DetailSection(label = stringResource(R.string.third_party_audit_tool_description)) {
                Text(
                    text = stringResource(
                        R.string.third_party_says_quoted,
                        app.name,
                        state.toolDescription
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // Timestamp
        DetailSection(label = stringResource(R.string.screen_audit_detail_timestamp)) {
            Text(
                text = formatTimestamp(state.timestampMillis, unknownTimestamp),
                style = MaterialTheme.typography.bodyLarge
            )
        }

        // Duration
        DetailSection(label = stringResource(R.string.screen_audit_detail_duration)) {
            Text(
                text = stringResource(
                    R.string.screen_audit_detail_duration_ms,
                    state.durationMs
                ),
                style = MaterialTheme.typography.bodyLarge
            )
        }

        // Arguments
        DetailSection(label = stringResource(R.string.screen_audit_detail_arguments)) {
            CodeBlock(
                text = formatJsonOrRaw(state.argumentsJson, nonePlaceholder),
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Result
        DetailSection(label = stringResource(R.string.screen_audit_detail_result)) {
            CodeBlock(
                text = formatJsonOrRaw(state.resultJson, nonePlaceholder),
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_xl)))
    }
}

@Composable
private fun DetailSection(label: String, content: @Composable () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(
            top = dimensionResource(R.dimen.spacing_lg),
            bottom = dimensionResource(R.dimen.spacing_xs)
        )
    )
    content()
}

@Composable
private fun CodeBlock(text: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier
                .padding(dimensionResource(R.dimen.spacing_md))
                .horizontalScroll(rememberScrollState())
        )
    }
}

private val PROVIDER_ICON_SIZE = 24.dp

private fun formatTimestamp(millis: Long, unknownLabel: String): String {
    if (millis == 0L) return unknownLabel
    return DisplayDateFormat.auditTimestamp(millis)
}

private fun formatJsonOrRaw(json: String?, noneLabel: String): String {
    if (json.isNullOrBlank()) return noneLabel
    // Simple pretty-print: indent by inserting newlines after { and , and before }
    return try {
        prettyPrintJson(json)
    } catch (_: Exception) {
        json
    }
}

/**
 * Minimal JSON pretty-printer that avoids pulling in a full JSON library
 * just for display purposes. Handles nested braces and arrays.
 */
private fun prettyPrintJson(json: String): String {
    val sb = StringBuilder()
    var indent = 0
    var inString = false
    var escaped = false
    for (ch in json) {
        when {
            escaped -> {
                sb.append(ch)
                escaped = false
            }
            ch == '\\' && inString -> {
                sb.append(ch)
                escaped = true
            }
            ch == '"' -> {
                inString = !inString
                sb.append(ch)
            }
            inString -> sb.append(ch)
            else -> appendStructural(sb, ch, indent).also { indent = it }
        }
    }
    return sb.toString()
}

private fun appendStructural(sb: StringBuilder, ch: Char, indent: Int): Int {
    var level = indent
    when (ch) {
        '{', '[' -> {
            sb.append(ch)
            level++
            sb.append('\n')
            repeat(level) { sb.append("  ") }
        }
        '}', ']' -> {
            level--
            sb.append('\n')
            repeat(level) { sb.append("  ") }
            sb.append(ch)
        }
        ',' -> {
            sb.append(ch)
            sb.append('\n')
            repeat(level) { sb.append("  ") }
        }
        ':' -> sb.append(": ")
        ' ', '\n', '\r', '\t' -> {} // skip whitespace
        else -> sb.append(ch)
    }
    return level
}

// --- Previews ---

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuditDetailPreview() {
    RouseContextTheme(darkTheme = true) {
        AuditDetailScreen(
            uiState = AuditDetailUiState.Loaded(
                AuditDetailState(
                    toolName = "health/get_steps",
                    provider = "health",
                    timestampMillis = System.currentTimeMillis(),
                    durationMs = 142,
                    argumentsJson = """{"days":7,"metric":"steps"}""",
                    resultJson = """{"total":52340,"average":7477}"""
                )
            )
        )
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuditDetailLoadingPreview() {
    RouseContextTheme(darkTheme = true) {
        AuditDetailScreen(uiState = AuditDetailUiState.Loading)
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuditDetailNotFoundPreview() {
    RouseContextTheme(darkTheme = true) {
        AuditDetailScreen(uiState = AuditDetailUiState.NotFound)
    }
}

@Preview(
    showBackground = true,
    showSystemUi = true,
    uiMode = Configuration.UI_MODE_NIGHT_NO
)
@Composable
fun AuditDetailLightPreview() {
    RouseContextTheme(darkTheme = false) {
        AuditDetailScreen(
            uiState = AuditDetailUiState.Loaded(
                AuditDetailState(
                    toolName = "health/get_heart_rate",
                    provider = "health",
                    timestampMillis = System.currentTimeMillis(),
                    durationMs = 201,
                    argumentsJson = """{"days":7}""",
                    resultJson = null
                )
            )
        )
    }
}
