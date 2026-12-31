package dev.bicycle.app

import dev.bicycle.app.ui.components.RelativeTime
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.components.relativeTimeOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatTest {
    @Test
    fun bytesUseBinaryUnits() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("0 B", formatBytes(-1))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.5 MB", formatBytes(1024L * 1024 * 3 / 2))
        assertEquals("2.0 GB", formatBytes(2L * 1024 * 1024 * 1024))
    }

    @Test
    fun relativeTimeBuckets() {
        val nowMs = 1_000_000_000_000L
        val nowSeconds = nowMs / 1000
        assertNull(relativeTimeOf(0, nowMs))
        assertEquals(RelativeTime.JustNow, relativeTimeOf(nowSeconds - 10, nowMs))
        assertEquals(RelativeTime.Minutes(2), relativeTimeOf(nowSeconds - 130, nowMs))
        assertEquals(RelativeTime.Hours(3), relativeTimeOf(nowSeconds - 3 * 3600 - 60, nowMs))
        assertEquals(RelativeTime.Days(2), relativeTimeOf(nowSeconds - 2 * 86400 - 60, nowMs))
    }
}
