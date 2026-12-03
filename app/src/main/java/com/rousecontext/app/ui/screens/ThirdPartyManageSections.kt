package com.rousecontext.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyProvider
import com.rousecontext.app.ui.components.AppIconTile
import com.rousecontext.app.ui.components.BuiltInIconTile
import com.rousecontext.app.ui.components.SectionHeader
import com.rousecontext.app.ui.components.ThirdPartySourceLine
import com.rousecontext.app.ui.components.installSourceLong
import com.rousecontext.app.ui.components.shortFingerprint
import com.rousecontext.app.ui.theme.LocalExtendedColors

/**
 * The Manage page header (#851, approved in #845): the integration's icon,
 * then the "Third-party" chip and install source for a provider, or "Built in
 * to Rouse Context" for a built-in. A provider that needs an update or is
 * blocked gets an explanation card under it.
 */
@Composable
internal fun ManageHeader(state: IntegrationManageState) {
    val provider = state.thirdParty
    if (provider == null && state.integrationId.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (provider != null) {
            AppIconTile(provider.app)
        } else {
            BuiltInIconTile(state.integrationId)
        }
        Spacer(Modifier.width(dimensionResource(R.dimen.spacing_md)))
        if (provider != null) {
            ThirdPartySourceLine(provider.app.installSource)
        } else {
            Text(
                stringResource(R.string.third_party_built_in),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    Spacer(Modifier.height(dimensionResource(R.dimen.spacing_lg)))
    when (val condition = provider?.condition) {
        ThirdPartyCondition.NeedsUpdate -> {
            ConditionCard(
                icon = Icons.Default.SystemUpdate,
                title = stringResource(R.string.third_party_manage_update_title),
                body = stringResource(R.string.third_party_manage_update_body, provider.app.name)
            )
            Spacer(Modifier.height(dimensionResource(R.dimen.spacing_lg)))
        }
        is ThirdPartyCondition.Blocked -> {
            ConditionCard(
                icon = Icons.Default.Block,
                title = stringResource(R.string.third_party_manage_blocked_title),
                body = stringResource(R.string.third_party_manage_blocked_body, provider.app.name),
                detail = condition.reason?.let {
                    stringResource(R.string.third_party_manage_blocked_reason, it)
                },
                container = MaterialTheme.colorScheme.errorContainer,
                content = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(Modifier.height(dimensionResource(R.dimen.spacing_lg)))
        }
        else -> Unit
    }
}

@Composable
private fun ConditionCard(
    icon: ImageVector,
    title: String,
    body: String,
    detail: String? = null,
    container: Color = LocalExtendedColors.current.warningContainer,
    content: Color = LocalExtendedColors.current.onWarningContainer
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container)
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(12.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall, color = content)
                Spacer(Modifier.height(4.dp))
                Text(body, style = MaterialTheme.typography.bodySmall, color = content)
                if (detail != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = content)
                }
            }
        }
    }
}

/**
 * "Signing changed — review again" (#843): the provider is paused because the
 * installed app is signed by a different certificate. The only choices are
 * to leave it paused or disable it; using it again means re-adding it from
 * Add Integration and checking the new certificate.
 */
@Composable
internal fun ThirdPartySigningReview(
    provider: ThirdPartyProvider,
    condition: ThirdPartyCondition.SigningChanged,
    onLeavePaused: () -> Unit,
    onDisable: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = LocalExtendedColors.current
    val name = provider.app.name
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
                AppIconTile(provider.app, size = 56.dp)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(name, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(4.dp))
                    ThirdPartySourceLine(provider.app.installSource)
                }
            }
            Spacer(Modifier.height(16.dp))
            ConditionCard(
                icon = Icons.Default.PauseCircle,
                title = stringResource(R.string.third_party_review_banner_title),
                body = stringResource(R.string.third_party_review_banner_body, name),
                container = ext.warningContainer,
                content = ext.onWarningContainer
            )
            Spacer(Modifier.height(20.dp))
            SectionHeader(stringResource(R.string.third_party_enable_certificate))
            KeyValue(
                stringResource(R.string.third_party_review_when_added),
                fingerprints(condition.pinnedCert),
                mono = true
            )
            Spacer(Modifier.height(8.dp))
            KeyValue(
                stringResource(R.string.third_party_review_now),
                condition.currentCert?.let { fingerprints(it) }
                    ?: stringResource(R.string.third_party_review_now_unknown),
                mono = true
            )
            Spacer(Modifier.height(8.dp))
            KeyValue(
                stringResource(R.string.third_party_enable_package),
                provider.app.packageName,
                mono = true
            )
            Spacer(Modifier.height(8.dp))
            KeyValue(
                stringResource(R.string.third_party_enable_install_source),
                installSourceLong(provider.app.installSource)
            )
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.third_party_review_explanation),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onLeavePaused, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.third_party_review_leave_paused))
            }
            Button(
                onClick = onDisable,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) {
                Text(stringResource(R.string.third_party_review_disable))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** A pin can hold several comma-joined signers; one short fingerprint per line. */
@Composable
private fun fingerprints(pin: String): String =
    pin.split(',').filter { it.isNotBlank() }.map { shortFingerprint(it) }.joinToString("\n")
