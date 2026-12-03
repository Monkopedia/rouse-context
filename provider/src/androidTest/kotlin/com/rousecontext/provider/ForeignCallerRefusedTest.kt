package com.rousecontext.provider

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On a real device, a NON-Rouse app cannot reach a provider (#850, follow-up
 * to the #855 review, whose CallerPolicy coverage was in-process only).
 *
 * This test APK (`com.rousecontext.provider.test`) is its own app with its own
 * uid and the default Android debug key: exactly the "some other app"
 * case. It requests the bind permission, is refused it (signature level,
 * defined by Rouse), and Android then refuses the bind outright, so the
 * provider's connect() is never even reached. The admitting half (Rouse
 * debug binding the sample provider and passing CallerPolicy's connect-time
 * check) is `:app`'s SampleProviderDeviceTest.
 *
 * Needs debug Rouse (`com.rousecontext.debug`) and the debug sample provider
 * installed; skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class ForeignCallerRefusedTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().context
    private val debugPermission = "com.rousecontext.debug.permission.BIND_MCP_PROVIDER"
    private val sample = ComponentName(
        "com.rousecontext.sampleprovider",
        "com.rousecontext.sampleprovider.SampleProviderService"
    )

    private fun installed(pkg: String) = try {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    @Test
    fun aNonRouseAppIsNotGrantedTheBindPermissionAndCannotBind() {
        assumeTrue("debug Rouse must be installed", installed("com.rousecontext.debug"))
        assumeTrue("the sample provider must be installed", installed(sample.packageName))

        // The live definition CallerPolicy relies on: Rouse defines it, at signature level.
        val info = context.packageManager.getPermissionInfo(debugPermission, 0)
        assertEquals("com.rousecontext.debug", info.packageName)
        val protection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.protection
        } else {
            @Suppress("DEPRECATION")
            info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        }
        assertEquals(PermissionInfo.PROTECTION_SIGNATURE, protection)

        // Requested in this APK's manifest, but never granted to a non-Rouse signer.
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            context.checkSelfPermission(debugPermission)
        )

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val intent = Intent(McpProviderContract.ACTION_MCP_PROVIDER).setComponent(sample)
        val refused = try {
            !context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            true
        }
        if (!refused) context.unbindService(connection)
        assertTrue("a non-Rouse app must not be able to bind a provider", refused)
    }

    @Test
    fun theDebugSampleRequiresTheDebugRousePermission() {
        assumeTrue("the sample provider must be installed", installed(sample.packageName))
        @Suppress("DEPRECATION")
        val service = context.packageManager.getServiceInfo(sample, 0)
        assertEquals(debugPermission, service.permission)
        assertFalse(service.permission == McpProviderContract.PERMISSION_BIND_MCP_PROVIDER)
    }
}
