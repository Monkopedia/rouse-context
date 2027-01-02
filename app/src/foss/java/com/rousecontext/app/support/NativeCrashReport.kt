package com.rousecontext.app.support

/** App and device fields sent with a report; the same ones the relay already publishes. */
data class ReportDevice(
    val packageName: String,
    val androidVersion: String,
    val model: String,
    val brand: String
)

/** The installed app version. */
data class ReportAppVersion(val name: String, val code: Long)

object NativeCrashReport {
    fun stackTrace(crash: NativeCrash): String? = null

    fun payload(stackTrace: String, device: ReportDevice, version: ReportAppVersion?): String = ""
}
