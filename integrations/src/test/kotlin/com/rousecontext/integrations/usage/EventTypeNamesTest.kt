package com.rousecontext.integrations.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the `UsageEvents.Event` type-code to name mapping (#987).
 *
 * Values checked against AOSP `core/java/android/app/usage/UsageEvents.java`:
 * 4 = CONTINUE_PREVIOUS_DAY, 21 = CONTINUING_FOREGROUND_SERVICE,
 * 22 = ROLLOVER_FOREGROUND_SERVICE, 31 = APP_COMPONENT_USED (MAX_EVENT_TYPE).
 */
class EventTypeNamesTest {

    @Test
    fun `4 is continue_previous_day`() {
        assertEquals("continue_previous_day", eventTypeToString(4))
    }

    @Test
    fun `21 is continuing_foreground_service`() {
        assertEquals("continuing_foreground_service", eventTypeToString(21))
    }

    @Test
    fun `22 is rollover_foreground_service`() {
        assertEquals("rollover_foreground_service", eventTypeToString(22))
    }

    @Test
    fun `31 is app_component_used`() {
        assertEquals("app_component_used", eventTypeToString(31))
    }

    @Test
    fun `every code from 1 to 31 has a distinct name`() {
        val names = (1..31).associateWith { eventTypeToString(it) }
        val unmapped = names.filterValues { it.startsWith("unknown(") }
        assertTrue("unmapped codes: $unmapped", unmapped.isEmpty())
        val duplicates = names.entries.groupBy({
            it.value
        }, { it.key }).filterValues { it.size > 1 }
        assertTrue("codes sharing a name: $duplicates", duplicates.isEmpty())
    }
}
