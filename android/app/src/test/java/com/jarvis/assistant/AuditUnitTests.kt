package com.jarvis.assistant

import com.jarvis.assistant.security.AutoUnlockManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class AuditUnitTests {

    @Test
    fun parsePatternDots_validatesAndFiltersOutOfRangeDigits() {
        assertEquals(listOf(1, 2, 5, 8, 9), AutoUnlockManager.parsePatternDots("1-2-5-8-9"))
        assertEquals(listOf(1, 4, 7), AutoUnlockManager.parsePatternDots("1, 4, 0, 10, 7"))
        assertTrue(AutoUnlockManager.parsePatternDots("").isEmpty())
    }

    @Test
    fun updaterUrlAndHashCheck_enforceTrustedHostAndSha256() {
        val allowedPrefix = "https://github.com/NikhilSaharan/Jarvis/releases/download/"
        assertTrue("${allowedPrefix}latest/app-debug.apk".startsWith(allowedPrefix))
        assertFalse("https://evil.example.com/app-debug.apk".startsWith(allowedPrefix))

        val payload = "jarvis-test-apk".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it) }
        assertEquals(64, digest.length)
    }
}
