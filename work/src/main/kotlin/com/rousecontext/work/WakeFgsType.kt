package com.rousecontext.work

import android.content.pm.ServiceInfo

/**
 * The foreground-service type a wake starts [TunnelForegroundService] as (#921).
 *
 * Android's `dataSync` time limit is cumulative across days for a device that is
 * woken often, so even short quick wakes add up to the 6h cap. A wake therefore
 * starts as `shortService` (no cumulative budget, ~3 min cap) and the service
 * upgrades to the long-run type once the session turns substantive.
 *
 * That upgrade is a new background FGS start as far as Android is concerned
 * (AOSP `ActiveServices`: "SHORT_SERVICE -> another type ... allowed only when
 * the app could start another FGS"), and a short FGS gives its own process no
 * BFSL capability. The battery-optimization exemption is the one exemption that
 * always holds (`isAllowlistedForFgsStartLOSP` → `SYSTEM_ALLOW_LISTED`); the
 * push temp-allowlist lasts only seconds. So `shortService` is used ONLY when
 * the app is exempt (owner decision on #921: "Only when exempt"); otherwise the
 * wake starts as it always has.
 */
object WakeFgsType {

    /**
     * @param longType the type [FgsTypeSelector] picks for a long session.
     * @param batteryExempt whether the app currently holds the
     *   battery-optimization exemption (read at each start).
     * @param realStartDue [DataSyncBudget.isRealStartDue]: Android resets its
     *   `dataSync` total only inside a real time-limited `startForeground`,
     *   never for a `shortService` start or a short-to-dataSync change, so a
     *   due reset needs this start to be the long type.
     */
    fun startType(
        longType: Int,
        sdkInt: Int,
        batteryExempt: Boolean,
        realStartDue: Boolean = false
    ): Int = if (batteryExempt && !realStartDue && DataSyncBudget.isTimeLimited(longType, sdkInt)) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
    } else {
        longType
    }

    fun isShort(fgsType: Int?): Boolean =
        fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
}

/**
 * Whether the app is exempt from battery optimization right now. Bound in the
 * app module to `PowerManager.isIgnoringBatteryOptimizations`; read at every
 * service start, since the user can revoke it at any time.
 */
fun interface BatteryExemptionProbe {
    fun isExempt(): Boolean
}
