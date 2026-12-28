package com.rousecontext.integrations.usage

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the `UsageEvents.Event` type-code to name mapping (#987).
 *
 * Every expected name is the lowercased constant name in AOSP
 * `core/java/android/app/usage/UsageEvents.java`, except 1 and 2, which use
 * the API 29 aliases `ACTIVITY_RESUMED = MOVE_TO_FOREGROUND` and
 * `ACTIVITY_PAUSED = MOVE_TO_BACKGROUND`. 31 is `MAX_EVENT_TYPE`.
 */
class EventTypeNamesTest {

    private val expected = mapOf(
        1 to "activity_resumed",
        2 to "activity_paused",
        3 to "end_of_day",
        4 to "continue_previous_day",
        5 to "configuration_change",
        6 to "system_interaction",
        7 to "user_interaction",
        8 to "shortcut_invocation",
        9 to "chooser_action",
        10 to "notification_seen",
        11 to "standby_bucket_changed",
        12 to "notification_interruption",
        13 to "slice_pinned_priv",
        14 to "slice_pinned",
        15 to "screen_interactive",
        16 to "screen_non_interactive",
        17 to "keyguard_shown",
        18 to "keyguard_hidden",
        19 to "foreground_service_start",
        20 to "foreground_service_stop",
        21 to "continuing_foreground_service",
        22 to "rollover_foreground_service",
        23 to "activity_stopped",
        24 to "activity_destroyed",
        25 to "flush_to_disk",
        26 to "device_shutdown",
        27 to "device_startup",
        28 to "user_unlocked",
        29 to "user_stopped",
        30 to "locus_id_set",
        31 to "app_component_used"
    )

    @Test
    fun `every code from 1 to 31 maps to its AOSP name`() {
        val actual = (1..31).associateWith { eventTypeToString(it) }
        assertEquals(expected, actual)
    }

    @Test
    fun `codes outside 1 to 31 are unknown`() {
        assertEquals("unknown(0)", eventTypeToString(0))
        assertEquals("unknown(32)", eventTypeToString(32))
    }
}
