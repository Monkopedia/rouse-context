package com.rousecontext.app.ui.format

import org.junit.Assert.assertEquals
import org.junit.Test

class HealthFormatTest {
    @Test
    fun `durations`() {
        assertEquals("640 ms", HealthFormat.duration(640))
        assertEquals("1.2 s", HealthFormat.duration(1_200))
        assertEquals("5 s", HealthFormat.duration(5_000))
        assertEquals("7.8 s", HealthFormat.duration(7_800))
        assertEquals("30 s", HealthFormat.duration(30_000))
    }

    @Test
    fun `sizes`() {
        assertEquals("512 B", HealthFormat.bytes(512))
        assertEquals("210 KB", HealthFormat.bytes(210 * 1024))
        assertEquals("1 MB", HealthFormat.bytes(1024 * 1024))
        assertEquals("1.6 MB", HealthFormat.bytes(1_677_722))
        assertEquals("4 MB", HealthFormat.bytes(4L * 1024 * 1024))
    }

    @Test
    fun `days ago is counted in calendar days in the given zone`() {
        val zone = java.time.ZoneOffset.UTC
        val now = java.time.Instant.parse("2026-12-05T10:00:00Z").toEpochMilli()
        fun at(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
        assertEquals(0L, HealthFormat.daysAgo(at("2026-12-05T00:01:00Z"), now, zone))
        assertEquals(1L, HealthFormat.daysAgo(at("2026-12-04T23:59:00Z"), now, zone))
        assertEquals(2L, HealthFormat.daysAgo(at("2026-12-03T12:00:00Z"), now, zone))
    }
}
