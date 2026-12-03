package com.rousecontext.app.thirdparty

import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import java.util.concurrent.ConcurrentHashMap

/**
 * [InstalledAppInfo] over the package manager. Icons are cached for the
 * process (they are drawn on every Home and audit render); the install source
 * is read each time, so a provider reinstalled from another store shows its
 * new source (#843: same signing key, new label).
 */
class AndroidInstalledAppInfo(private val packageManager: PackageManager) : InstalledAppInfo {

    private val icons = ConcurrentHashMap<String, ImageBitmap>()

    override fun installSource(packageName: String): InstallSource = try {
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            packageManager.getInstallSourceInfo(packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstallerPackageName(packageName)
        }
        InstallSource.fromInstaller(installer)
    } catch (_: PackageManager.NameNotFoundException) {
        InstallSource.UNKNOWN
    } catch (_: IllegalArgumentException) {
        InstallSource.UNKNOWN
    }

    override fun icon(packageName: String): ImageBitmap? = icons[packageName] ?: try {
        packageManager.getApplicationIcon(packageName)
            .toBitmap(ICON_PX, ICON_PX)
            .asImageBitmap()
            .also { icons[packageName] = it }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private companion object {
        /** Large enough for the biggest tile (56 dp) at xxxhdpi. */
        const val ICON_PX = 224
    }
}
