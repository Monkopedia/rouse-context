package com.rousecontext.app.thirdparty

import com.rousecontext.app.ui.format.ThirdPartyFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class ThirdPartyFormatTest {

    @Test
    fun `install sources map from the installing package`() {
        assertEquals(InstallSource.F_DROID, InstallSource.fromInstaller("org.fdroid.fdroid"))
        assertEquals(InstallSource.F_DROID, InstallSource.fromInstaller("org.fdroid.basic"))
        assertEquals(InstallSource.GOOGLE_PLAY, InstallSource.fromInstaller("com.android.vending"))
        assertEquals(
            InstallSource.SIDELOADED,
            InstallSource.fromInstaller("com.google.android.packageinstaller")
        )
        assertEquals(
            InstallSource.SIDELOADED,
            InstallSource.fromInstaller("com.android.packageinstaller")
        )
        // adb records no installer; an unnamed store is not one we can vouch for.
        assertEquals(InstallSource.UNKNOWN, InstallSource.fromInstaller(null))
        assertEquals(InstallSource.UNKNOWN, InstallSource.fromInstaller("com.example.store"))
    }

    @Test
    fun `a fingerprint shortens to its first and last four bytes`() {
        val hex = "7ccd2d5a" + "00".repeat(24) + "910e44b3"
        assertEquals("7C:CD:2D:5A" to "91:0E:44:B3", ThirdPartyFormat.fingerprintParts(hex))
        assertEquals("AB:CD" to null, ThirdPartyFormat.fingerprintParts("ab:cd"))
    }

    @Test
    fun `sizes use binary units and trim trailing zeros`() {
        assertEquals("2" to ThirdPartyFormat.SizeUnit.MB, ThirdPartyFormat.size(2L * 1024 * 1024))
        assertEquals("4" to ThirdPartyFormat.SizeUnit.MB, ThirdPartyFormat.size(4L * 1024 * 1024))
        assertEquals("1.5" to ThirdPartyFormat.SizeUnit.MB, ThirdPartyFormat.size(1536L * 1024))
        assertEquals("38" to ThirdPartyFormat.SizeUnit.KB, ThirdPartyFormat.size(38L * 1024))
        assertEquals("512" to ThirdPartyFormat.SizeUnit.BYTES, ThirdPartyFormat.size(512))
    }
}
