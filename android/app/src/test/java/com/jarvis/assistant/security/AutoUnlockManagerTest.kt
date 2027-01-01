package com.jarvis.assistant.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoUnlockManagerTest {

    @Test
    fun parsePatternDots_acceptsValidDelimitersAndFiltersInvalidDigits() {
        assertEquals(listOf(1, 2, 5, 8, 9), AutoUnlockManager.parsePatternDots("1-2-5-8-9"))
        assertEquals(listOf(1, 4, 7), AutoUnlockManager.parsePatternDots("1, 4, 0, 10, abc, 7"))
        assertTrue(AutoUnlockManager.parsePatternDots("").isEmpty())
    }

    @Test
    fun formatPatternDots_joinsDigitsWithHyphens() {
        assertEquals("1-5-9", AutoUnlockManager.formatPatternDots(listOf(1, 5, 9)))
        assertEquals("", AutoUnlockManager.formatPatternDots(emptyList()))
    }
}
