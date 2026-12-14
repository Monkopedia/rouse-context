package com.rousecontext.app

import com.rousecontext.integrations.outreach.OutreachMcpProvider
import com.rousecontext.notifications.AuthRequestNotifier
import com.rousecontext.notifications.FgsLimitNotifier
import com.rousecontext.notifications.LaunchRequestNotifier
import com.rousecontext.notifications.NotificationIdCounter
import com.rousecontext.notifications.PerToolCallNotifier
import com.rousecontext.notifications.SecurityCheckNotifier
import com.rousecontext.notifications.SessionSummaryNotifier
import com.rousecontext.work.TunnelForegroundService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every notification the app posts shares one id space per package, so a
 * computed id that lands on another family's id silently replaces that
 * notification (#331, #813, #929). Lives in `:app` because it is the only
 * module that sees every notifier.
 */
class NotificationIdRangesTest {

    private val fixedIds = mapOf(
        "foreground-service" to TunnelForegroundService.NOTIFICATION_ID,
        "fgs-limit" to FgsLimitNotifier.NOTIFICATION_ID,
        "self-cert-alert" to SecurityCheckNotifier.NOTIFICATION_ID_SELF_CERT_ALERT,
        "ct-log-alert" to SecurityCheckNotifier.NOTIFICATION_ID_CT_LOG_ALERT,
        "self-cert-info" to SecurityCheckNotifier.NOTIFICATION_ID_SELF_CERT_INFO,
        "ct-log-info" to SecurityCheckNotifier.NOTIFICATION_ID_CT_LOG_INFO
    )

    private fun counterSpan(base: Int) = base until base + NotificationIdCounter.WRAP_AT

    private val dynamicRanges = mapOf(
        "session-summary" to SessionSummaryNotifier.ID_RANGE,
        "auth-request" to AuthRequestNotifier.ID_RANGE,
        "per-tool-call" to counterSpan(PerToolCallNotifier.BASE_ID),
        "launch-request" to counterSpan(LaunchRequestNotifier.BASE_ID),
        "send_notification" to counterSpan(OutreachMcpProvider.NOTIFICATION_ID_BASE)
    )

    @Test
    fun `dynamic id ranges do not overlap each other`() {
        val names = dynamicRanges.keys.toList()
        for (i in names.indices) {
            for (j in i + 1 until names.size) {
                val a = dynamicRanges.getValue(names[i])
                val b = dynamicRanges.getValue(names[j])
                assertTrue(
                    "${names[i]} $a overlaps ${names[j]} $b",
                    a.last < b.first || b.last < a.first
                )
            }
        }
    }

    @Test
    fun `no dynamic id range contains a fixed id`() {
        for ((fixedName, id) in fixedIds) {
            for ((rangeName, range) in dynamicRanges) {
                assertTrue("$fixedName ($id) is inside $rangeName $range", id !in range)
            }
        }
    }

    @Test
    fun `fixed ids are distinct`() {
        assertEquals(fixedIds.toString(), fixedIds.size, fixedIds.values.toSet().size)
    }
}
