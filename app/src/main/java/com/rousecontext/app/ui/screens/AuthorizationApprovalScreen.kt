package com.rousecontext.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyApp
import com.rousecontext.app.ui.components.AppIconTile
import com.rousecontext.app.ui.components.ErrorState
import com.rousecontext.app.ui.components.LoadingIndicator
import com.rousecontext.app.ui.components.ThirdPartySourceLine
import com.rousecontext.app.ui.components.appBarColors
import com.rousecontext.app.ui.theme.RouseContextTheme
import com.rousecontext.app.ui.theme.SuccessGreen

@Immutable
data class AuthorizationApprovalItem(
    val displayCode: String,
    val integration: String,
    /** Set when the integration is a third-party provider (#851). */
    val thirdParty: ThirdPartyApp? = null
)

/**
 * UI state for the authorization approval screen.
 */
sealed interface AuthorizationApprovalUiState {
    data object Loading : AuthorizationApprovalUiState
    data class Loaded(val pendingRequests: List<AuthorizationApprovalItem>) :
        AuthorizationApprovalUiState
    data class Error(val message: String) : AuthorizationApprovalUiState
}

/**
 * Content-only variant used inside the persistent Scaffold in AppNavigation.
 *
 * Previously this screen nested its own Scaffold + TopAppBar inside the
 * persistent Scaffold from AppNavigation, which double-applied window insets
 * and produced a stale title (#68 renamed "Approve Connection" to
 * "Approve AI Client" but #64 later added the inner Scaffold with the old
 * string). Following the pattern used by every other screen, the Content
 * composable renders only the body; the wrapper Screen composable is kept
 * for @Preview usage.
 */
@Composable
fun AuthorizationApprovalContent(
    uiState: AuthorizationApprovalUiState,
    onApprove: (String) -> Unit = {},
    onDeny: (String) -> Unit = {},
    onRetry: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Surface(modifier = modifier.fillMaxSize()) {
        when (uiState) {
            is AuthorizationApprovalUiState.Loading -> LoadingIndicator()
            is AuthorizationApprovalUiState.Error -> ErrorState(
                message = uiState.message,
                onRetry = onRetry
            )
            is AuthorizationApprovalUiState.Loaded -> LoadedAuthorizationApproval(
                pendingRequests = uiState.pendingRequests,
                onApprove = onApprove,
                onDeny = onDeny
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuthorizationApprovalScreen(
    pendingRequests: List<AuthorizationApprovalItem> = emptyList(),
    onApprove: (String) -> Unit = {},
    onDeny: (String) -> Unit = {},
    onBack: () -> Unit = {}
) {
    AuthorizationApprovalScreen(
        uiState = AuthorizationApprovalUiState.Loaded(pendingRequests),
        onApprove = onApprove,
        onDeny = onDeny,
        onBack = onBack
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuthorizationApprovalScreen(
    uiState: AuthorizationApprovalUiState,
    onApprove: (String) -> Unit = {},
    onDeny: (String) -> Unit = {},
    onRetry: () -> Unit = {},
    onBack: () -> Unit = {}
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.screen_auth_approval_title)) },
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
        AuthorizationApprovalContent(
            uiState = uiState,
            onApprove = onApprove,
            onDeny = onDeny,
            onRetry = onRetry,
            modifier = Modifier.padding(padding)
        )
    }
}

@Composable
private fun LoadedAuthorizationApproval(
    pendingRequests: List<AuthorizationApprovalItem>,
    onApprove: (String) -> Unit,
    onDeny: (String) -> Unit
) {
    if (pendingRequests.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(dimensionResource(R.dimen.spacing_xxl)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(R.string.screen_auth_approval_empty_title),
                style = MaterialTheme.typography.headlineMedium
            )
            Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_lg)))
            Text(
                text = stringResource(R.string.screen_auth_approval_empty_description),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else {
        val request = pendingRequests.first()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(dimensionResource(R.dimen.spacing_xxl)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (pendingRequests.size > 1) {
                Text(
                    text = stringResource(
                        R.string.screen_auth_approval_counter,
                        1,
                        pendingRequests.size
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_lg)))
            }
            AuthorizationRequestCard(
                request = request,
                onApprove = onApprove,
                onDeny = onDeny
            )
        }
    }
}

@Composable
private fun AuthorizationRequestCard(
    request: AuthorizationApprovalItem,
    onApprove: (String) -> Unit,
    onDeny: (String) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(dimensionResource(R.dimen.spacing_xl)),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val app = request.thirdParty
            if (app == null) {
                Text(
                    text = request.integration,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIconTile(app, size = APPROVAL_ICON_SIZE)
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = app.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                ThirdPartySourceLine(app.installSource)
            }

            Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_lg)))

            Text(
                text = request.displayCode,
                style = MaterialTheme.typography.displaySmall,
                fontFamily = FontFamily.Monospace
            )

            Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_md)))

            Text(
                text = stringResource(R.string.screen_auth_approval_confirm_code),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (app != null) {
                Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_sm)))
                Text(
                    text = stringResource(R.string.third_party_approval_note, app.name),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(dimensionResource(R.dimen.spacing_xl)))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(dimensionResource(R.dimen.spacing_md))
            ) {
                OutlinedButton(
                    onClick = { onDeny(request.displayCode) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                    )
                ) {
                    Text(stringResource(R.string.screen_auth_approval_deny))
                }
                Button(
                    onClick = { onApprove(request.displayCode) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SuccessGreen,
                        contentColor = Color.White
                    )
                ) {
                    Text(stringResource(R.string.screen_auth_approval_approve))
                }
            }
        }
    }
}

private val APPROVAL_ICON_SIZE = 28.dp

// --- Previews ---

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuthorizationApprovalEmptyPreview() {
    RouseContextTheme(darkTheme = true) {
        AuthorizationApprovalScreen()
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuthorizationApprovalLoadingPreview() {
    RouseContextTheme(darkTheme = true) {
        AuthorizationApprovalScreen(uiState = AuthorizationApprovalUiState.Loading)
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuthorizationApprovalErrorPreview() {
    RouseContextTheme(darkTheme = true) {
        AuthorizationApprovalScreen(
            uiState = AuthorizationApprovalUiState.Error(
                "Could not load pending requests."
            )
        )
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuthorizationApprovalSinglePreview() {
    RouseContextTheme(darkTheme = true) {
        AuthorizationApprovalScreen(
            pendingRequests = listOf(
                AuthorizationApprovalItem(
                    displayCode = "AB3X-9K2F",
                    integration = "Health Connect"
                )
            )
        )
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun AuthorizationApprovalMultiplePreview() {
    RouseContextTheme(darkTheme = true) {
        AuthorizationApprovalScreen(
            pendingRequests = listOf(
                AuthorizationApprovalItem(
                    displayCode = "AB3X-9K2F",
                    integration = "Health Connect"
                ),
                AuthorizationApprovalItem(
                    displayCode = "7YMN-4HPQ",
                    integration = "Notifications"
                ),
                AuthorizationApprovalItem(
                    displayCode = "ZXCV-1234",
                    integration = "Usage Stats"
                )
            )
        )
    }
}

@Preview(
    showBackground = true,
    showSystemUi = true,
    uiMode = Configuration.UI_MODE_NIGHT_NO
)
@Composable
fun AuthorizationApprovalWithRequestsLightPreview() {
    RouseContextTheme(darkTheme = false) {
        AuthorizationApprovalScreen(
            pendingRequests = listOf(
                AuthorizationApprovalItem(
                    displayCode = "AB3X-9K2F",
                    integration = "Health Connect"
                )
            )
        )
    }
}
