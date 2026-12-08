package com.rousecontext.app.ui.format

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Compact numbers for the integration-health views (#844): "640 ms", "7.8 s",
 * "210 KB", "1.6 MB". One decimal at most, dropped when it is zero, so the
 * budgets read "5 s" and "1 MB". Binary units (1 MB = 1024 KB), matching the
 * caps.
 */
object HealthFormat {
    private const val MS_PER_SECOND = 1000L
    private const val KIB = 1024L
    private const val MIB = KIB * KIB
    private const val TENTHS = 10L

    fun duration(ms: Long): String = if (ms < MS_PER_SECOND) {
        "$ms ms"
    } else {
        "${tenths(ms, MS_PER_SECOND)} s"
    }

    fun bytes(bytes: Long): String = when {
        bytes < KIB -> "$bytes B"
        bytes < MIB -> "${(bytes + KIB / 2) / KIB} KB"
        else -> "${tenths(bytes, MIB)} MB"
    }

    /** Calendar days from [epochMillis] to [nowMs] in [zone]: 0 today, 1 yesterday. */
    fun daysAgo(epochMillis: Long, nowMs: Long, zone: ZoneId): Long = ChronoUnit.DAYS.between(
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate(),
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    )

    /** [value] / [unit] rounded to one decimal, without a trailing ".0". */
    private fun tenths(value: Long, unit: Long): String {
        val scaled = (value * TENTHS + unit / 2) / unit
        val whole = scaled / TENTHS
        val fraction = scaled % TENTHS
        return if (fraction == 0L) "$whole" else "$whole.$fraction"
    }
}
