package com.jarvis.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceConfigTest {

    @Test
    fun defaults_applySofterThresholdsAndLongerPauseAndClipBounds() {
        val cfg = VoiceConfig()
        assertTrue(cfg.minOnsetRms < 165.0)
        assertTrue(cfg.minOnsetBandRms < 95.0)
        assertEquals(2, cfg.onsetFramesRequired)
        assertTrue(cfg.endSilenceMs in 600L..700L)
        assertTrue(cfg.maxUtteranceMediaMs in 8000L..10000L)
        assertTrue(cfg.maxUtteranceMs in 8000L..10000L)
    }

    @Test
    fun calibrateFromSamples_computesRobust80thPercentileAndClamps() {
        val (amb, band) = VoiceConfig.calibrateFromSamples(
            rmsSamples = listOf(80.0, 90.0, 100.0, 110.0, 120.0, 5000.0),
            bandSamples = listOf(30.0, 40.0, 45.0, 50.0, 55.0, 900.0)
        )
        assertEquals(120.0, amb, 0.01)
        assertEquals(55.0, band, 0.01)

        val (emptyAmb, emptyBand) = VoiceConfig.calibrateFromSamples(emptyList(), emptyList())
        assertEquals(VoiceConfig.DEFAULT_AMBIENT_FLOOR, emptyAmb, 0.01)
        assertEquals(VoiceConfig.DEFAULT_BAND_FLOOR, emptyBand, 0.01)
    }
}
