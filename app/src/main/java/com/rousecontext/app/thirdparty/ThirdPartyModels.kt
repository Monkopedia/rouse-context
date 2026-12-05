package com.rousecontext.app.thirdparty

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import com.rousecontext.mcp.core.ToolCallCaps

/**
 * Where the package manager says an app was installed from (#843). This is the
 * only "where did it come from" signal the platform verifies; it says nothing
 * about who wrote the app, so no screen shows a developer name.
 */
enum class InstallSource {
    F_DROID,
    GOOGLE_PLAY,

    /** Installed through the system package installer (an APK file). */
    SIDELOADED,

    /** No installer recorded (e.g. adb), or an installer we can't name. */
    UNKNOWN;

    companion object {
        private val F_DROID_INSTALLERS = setOf(
            "org.fdroid.fdroid",
            "org.fdroid.basic",
            "org.fdroid.fdroid.privileged"
        )
        private const val PLAY_STORE = "com.android.vending"
        private val SYSTEM_INSTALLERS = setOf(
            "com.google.android.packageinstaller",
            "com.android.packageinstaller"
        )

        /** Maps the installing package's name to a source. */
        fun fromInstaller(installer: String?): InstallSource = when (installer) {
            null -> UNKNOWN
            in F_DROID_INSTALLERS -> F_DROID
            PLAY_STORE -> GOOGLE_PLAY
            in SYSTEM_INSTALLERS -> SIDELOADED
            else -> UNKNOWN
        }
    }
}

/**
 * What Rouse shows to identify a third-party provider app: only what the
 * platform verifies (label, launcher icon, install source, package).
 */
@Immutable
data class ThirdPartyApp(
    val name: String,
    val packageName: String,
    val installSource: InstallSource,
    /** The app's launcher icon; null falls back to a letter tile. */
    val icon: ImageBitmap? = null
)

/** Why a third-party provider can't be used normally, if it can't. */
@Immutable
sealed interface ThirdPartyCondition {
    /** Usable. */
    data object Ready : ThirdPartyCondition

    /**
     * Declares a provider protocol version this Rouse doesn't speak. Greyed
     * out in the picker; if already enabled it stays enabled and its tools
     * return an error (#843).
     */
    data object NeedsUpdate : ThirdPartyCondition

    /** Its signing certificate is on the relay blocklist (#852). */
    data class Blocked(val reason: String?) : ThirdPartyCondition

    /**
     * Enabled, then re-signed by a different certificate: paused until the
     * user disables and re-adds it. Fingerprints are lowercase hex SHA-256.
     */
    data class SigningChanged(val pinnedCert: String, val currentCert: String?) :
        ThirdPartyCondition
}

/** One "From other apps" entry in Add Integration. */
@Immutable
data class ThirdPartyPickerEntry(
    val app: ThirdPartyApp,
    /** The provider's own description, shown as "<App> says: ...". */
    val description: String,
    /** [ThirdPartyCondition.Ready], [ThirdPartyCondition.NeedsUpdate] or Blocked. */
    val condition: ThirdPartyCondition
) {
    val canEnable: Boolean get() = condition == ThirdPartyCondition.Ready
}

/** Everything the enable screen shows before the user enables a provider. */
@Immutable
data class ThirdPartyEnableDetails(
    val app: ThirdPartyApp,
    val description: String,
    /** The signing certificate(s) that enable would pin, lowercase hex SHA-256. */
    val signingCerts: List<String>,
    /** The largest response any of its tools may send, after the 4 MB clamp. */
    val responseLimitBytes: Int,
    val condition: ThirdPartyCondition
)

/** An enabled (possibly paused) provider. */
@Immutable
data class ThirdPartyProvider(
    val integrationId: String,
    val app: ThirdPartyApp,
    val condition: ThirdPartyCondition,
    val shareClientName: Boolean,
    /** Fully-qualified settings activity class in the provider's package, if declared. */
    val settingsActivity: String? = null,
    /** The largest response any of its tools may send, after the 4 MB clamp (#844). */
    val responseLimitBytes: Int = ToolCallCaps.MAX_RESPONSE_BYTES
)

/** Result of enabling a provider. */
sealed interface ThirdPartyEnableOutcome {
    data class Enabled(val integrationId: String) : ThirdPartyEnableOutcome
    data object Blocked : ThirdPartyEnableOutcome
    data object NeedsUpdate : ThirdPartyEnableOutcome
    data object NotFound : ThirdPartyEnableOutcome
    data object IdCollision : ThirdPartyEnableOutcome
}
