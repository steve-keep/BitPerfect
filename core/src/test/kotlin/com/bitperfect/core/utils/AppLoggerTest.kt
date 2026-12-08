package com.bitperfect.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppLoggerTest {

    @Before
    fun setUp() {
        AppLogger.clearLogs()
    }

    @Test
    fun `records log levels and clears cleanly`() {
        AppLogger.d("TestTag", "debug msg")
        AppLogger.i("TestTag", "info msg")
        AppLogger.w("TestTag", "warn msg")
        AppLogger.e("TestTag", "error msg", IllegalStateException("boom"))

        assertEquals(4, AppLogger.getLogLineCount())
        val formatted = AppLogger.getFormattedLogs()
        assertTrue(formatted.contains("D/TestTag: debug msg"))
        assertTrue(formatted.contains("I/TestTag: info msg"))
        assertTrue(formatted.contains("W/TestTag: warn msg"))
        assertTrue(formatted.contains("E/TestTag: error msg"))
        assertTrue(formatted.contains("IllegalStateException: boom"))

        AppLogger.clearLogs()
        assertEquals(0, AppLogger.getLogLineCount())
        assertEquals("", AppLogger.getFormattedLogs())
    }

    @Test
    fun `caps circular buffer at 1000 newest entries`() {
        for (i in 1..1050) {
            AppLogger.d("Loop", "entry-$i")
        }
        assertEquals(1000, AppLogger.getLogLineCount())
        val formatted = AppLogger.getFormattedLogs()
        assertFalse(formatted.contains("entry-50\n"))
        assertTrue(formatted.contains("entry-51"))
        assertTrue(formatted.contains("entry-1050"))
    }
}
