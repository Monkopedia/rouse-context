package com.rousecontext.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.health.HealthWarning
import com.rousecontext.app.health.IntegrationHealthState
import com.rousecontext.app.ui.format.DisplayDateFormat
import com.rousecontext.app.ui.format.HealthFormat
import com.rousecontext.app.ui.theme.LocalExtendedColors
import com.rousecontext.mcp.core.CapHit
import com.rousecontext.mcp.core.ToolCallCaps
import com.rousecontext.mcp.health.CallSample
import com.rousecontext.mcp.health.HealthBudgets
import com.rousecontext.mcp.health.HealthStats

/**
 * Integration health (#844), built to the #845 mockups approved 2026-11-30:
 * the "Misbehaving" badge on a Home card, the details on the Manage page, and
 * the "Cut off" mark on an audit row.
 */

/** Home card trailing: the "Misbehaving" badge over a one-word reason. */
@Composable
fun MisbehavingTrailing(health: IntegrationHealthState) {
    Column(horizontalAlignment = Alignment.End) {
        WarningBadge(stringResource(R.string.health_misbehaving))
        val first = health.warnings.firstOrNull()
        if (first != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                stringResource(first.noteRes()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** The "Cut off" mark on an audit row for a call that hit a hard cap. */
@Composable
fun CapHitMarker(capHit: CapHit) {
    val text = when (capHit) {
        CapHit.TIMEOUT -> stringResource(
            R.string.audit_cut_off_timeout,
            HealthFormat.duration(ToolCallCaps.TIMEOUT_MS)
        )
        // An audit row doesn't carry the provider's own limit, so no size here.
        CapHit.RESPONSE_TOO_LARGE -> stringResource(R.string.audit_cut_off_too_large)
    }
    WarningBadge(text)
}

/**
 * Manage page: which budget is exceeded and why it matters, then the window's
 * numbers against each budget and the last errors. [responseCapBytes] is this
 * integration's own response cap: 4 MB for built-ins, a provider's declared
 * limit for third-party apps. [nowMs] dates the last errors ("Yesterday").
 */
@Composable
fun IntegrationHealthSection(
    health: IntegrationHealthState,
    thirdParty: Boolean,
    responseCapBytes: Int = ToolCallCaps.MAX_RESPONSE_BYTES,
    nowMs: Long = System.currentTimeMillis()
) {
    MisbehavingCard(health, thirdParty)
    val stats = health.stats ?: return
    Spacer(Modifier.height(20.dp))
    SectionHeader(
        pluralStringResource(R.plurals.health_behavior_header, stats.calls, stats.calls)
    )
    BehaviorCard(health.warnings, stats, thirdParty, Limits(responseCapBytes, nowMs))
}

/** Per-integration context for the numbers card. */
private class Limits(val responseCapBytes: Int, val nowMs: Long)

@Composable
private fun MisbehavingCard(health: IntegrationHealthState, thirdParty: Boolean) {
    val ext = LocalExtendedColors.current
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
                    stringResource(R.string.health_misbehaving),
                    style = MaterialTheme.typography.labelMedium,
                    color = ext.onWarningContainer
                )
                health.warnings.forEachIndexed { index, warning ->
                    if (index > 0) Spacer(Modifier.height(8.dp))
                    Text(
                        headline(warning, health.stats),
                        style = MaterialTheme.typography.titleSmall,
                        color = ext.onWarningContainer
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        explanation(warning, thirdParty),
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.onWarningContainer
                    )
                }
            }
        }
    }
}

@Composable
private fun headline(warning: HealthWarning, stats: HealthStats?): String = when (warning) {
    HealthWarning.SLOW -> stringResource(
        R.string.health_headline_slow,
        HealthFormat.duration(stats?.p95LatencyMs ?: 0)
    )
    HealthWarning.LARGE_RESPONSES -> stringResource(
        R.string.health_headline_large_responses,
        HealthFormat.bytes(stats?.avgResponseBytes ?: 0)
    )
    HealthWarning.ERRORS -> stringResource(
        R.string.health_headline_errors,
        stats?.errorsOrTimeouts ?: 0,
        stats?.calls ?: 0
    )
    HealthWarning.CANT_SAVE_HISTORY -> stringResource(R.string.health_headline_cant_save_history)
}

@Composable
private fun explanation(warning: HealthWarning, thirdParty: Boolean): String {
    val budget = when (warning) {
        HealthWarning.SLOW -> stringResource(
            R.string.health_explain_slow,
            HealthFormat.duration(HealthBudgets.P95_LATENCY_BUDGET_MS)
        )
        HealthWarning.LARGE_RESPONSES -> stringResource(
            R.string.health_explain_large_responses,
            HealthFormat.bytes(HealthBudgets.AVG_RESPONSE_BUDGET_BYTES)
        )
        HealthWarning.ERRORS -> stringResource(
            R.string.health_explain_errors,
            HealthBudgets.ERROR_RATE_BUDGET_PERCENT
        )
        HealthWarning.CANT_SAVE_HISTORY ->
            return stringResource(R.string.health_explain_cant_save_history)
    }
    val ours = if (thirdParty) null else stringResource(R.string.health_explain_builtin)
    val blocked = if (warning == HealthWarning.SLOW) {
        stringResource(
            R.string.health_explain_not_blocked_timeout,
            HealthFormat.duration(ToolCallCaps.TIMEOUT_MS)
        )
    } else {
        stringResource(R.string.health_explain_not_blocked)
    }
    return listOfNotNull(budget, ours, blocked).joinToString(" ")
}

