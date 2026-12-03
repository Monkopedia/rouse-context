package com.rousecontext.app.registry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.rousecontext.integrations.external.ExternalProviderManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Re-checks enabled third-party providers whenever a package is added,
 * replaced or removed while Rouse is running (#850): an uninstall removes the
 * integration (and so its URL secret), and an update signed by a different
 * key pauses it. While Rouse is not running, [ExternalProviderManager.start]'s
 * startup reconcile catches the same cases.
 *
 * Registered at runtime against the application context: package broadcasts
 * are not deliverable to most manifest receivers since Android 8.
 */
class ExternalProviderPackageMonitor(
    private val context: Context,
    private val manager: ExternalProviderManager,
    private val scope: CoroutineScope,
    /** Told which package changed (null if unknown), e.g. to drop cached labels. */
    private val onPackageChanged: (String?) -> Unit = {}
) {
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onPackageChanged(intent.data?.schemeSpecificPart)
            scope.launch { manager.reconcile() }
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addDataScheme("package")
        }
        // Protected system broadcasts; NOT_EXPORTED is still correct (and
        // required on Android 14+) since only the system sends them.
        ContextCompat.registerReceiver(
            context.applicationContext,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }
}
