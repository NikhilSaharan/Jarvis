package com.jarvis.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCooldownTrackerTest {

    @Test
    fun parseRetryAfterMs_parsesClampsAndDefaults() {
        val tracker = ModelCooldownTracker(defaultCooldownMs = 30_000L, minCooldownMs = 1_000L, maxCooldownMs = 120_000L)
        assertEquals(15_000L, tracker.parseRetryAfterMs("15"))
        assertEquals(1_000L, tracker.parseRetryAfterMs("0"))
        assertEquals(120_000L, tracker.parseRetryAfterMs("999"))
        assertEquals(30_000L, tracker.parseRetryAfterMs(null))
        assertEquals(30_000L, tracker.parseRetryAfterMs("invalid"))
    }

    @Test
    fun orderedAvailable_skipsCoolingModelsAndRecoversAfterExpiry() {
        var now = 1_000L
        val tracker = ModelCooldownTracker(clockMs = { now })
        val models = listOf("whisper-large-v3-turbo", "whisper-large-v3")

        assertEquals(models, tracker.orderedAvailable(models))

        tracker.markRateLimited("whisper-large-v3-turbo", "10")
        assertTrue(tracker.isCoolingDown("whisper-large-v3-turbo"))
        assertEquals(listOf("whisper-large-v3"), tracker.orderedAvailable(models))

        now += 10_001L
        assertFalse(tracker.isCoolingDown("whisper-large-v3-turbo"))
        assertEquals(models, tracker.orderedAvailable(models))
    }

    @Test
    fun orderedAvailable_fallsBackToSoonestExpiringWhenAllCooling() {
        var now = 0L
        val tracker = ModelCooldownTracker(clockMs = { now })
        val models = listOf("model-a", "model-b")

        tracker.markRateLimited("model-a", "60")
        tracker.markRateLimited("model-b", "5")
        assertEquals(listOf("model-b"), tracker.orderedAvailable(models))
        assertTrue(tracker.availableOnly(models).isEmpty())
    }
}