@Composable
private fun BehaviorCard(
    warnings: List<HealthWarning>,
    stats: HealthStats,
    thirdParty: Boolean,
    limits: Limits
) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            Spacer(Modifier.weight(1f))
            ColumnLabel(stringResource(R.string.health_column_now), NOW_WIDTH)
            ColumnLabel(stringResource(R.string.health_column_budget), BUDGET_WIDTH)
        }
        BudgetRow(
            stringResource(R.string.health_row_p95),
            HealthFormat.duration(stats.p95LatencyMs),
            HealthFormat.duration(HealthBudgets.P95_LATENCY_BUDGET_MS),
            over = HealthWarning.SLOW in warnings
        )
        BudgetRow(
            stringResource(R.string.health_row_p50_max),
            stringResource(
                R.string.health_value_pair,
                HealthFormat.duration(stats.p50LatencyMs),
                HealthFormat.duration(stats.maxLatencyMs)
            ),
            stringResource(R.string.health_budget_none)
        )
        BudgetRow(
            stringResource(R.string.health_row_avg_response),
            HealthFormat.bytes(stats.avgResponseBytes),
            HealthFormat.bytes(HealthBudgets.AVG_RESPONSE_BUDGET_BYTES),
            over = HealthWarning.LARGE_RESPONSES in warnings
        )
        BudgetRow(
            stringResource(R.string.health_row_largest_response),
            HealthFormat.bytes(stats.maxResponseBytes),
            stringResource(
                R.string.health_budget_cap,
                HealthFormat.bytes(limits.responseCapBytes.toLong())
            )
        )
        BudgetRow(
            stringResource(R.string.health_row_errors),
            errorsValue(stats),
            stringResource(R.string.health_budget_percent, HealthBudgets.ERROR_RATE_BUDGET_PERCENT),
            over = HealthWarning.ERRORS in warnings
        )
        if (thirdParty) {
            // A death mid-call shows up both as a stopped call and a binder
            // death; the larger of the two counts it once.
            BudgetRow(
                stringResource(R.string.health_row_app_crashes),
                maxOf(stats.crashes, stats.binderDeaths).toString(),
                stringResource(R.string.health_budget_none)
            )
        }
        LastErrors(stats, limits)
        Text(
            stringResource(R.string.health_on_this_phone),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp)
        )
    }
}

@Composable
private fun errorsValue(stats: HealthStats): String = if (stats.errorsOrTimeouts == 0) {
    stringResource(R.string.health_value_errors_of, 0, stats.calls)
} else {
    stringResource(
        R.string.health_value_errors_of_percent,
        stats.errorsOrTimeouts,
        stats.calls,
        stats.errorsOrTimeouts * PERCENT / stats.calls
    )
}

@Composable
private fun LastErrors(stats: HealthStats, limits: Limits) {
    if (stats.recentErrors.isEmpty()) {
        Text(
            stringResource(R.string.health_no_errors, stats.calls),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, top = 4.dp)
        )
        return
    }
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
    Text(
        stringResource(R.string.health_last_errors),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, top = 8.dp)
    )
    stats.recentErrors.forEach { sample ->
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(
                errorLine(sample, limits.responseCapBytes),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                errorTime(sample.timestampMs, limits.nowMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun errorLine(sample: CallSample, responseCapBytes: Int): String = when (sample.capHit) {
    CapHit.TIMEOUT -> stringResource(
        R.string.health_error_timed_out,
        sample.toolName,
        HealthFormat.duration(ToolCallCaps.TIMEOUT_MS)
    )
    CapHit.RESPONSE_TOO_LARGE -> stringResource(
        R.string.health_error_too_large,
        sample.toolName,
        HealthFormat.bytes(responseCapBytes.toLong())
    )
    null -> stringResource(
        R.string.health_error_message,
        sample.toolName,
        sample.errorMessage.orEmpty()
    )
}

/** "10:41 AM" today, "Yesterday 8:02 PM", else "Apr 2 10:41 AM". */
@Composable
private fun errorTime(epochMillis: Long, nowMs: Long): String {
    val time = DisplayDateFormat.clockTime(epochMillis)
    return when (HealthFormat.daysAgo(epochMillis, nowMs, DisplayDateFormat.deviceZone())) {
        0L -> time
        1L -> "${stringResource(R.string.screen_audit_history_date_yesterday)} $time"
        else -> "${DisplayDateFormat.shortDate(epochMillis)} $time"
    }
}

@Composable
private fun ColumnLabel(text: String, width: Int) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.width(width.dp),
        textAlign = TextAlign.End
    )
}

@Composable
private fun BudgetRow(label: String, value: String, budget: String, over: Boolean = false) {
    val ext = LocalExtendedColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (over) FontWeight.Bold else FontWeight.Normal,
            color = if (over) ext.warningAccent else MaterialTheme.colorScheme.onSurface,
            // Unweighted and unwrapped: a long pair ("460 ms / 660 ms") takes
            // what it needs and the label wraps instead.
            modifier = Modifier.widthIn(min = NOW_WIDTH.dp),
            textAlign = TextAlign.End,
            softWrap = false
        )
        Text(
            budget,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(BUDGET_WIDTH.dp),
            textAlign = TextAlign.End
        )
    }
}

private fun HealthWarning.noteRes(): Int = when (this) {
    HealthWarning.SLOW -> R.string.health_note_slow
    HealthWarning.LARGE_RESPONSES -> R.string.health_note_large_responses
    HealthWarning.ERRORS -> R.string.health_note_errors
    HealthWarning.CANT_SAVE_HISTORY -> R.string.health_note_cant_save_history
}

private const val NOW_WIDTH = 104
private const val BUDGET_WIDTH = 72
private const val PERCENT = 100
