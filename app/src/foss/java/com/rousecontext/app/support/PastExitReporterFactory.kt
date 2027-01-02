package com.rousecontext.app.support

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.rousecontext.app.state.AppStatePreferences
import org.acra.ACRA

/** Empty below API 30, which keeps no exit history. */
internal fun exitHistory(context: Context): ExitHistory =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        AndroidExitHistory(context)
    } else {
        ExitHistory { emptyList() }
    }

/**
 * The [PastExitReporter] for this process. Does nothing below API 30, which has
 * no exit history, and in ACRA's `:acra` sender process: that one runs
 * `Application.onCreate` too, and would report the same exits again.
 */
internal fun pastExitReporter(
    context: Context,
    history: ExitHistory,
    preferences: AppStatePreferences,
    crashReportingPreference: CrashReportingPreference
): PastExitReporter {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || ACRA.isACRASenderServiceProcess()) {
        return PastExitReporter { }
    }
    return ExitInfoReporter(
        history = history,
        preferences = preferences,
        isCollectionEnabled = crashReportingPreference::isCollectionEnabled,
        sender = RelayCrashSender(CrashReporterInitializer.crashReportUri()),
        device = ReportDevice(
            packageName = context.packageName,
            androidVersion = Build.VERSION.RELEASE,
            model = Build.MODEL,
            brand = Build.BRAND
        ),
        versionAt = { timestampMs ->
            context.packageManager.getPackageInfo(context.packageName, 0).versionAt(timestampMs)
        }
    )
}

/** Null if the app was updated after [timestampMs]: an older version was running then. */
internal fun PackageInfo.versionAt(timestampMs: Long): ReportAppVersion? =
    if (timestampMs < lastUpdateTime) {
        null
    } else {
        ReportAppVersion(versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(this))
    }
