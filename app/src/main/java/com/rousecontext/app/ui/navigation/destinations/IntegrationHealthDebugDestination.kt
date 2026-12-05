package com.rousecontext.app.ui.navigation.destinations

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.rousecontext.api.McpIntegration
import com.rousecontext.app.BuildConfig
import com.rousecontext.app.health.IntegrationHealthRepository
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.screens.HealthDebugRow
import com.rousecontext.app.ui.screens.IntegrationHealthDebugContent
import kotlinx.coroutines.flow.map
import org.koin.compose.koinInject

/**
 * Debug-only integration-health numbers (#844); linked from Settings >
 * Developer. Release builds register no route at all, so nothing can
 * navigate here even without the Settings entry.
 */
fun NavGraphBuilder.integrationHealthDebugDestination(
    navController: NavController,
    enabled: Boolean = BuildConfig.DEBUG
) {
    if (!enabled) return
    composable(Routes.INTEGRATION_HEALTH_DEBUG) {
        val repository: IntegrationHealthRepository = koinInject()
        val integrations: List<McpIntegration> = koinInject()
        val thirdParty: ThirdPartyDirectory = koinInject()
        val flow = remember(repository) {
            repository.states.map { health ->
                health.entries.sortedBy { it.key }.map { (id, state) ->
                    val name = integrations.firstOrNull { it.id == id }?.displayName
                        ?: thirdParty.provider(id)?.app?.name
                        ?: id
                    HealthDebugRow(id = id, name = name, health = state)
                }
            }
        }
        val rows by flow.collectAsState(initial = emptyList())
        IntegrationHealthDebugContent(rows = rows, onBack = { navController.popBackStack() })
    }
}
