package com.rousecontext.app.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.health.IntegrationHealthState
import com.rousecontext.app.ui.components.MisbehavingTrailing
import com.rousecontext.app.ui.format.HealthFormat
import com.rousecontext.app.ui.navigation.ConfigureNavBar

/** One integration on the debug health screen. */
@Immutable
data class HealthDebugRow(val id: String, val name: String, val health: IntegrationHealthState)

/**
 * Debug builds only (#844): every integration's numbers over its window, so a
 * built-in drifting toward a budget is easy to check. Reached from Settings >
 * Developer. Developer-facing, so the labels are terse and not translated.
 */
@Composable
fun IntegrationHealthDebugContent(rows: List<HealthDebugRow>, onBack: () -> Unit = {}) {
    ConfigureNavBar(
        title = stringResource(R.string.health_debug_title),
        showBackButton = true,
        showBottomBar = false,
        showTopBar = true,
        onBackPressed = onBack
    )
    IntegrationHealthDebugBody(rows)
}

@Composable
fun IntegrationHealthDebugBody(rows: List<HealthDebugRow>, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(Modifier.height(16.dp))
        if (rows.isEmpty()) {
            Text(
                stringResource(R.string.health_debug_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        rows.forEach { row ->
            DebugCard(row)
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun DebugCard(row: HealthDebugRow) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.titleSmall)
                    Text(
                        row.id,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (row.health.isMisbehaving) MisbehavingTrailing(row.health)
            }
            val s = row.health.stats ?: return@Column
            Spacer(Modifier.height(8.dp))
            val d = HealthFormat::duration
            val b = HealthFormat::bytes
            listOf(
                "calls" to "${s.calls}",
                "latency p50/p95/max" to
                    "${d(s.p50LatencyMs)} / ${d(s.p95LatencyMs)} / ${d(s.maxLatencyMs)}",
                "request avg/max" to "${b(s.avgRequestBytes)} / ${b(s.maxRequestBytes)}",
                "response avg/max" to "${b(s.avgResponseBytes)} / ${b(s.maxResponseBytes)}",
                "errors / timeouts" to "${s.errors} / ${s.timeouts}",
                "cap hits" to "${s.capHits}",
                "crashes / binder deaths" to "${s.crashes} / ${s.binderDeaths}"
            ).forEach { (label, value) ->
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        value,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}
