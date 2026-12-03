package com.rousecontext.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.rousecontext.integrations.external.ExternalProviderManager
import com.rousecontext.tunnel.CertificateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.qualifier.named

/**
 * DEBUG BUILDS ONLY: enable, disable or list third-party MCP providers from a
 * host shell. Never compiled into release. The enable screen (#851) is the
 * user's path; this stays for scripted on-device testing, which can't drive
 * the UI cheaply, and for `list`, which reports state the UI doesn't show
 * (declared protocol and limits, whether the relay issued a URL secret). The
 * receiver requires `android.permission.DUMP`, which the adb shell holds and
 * ordinary apps cannot, so another app on a debug device cannot use
 * it to enable a provider.
 *
 * ```
 * # list discovered and enabled providers (results in logcat, tag DebugProviders)
 * adb shell am broadcast -a com.rousecontext.debug.PROVIDERS --es op list \
 *   -n com.rousecontext.debug/com.rousecontext.app.debug.DebugProviderReceiver
 *
 * # enable one (pins its signing certificate); share_client_name is optional
 * adb shell am broadcast -a com.rousecontext.debug.PROVIDERS --es op enable \
 *   --es package com.rousecontext.sampleprovider --ez share_client_name false \
 *   -n com.rousecontext.debug/com.rousecontext.app.debug.DebugProviderReceiver
 *
 * # disable one
 * adb shell am broadcast -a com.rousecontext.debug.PROVIDERS --es op disable \
 *   --es package com.rousecontext.sampleprovider \
 *   -n com.rousecontext.debug/com.rousecontext.app.debug.DebugProviderReceiver
 * ```
 */
class DebugProviderReceiver :
    BroadcastReceiver(),
    KoinComponent {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val manager: ExternalProviderManager = get()
        val appScope: CoroutineScope = get(named("appScope"))
        val pending = goAsync()
        appScope.launch(Dispatchers.IO) {
            try {
                when (intent.getStringExtra(EXTRA_OP)) {
                    "enable" -> {
                        val pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
                        val share = intent.getBooleanExtra(EXTRA_SHARE_NAME, false)
                        Log.i(TAG, "enable $pkg: ${manager.enable(pkg, share)}")
                        logState(manager)
                    }
                    "disable" -> {
                        val pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
                        manager.disable(pkg)
                        Log.i(TAG, "disabled $pkg")
                        logState(manager)
                    }
                    else -> logState(manager)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun logState(manager: ExternalProviderManager) {
        manager.discover().forEach {
            Log.i(
                TAG,
                "discovered ${it.packageName} id=${it.integrationId} name=${it.displayName} " +
                    "protocol=${it.declaredProtocolVersion} limits=${it.toolLimits.declared} " +
                    "default=${it.toolLimits.defaultLimit}"
            )
        }
        // Whether the relay issued a URL secret, never the secret itself.
        val secrets = get<CertificateStore>().getIntegrationSecrets().orEmpty()
        manager.allRecords.value.forEach {
            Log.i(
                TAG,
                "record ${it.packageName} id=${it.integrationId} paused=${it.paused} " +
                    "share_name=${it.shareClientName} " +
                    "has_url_secret=${secrets.containsKey(it.integrationId)}"
            )
        }
    }

    private companion object {
        const val TAG = "DebugProviders"
        const val ACTION = "com.rousecontext.debug.PROVIDERS"
        const val EXTRA_OP = "op"
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_SHARE_NAME = "share_client_name"
    }
}
