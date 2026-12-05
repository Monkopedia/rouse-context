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
}
