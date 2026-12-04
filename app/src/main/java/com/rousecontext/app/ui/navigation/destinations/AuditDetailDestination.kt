package com.rousecontext.app.ui.navigation.destinations

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.rousecontext.app.R
import com.rousecontext.app.thirdparty.ThirdPartyDirectory
import com.rousecontext.app.thirdparty.auditLabel
import com.rousecontext.app.ui.navigation.ConfigureNavBar
import com.rousecontext.app.ui.navigation.Routes
import com.rousecontext.app.ui.screens.AuditDetailContent
import com.rousecontext.app.ui.screens.AuditDetailState
import com.rousecontext.app.ui.screens.AuditDetailUiState
import com.rousecontext.notifications.FieldEncryptor
import com.rousecontext.notifications.audit.AuditDao
import com.rousecontext.notifications.audit.AuditEntry
import org.koin.compose.koinInject

fun NavGraphBuilder.auditDetailDestination(navController: NavController) {
    composable(
        route = Routes.AUDIT_DETAIL,
        arguments = listOf(
            navArgument("entryId") {
                type = NavType.LongType
            }
        )
    ) { backStackEntry ->
        ConfigureNavBar(
            title = stringResource(R.string.destination_title_audit_detail),
            showBackButton = true,
            onBackPressed = { navController.popBackStack() }
        )
        val entryId = backStackEntry.arguments
            ?.getLong("entryId") ?: return@composable
        val auditDao: AuditDao = koinInject()
        val fieldEncryptor: FieldEncryptor = koinInject()
        val thirdParty: ThirdPartyDirectory = koinInject()
        var detailState by remember {
            mutableStateOf<AuditDetailUiState>(AuditDetailUiState.Loading)
        }
        LaunchedEffect(entryId) {
            val entry = auditDao.getById(entryId)
            detailState = if (entry != null) {
                AuditDetailUiState.Loaded(
                    auditDetailState(entry, fieldEncryptor::decrypt, thirdParty)
                )
            } else {
                AuditDetailUiState.NotFound
            }
        }
        AuditDetailContent(
            uiState = detailState
        )
    }
}

/**
 * The detail screen's state for [entry]. A third-party provider that is no
 * longer enabled is named the way the activity rows name it (#880).
 */
internal suspend fun auditDetailState(
    entry: AuditEntry,
    decrypt: (String?) -> String?,
    thirdParty: ThirdPartyDirectory
): AuditDetailState {
    val app = thirdParty.app(entry.provider)
    if (app == null && thirdParty.isThirdParty(entry.provider)) {
        // As on the dashboard (#875): discovery names a disabled provider
        // that is still installed.
        thirdParty.pickerEntries()
    }
    return AuditDetailState(
        toolName = entry.toolName,
        provider = entry.provider,
        timestampMillis = entry.timestampMillis,
        durationMs = entry.durationMillis,
        // #383: NEVER fall back to the raw columns — they hold ciphertext at
        // rest. When decrypt returns null (key rotation, corrupt row, etc.)
        // render nothing instead of leaking the encrypted blob into the detail UI.
        argumentsJson = decrypt(entry.argumentsJson),
        resultJson = decrypt(entry.resultJson),
        thirdParty = app,
        thirdPartyLabel = thirdParty.auditLabel(entry.provider),
        toolDescription = thirdParty.toolDescription(entry.provider, entry.toolName)
    )
}
