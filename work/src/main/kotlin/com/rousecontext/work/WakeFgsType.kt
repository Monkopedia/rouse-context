package com.rousecontext.work

import android.content.pm.ServiceInfo

/** Stub (#921 TDD). */
object WakeFgsType {
    fun startType(longType: Int, sdkInt: Int, batteryExempt: Boolean): Int = longType

    fun isShort(fgsType: Int?): Boolean = false

    private const val UNUSED = ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
}

/** Stub (#921 TDD). */
fun interface BatteryExemptionProbe {
    fun isExempt(): Boolean
}
