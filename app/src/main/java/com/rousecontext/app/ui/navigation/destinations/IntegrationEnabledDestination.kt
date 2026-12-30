package com.rousecontext.app.ui.navigation.destinations

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.rousecontext.api.McpIntegration
import com.rousecontext.app.McpUrlProvider
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.ui.navigation.ConfigureNavBar
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.screens.IntegrationEnabledContent
import com.rousecontext.app.ui.screens.IntegrationEnabledState
import com.rousecontext.app.ui.screens.IntegrationEnabledUrlState
import com.rousecontext.mcp.core.McpSession
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import org.koin.compose.koinInject

fun NavGraphBuilder.integrationEnabledDestination(navController: NavController) {
    composable(
        route = Routes.INTEGRATION_ENABLED,
        arguments = listOf(
            navArgument("integrationId") {
                type = NavType.StringType
            }
        )
    ) { backStackEntry ->
        val integrationId = backStackEntry.arguments
            ?.getString("integrationId")
            ?: return@composable
        val urlProvider: McpUrlProvider = koinInject()
        val integrations: List<McpIntegration> = koinInject()
        val integration =
            integrations.find { it.id == integrationId }
        var retryCount by remember { mutableIntStateOf(0) }
        val urlState by rememberUrlLookupState(urlProvider, integrationId, retryCount)
        val thirdParty: ThirdPartyDirectory = koinInject()
        val integrationName = integration?.displayName
            ?: thirdParty.appName(integrationId)
            ?: integrationId
        // The toolbar back and "Finish Later" land on IntegrationManage
        // with the intermediate setup screens popped. System back is
        // not intercepted: it pops to Home, which is intended (#920). A naive
        // popBackStack() would reveal IntegrationSetup (whose state
        // has already transitioned to Complete) or an abandoned
        // permission-setup screen, either flashing blank or looping
        // forward (see #62). Using the same destination +
        // popUpTo(HOME) as "Finish Later" guarantees we land on
        // [HOME, IntegrationManage] regardless of whether we
        // arrived here via fresh setup or the Add Client action on
        // an existing integration's manage screen.
        val finishToManage: () -> Unit = {
            navController.navigate(
                Routes.integrationManage(integrationId)
            ) {
                popUpTo(Routes.HOME)
            }
        }
        ConfigureNavBar(
            title = stringResource(
                R.string.destination_title_integration_enabled,
                integrationName
            ),
            showBackButton = true,
            onBackPressed = finishToManage
        )

        // Auto-navigate to approval when a client auth request arrives.
        // Uses pendingRequestsFlow (StateFlow) instead of newRequestFlow
        // (SharedFlow with replay=0) so pre-existing requests are seen
        // immediately when this composable enters composition (#435).
        val mcpSession: McpSession = koinInject()
        LaunchedEffect(Unit) {
            mcpSession.authorizationCodeManager.pendingRequestsFlow
                .filter { it.isNotEmpty() }
                .first()
            navController.navigate(Routes.AUTH_APPROVAL)
        }

        val context = LocalContext.current
        val readyUrl = (urlState as? IntegrationEnabledUrlState.Ready)?.url
        IntegrationEnabledContent(
            state = IntegrationEnabledState(
                integrationName = integrationName,
                url = readyUrl ?: "",
                urlState = urlState
            ),
            onCancel = finishToManage,
            onCopyUrl = { readyUrl?.let { copyUrlToClipboard(context, it) } },
            onRetryUrl = { retryCount++ }
        )
    }
}

/**
 * #164: the URL lookup goes through three states -- Loading while the suspend
 * call is in flight, Ready when a secret resolves, and Unavailable when
 * buildUrl returns null (subdomain or per-integration secret not yet
 * persisted). [retryCount] keys [produceState] so the Retry button can
 * re-run the lookup without reconstructing the destination.
 */
@Composable
private fun rememberUrlLookupState(
    urlProvider: McpUrlProvider,
    integrationId: String,
    retryCount: Int
): State<IntegrationEnabledUrlState> = produceState<IntegrationEnabledUrlState>(
    IntegrationEnabledUrlState.Loading,
    integrationId,
    retryCount
) {
    value = IntegrationEnabledUrlState.Loading
    val resolved = urlProvider.buildUrl(integrationId)
    value = if (resolved != null) {
        IntegrationEnabledUrlState.Ready(resolved)
    } else {
        IntegrationEnabledUrlState.Unavailable
    }
}

private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * #1000: puts the MCP URL on the system clipboard. Android 13+ shows its own
 * copy confirmation, so the app's Toast is only shown below API 33. The clip is
 * marked sensitive because the URL carries the integration secret.
 */
private fun copyUrlToClipboard(context: Context, url: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("MCP URL", url)
    // The URL embeds the per-integration secret: keep it out of the
    // Android 13+ clipboard preview. Literal key because
    // ClipDescription.EXTRA_IS_SENSITIVE is API 33; older versions ignore it.
    clip.description.extras = PersistableBundle().apply {
        putBoolean(EXTRA_IS_SENSITIVE, true)
    }
    clipboard.setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(
            context,
            context.getString(R.string.screen_integration_enabled_url_copied),
            Toast.LENGTH_SHORT
        ).show()
    }
}
