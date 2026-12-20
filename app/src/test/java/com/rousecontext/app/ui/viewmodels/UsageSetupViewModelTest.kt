package com.rousecontext.app.ui.viewmodels

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import com.rousecontext.api.IntegrationStateStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Usage-access check across the API 29 boundary (#959).
 *
 * `AppOpsManager.unsafeCheckOpNoThrow` only exists from API 29; minSdk is 24,
 * so on API 24-28 the check must use `checkOpNoThrow` or the setup screen
 * crashes with NoSuchMethodError on resume. Each case runs at API 28 (the
 * legacy path, real android-all 28 jar, where the API-29 method is absent)
 * and at API 33 (the modern path).
 */
@RunWith(RobolectricTestRunner::class)
class UsageSetupViewModelTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun setUsageMode(mode: Int) {
        val appOps = app.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            app.packageName,
            mode
        )
    }

    private fun checkGranted(): Boolean {
        val vm = UsageSetupViewModel(app, NoopStore)
        vm.refreshPermission()
        return vm.state.value.permissionGranted
    }

    @Test
    @Config(sdk = [28])
    fun `api 28 - allowed mode is granted`() {
        setUsageMode(AppOpsManager.MODE_ALLOWED)
        assertTrue(checkGranted())
    }

    @Test
    @Config(sdk = [28])
    fun `api 28 - ignored mode is not granted`() {
        setUsageMode(AppOpsManager.MODE_IGNORED)
        assertFalse(checkGranted())
    }

    @Test
    @Config(sdk = [28])
    fun `api 28 - default mode falls back to the permission, granted`() {
        setUsageMode(AppOpsManager.MODE_DEFAULT)
        shadowOf(app).grantPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
        assertTrue(checkGranted())
    }

    @Test
    @Config(sdk = [28])
    fun `api 28 - default mode falls back to the permission, denied`() {
        setUsageMode(AppOpsManager.MODE_DEFAULT)
        shadowOf(app).denyPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
        assertFalse(checkGranted())
    }

    @Test
    @Config(sdk = [33])
    fun `api 33 - allowed mode is granted`() {
        setUsageMode(AppOpsManager.MODE_ALLOWED)
        assertTrue(checkGranted())
    }

    @Test
    @Config(sdk = [33])
    fun `api 33 - ignored mode is not granted`() {
        setUsageMode(AppOpsManager.MODE_IGNORED)
        assertFalse(checkGranted())
    }

    @Test
    @Config(sdk = [33])
    fun `api 33 - default mode falls back to the permission, granted`() {
        setUsageMode(AppOpsManager.MODE_DEFAULT)
        shadowOf(app).grantPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
        assertTrue(checkGranted())
    }

    @Test
    @Config(sdk = [33])
    fun `api 33 - default mode falls back to the permission, denied`() {
        setUsageMode(AppOpsManager.MODE_DEFAULT)
        shadowOf(app).denyPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
        assertFalse(checkGranted())
    }

    private object NoopStore : IntegrationStateStore {
        override suspend fun isUserEnabled(integrationId: String): Boolean = false
        override suspend fun setUserEnabled(integrationId: String, enabled: Boolean) = Unit
        override fun observeUserEnabled(integrationId: String): Flow<Boolean> = flowOf(false)
        override suspend fun wasEverEnabled(integrationId: String): Boolean = false
        override fun observeEverEnabled(integrationId: String): Flow<Boolean> = flowOf(false)
        override fun observeChanges(): Flow<Unit> = emptyFlow()
    }
}
