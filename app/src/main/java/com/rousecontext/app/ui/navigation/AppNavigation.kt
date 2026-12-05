package com.rousecontext.app.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.rousecontext.app.ui.navigation.destinations.addIntegrationDestination
import com.rousecontext.app.ui.navigation.destinations.allClientsDestination
import com.rousecontext.app.ui.navigation.destinations.auditDetailDestination
import com.rousecontext.app.ui.navigation.destinations.auditHistoryDestination
import com.rousecontext.app.ui.navigation.destinations.authApprovalDestination
import com.rousecontext.app.ui.navigation.destinations.backgroundDeliveryDestination
import com.rousecontext.app.ui.navigation.destinations.healthConnectSetupDestination
import com.rousecontext.app.ui.navigation.destinations.integrationEnabledDestination
import com.rousecontext.app.ui.navigation.destinations.integrationHealthDebugDestination
import com.rousecontext.app.ui.navigation.destinations.integrationManageDestination
import com.rousecontext.app.ui.navigation.destinations.integrationSetupDestination
import com.rousecontext.app.ui.navigation.destinations.mainDashboardDestination
import com.rousecontext.app.ui.navigation.destinations.notificationPreferencesDestination
import com.rousecontext.app.ui.navigation.destinations.notificationSetupDestination
import com.rousecontext.app.ui.navigation.destinations.onboardingDestination
import com.rousecontext.app.ui.navigation.destinations.outreachSetupDestination
import com.rousecontext.app.ui.navigation.destinations.settingsDestination
import com.rousecontext.app.ui.navigation.destinations.thirdPartyEnableDestination
import com.rousecontext.app.ui.navigation.destinations.usageSetupDestination
import com.rousecontext.app.ui.screens.SetupMode

object Routes {
    // Full route pattern used to register the onboarding composable. The
    // optional [AUTOSTART_ARG] lets NotificationPreferences re-route here and
    // trigger registration on the *same* VM that hosts the destination. Prior
    // to #392 NotificationPreferences fetched its own OnboardingViewModel,
    // kicked off registration, and navigated here, which created a second
    // VM that never observed the flow completing (stuck on Welcome).
    const val ONBOARDING = "onboarding?autostart={autostart}"

    /**
     * Base route (no args) used as the nav start destination and as the
     * [popUpTo] target. NavHost resolves `"onboarding"` to the composable
     * registered at [ONBOARDING] because [AUTOSTART_ARG] is nullable.
     */
    const val ONBOARDING_BASE = "onboarding"
    const val AUTOSTART_ARG = "autostart"
    const val NOTIFICATION_PREFERENCES = "onboarding/notification_preferences"

    /**
     * "Background delivery" UnifiedPush distributor picker (foss flavor, #463).
     * Registered unconditionally but only ever navigated to in the foss flavor
     * (the google flavor's [com.rousecontext.app.delivery.BackgroundDelivery] is
     * a no-op, so no surface routes here). The optional [SETTINGS_ARG] flips the
     * screen between the onboarding step (Skip for now) and the Settings entry
     * (back arrow, active distributor marked).
     */
    const val BACKGROUND_DELIVERY = "background_delivery?settings={settings}"
    const val BACKGROUND_DELIVERY_BASE = "background_delivery"
    const val BACKGROUND_DELIVERY_SETTINGS = "background_delivery?settings=true"
    const val SETTINGS_ARG = "settings"
    const val HOME = "home"
    const val AUDIT = "audit?provider={provider}&scrollToCallId={scrollToCallId}"
    const val AUDIT_BASE = "audit"
    const val SETTINGS = "settings"
    const val ADD_INTEGRATION = "add_integration"
    const val INTEGRATION_MANAGE = "integration/{integrationId}"
    const val INTEGRATION_SETUP = "integration_setup/{integrationId}"
    const val HEALTH_CONNECT_SETUP = "health_connect_setup/{mode}"
    const val NOTIFICATION_SETUP = "notification_setup/{mode}"
    const val OUTREACH_SETUP = "outreach_setup/{mode}"
    const val USAGE_SETUP = "usage_setup/{mode}"
    const val INTEGRATION_ENABLED = "integration_enabled/{integrationId}"
    const val AUTH_APPROVAL = "auth_approval"
    const val ALL_CLIENTS = "all_clients/{integrationId}"
    const val AUDIT_DETAIL = "audit_detail/{entryId}"

    /** Enable screen for one third-party provider app (#851). */
    const val THIRD_PARTY_ENABLE = "third_party_enable/{packageName}"

    /** Debug builds only: integration-health numbers (#844), from Settings > Developer. */
    const val INTEGRATION_HEALTH_DEBUG = "debug/integration_health"

