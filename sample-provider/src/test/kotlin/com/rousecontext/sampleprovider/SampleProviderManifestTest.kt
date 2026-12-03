package com.rousecontext.sampleprovider

import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.provider.IMcpProvider
import com.rousecontext.provider.McpProviderContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * The sample's manifest is the reference a provider author copies, so check it
 * declares exactly what the contract asks for, the way Rouse will discover it.
 */
@RunWith(RobolectricTestRunner::class)
class SampleProviderManifestTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun discovered() = context.packageManager.queryIntentServices(
        Intent(McpProviderContract.ACTION_MCP_PROVIDER).setPackage(context.packageName),
        PackageManager.GET_META_DATA
    ).single().serviceInfo

    @Test
    fun `the provider service is discoverable by its action`() {
        assertEquals(SampleProviderService::class.java.name, discovered().name)
        assertTrue(discovered().exported)
    }

    @Test
    fun `the debug service requires the debug Rouse bind permission`() {
        // Debug builds pair with debug Rouse, which defines the debug name
        // (release and debug Rouse cannot both define one name; #850).
        assertEquals(
            "com.rousecontext.debug.permission.BIND_MCP_PROVIDER",
            discovered().permission
        )
        assertTrue(discovered().permission in McpProviderContract.BIND_PERMISSIONS)
    }

    @Test
    fun `the service declares the contract meta-data`() {
        val meta = discovered().metaData
        assertEquals(1, meta.getInt(McpProviderContract.META_PROTOCOL_VERSION))
        assertTrue(meta.containsKey(McpProviderContract.META_NAME))
        assertTrue(meta.containsKey(McpProviderContract.META_DESCRIPTION))
        assertTrue(meta.containsKey(McpProviderContract.META_ICON))
        assertEquals("tools", meta.getString(McpProviderContract.META_CAPABILITIES))
        assertEquals(
            MainActivity::class.java.name,
            meta.getString(McpProviderContract.META_SETTINGS_ACTIVITY)
        )
        val limits = context.resources.getStringArray(
            meta.getInt(McpProviderContract.META_TOOL_LIMITS)
        )
        assertTrue(limits.contains("*=1048576"))
    }

    @Test
    fun `binding returns protocol version 1`() {
        val service = Robolectric.buildService(SampleProviderService::class.java).create().get()
        val binder = service.onBind(Intent(McpProviderContract.ACTION_MCP_PROVIDER))
        assertEquals(1, IMcpProvider.Stub.asInterface(binder).protocolVersion())
    }
}
