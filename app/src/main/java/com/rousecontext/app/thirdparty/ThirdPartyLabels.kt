package com.rousecontext.app.thirdparty

import android.content.Context
import androidx.annotation.StringRes
import com.rousecontext.app.R

/** "from F-Droid", "sideloaded", ... as on cards and the picker. */
@StringRes
fun InstallSource.shortLabel(): Int = when (this) {
    InstallSource.F_DROID -> R.string.third_party_source_fdroid
    InstallSource.GOOGLE_PLAY -> R.string.third_party_source_play
    InstallSource.SIDELOADED -> R.string.third_party_source_sideloaded
    InstallSource.UNKNOWN -> R.string.third_party_source_unknown
}

/** "Installed from F-Droid", ... as on the enable and review screens. */
@StringRes
fun InstallSource.longLabel(): Int = when (this) {
    InstallSource.F_DROID -> R.string.third_party_source_long_fdroid
    InstallSource.GOOGLE_PLAY -> R.string.third_party_source_long_play
    InstallSource.SIDELOADED -> R.string.third_party_source_long_sideloaded
    InstallSource.UNKNOWN -> R.string.third_party_source_long_unknown
}

/**
 * The per-call notification body for a third-party provider's integration
 * (#851), e.g. "Recipe Box · Third-party, from F-Droid"; null for built-ins.
 */
fun thirdPartyNotificationBody(
    context: Context,
    directory: ThirdPartyDirectory
): suspend (String) -> String? = { integrationId ->
    directory.app(integrationId)?.let { app ->
        context.getString(
            R.string.third_party_notification_body,
            app.name,
            context.getString(app.installSource.shortLabel())
        )
    }
}