    /**
     * Concrete onboarding route that drives the destination to start
     * registration immediately on enter. Used by NotificationPreferences
     * Continue (#392) so the VM owning the destination observes the flow.
     */
    const val ONBOARDING_AUTOSTART = "onboarding?autostart=true"

    fun allClients(integrationId: String): String = "all_clients/$integrationId"
    fun audit(provider: String? = null, scrollToCallId: Long? = null): String {
        val params = buildList {
            if (provider != null) add("provider=$provider")
            if (scrollToCallId != null) add("scrollToCallId=$scrollToCallId")
        }
        return if (params.isEmpty()) "audit" else "audit?${params.joinToString("&")}"
    }
    fun auditDetail(entryId: Long): String = "audit_detail/$entryId"
    fun integrationManage(id: String): String = "integration/$id"
    fun integrationSetup(id: String): String = "integration_setup/$id"
    fun integrationEnabled(id: String): String = "integration_enabled/$id"
    fun thirdPartyEnable(packageName: String): String = "third_party_enable/$packageName"
    fun healthConnectSetup(mode: SetupMode): String = "health_connect_setup/${mode.name}"
    fun notificationSetup(mode: SetupMode): String = "notification_setup/${mode.name}"
    fun outreachSetup(mode: SetupMode): String = "outreach_setup/${mode.name}"
    fun usageSetup(mode: SetupMode): String = "usage_setup/${mode.name}"
}

private val ONBOARDING_ROUTES = setOf(
    Routes.ONBOARDING,
    Routes.ONBOARDING_BASE,
    Routes.NOTIFICATION_PREFERENCES,
    Routes.BACKGROUND_DELIVERY,
    Routes.BACKGROUND_DELIVERY_BASE
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppNavigation(
    startDestination: String = Routes.HOME,
    pendingNavRoute: String? = null,
    onPendingNavConsumed: () -> Unit = {},
    navController: NavHostController = rememberNavController()
) {
    // Handle deep-link navigation delivered by onNewIntent (#435).
    // When the activity is already running and a notification tap delivers
    // a new intent, pendingNavRoute is set and the composition navigates.
    LaunchedEffect(pendingNavRoute) {
        if (pendingNavRoute != null) {
            navController.navigate(pendingNavRoute)
            onPendingNavConsumed()
        }
    }

    val controller = remember { NavBarControllerImpl() }
    val currentEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentEntry?.destination?.route
    val isOnboarding = currentRoute in ONBOARDING_ROUTES
    val selectedTab = TAB_INDEX[currentRoute] ?: -1

    CompositionLocalProvider(LocalNavBarController provides controller) {
        Scaffold(
            // Explicitly use safeDrawing insets so the content PaddingValues
            // always include the bottom gesture-navigation inset, even when
            // the bottom NavigationBar is hidden (e.g. on detail screens with
            // a bottom-anchored action button). Without this the default
            // behaviour dropped the bottom inset whenever bottomBar measured
            // as 0-height, clipping buttons behind the gesture bar.
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                if (!isOnboarding && controller.showTopBar) {
                    AppTopBar(controller)
                }
            },
            bottomBar = {
                // Animate the bar's height change so the scaffold's content
                // bottom padding transitions smoothly in sync with NavHost's
                // route crossfade. Without the animation, populating or
                // depopulating the slot shrinks or grows the content area
                // instantly mid-crossfade, snapping any bottom-anchored
                // content (e.g. the Disable button on integration-detail
                // screens) by the bar's height. See issue #143.
                //
                // [contentWindowInsets] above already includes the gesture
                // navigation inset via `WindowInsets.safeDrawing`, so even
                // when the animated slot is hidden (zero height) the content
                // padding still reserves the gesture area. That decouples
                // this animation from the gesture-bar clipping fix in #57.
                if (!isOnboarding) {
                    AnimatedVisibility(
                        visible = controller.showBottomBar,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        AppBottomBar(navController, selectedTab)
                    }
                }
            }
        ) { padding ->
            NavHost(
                navController = navController,
                startDestination = startDestination,
                modifier = Modifier.padding(padding)
            ) {
                onboardingDestination(navController)
                notificationPreferencesDestination(navController)
                backgroundDeliveryDestination(navController)
                mainDashboardDestination(navController)
                auditHistoryDestination(navController)
                settingsDestination(navController)
                addIntegrationDestination(navController)
                thirdPartyEnableDestination(navController)
                integrationManageDestination(navController)
                allClientsDestination(navController)
                integrationSetupDestination(navController)
                healthConnectSetupDestination(navController)
                notificationSetupDestination(navController)
                outreachSetupDestination(navController)
                usageSetupDestination(navController)
                integrationEnabledDestination(navController)
                authApprovalDestination(navController)
                auditDetailDestination(navController)
                integrationHealthDebugDestination(navController)
            }
        }
    }
}
