package com.jarvis.assistant.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class VoiceprintManagerSoftVoiceTest {

    private fun synthSinePcm(freqHz: Double, amplitude: Double, durationMs: Int, sampleRate: Int = 16000): ByteArray {
        val count = (sampleRate * durationMs) / 1000
        val out = ByteArray(count * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val v = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude).toInt().coerceIn(-32768, 32767)
            bb.putShort(v.toShort())
        }
        return out
    }

    private fun maxAbsSample(pcm: ByteArray): Int {
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var m = 0
        for (i in 0 until bb.limit()) {
            val a = abs(bb.get(i).toInt())
            if (a > m) m = a
        }
        return m
    }

    @Test
    fun hasHumanSpeechActivity_acceptsSoftVoicedSpeechMatchingLogPeak() {
        // Amplitude 550 => RMS ~388 (matches real OnePlus log peak=388..393 that was previously dropped)
        val softVoiced = synthSinePcm(freqHz = 180.0, amplitude = 550.0, durationMs = 500)
        assertTrue(VoiceprintManager.hasHumanSpeechActivity(softVoiced))
    }

    @Test
    fun hasHumanSpeechActivity_rejectsNearSilence() {
        val quiet = synthSinePcm(freqHz = 180.0, amplitude = 60.0, durationMs = 500)
        assertFalse(VoiceprintManager.hasHumanSpeechActivity(quiet))
    }

    @Test
    fun normalizeSoftSpeechPcm_boostsVerifiedSoftVoiceUpTo4x() {
        val softVoiced = synthSinePcm(freqHz = 180.0, amplitude = 550.0, durationMs = 500)
        val boosted = VoiceprintManager.normalizeSoftSpeechPcm(softVoiced)
        val origPeak = maxAbsSample(softVoiced)
        val boostedPeak = maxAbsSample(boosted)
        assertTrue("Expected soft speech peak ($origPeak) to be boosted significantly, got $boostedPeak", boostedPeak >= origPeak * 3)
    }
}
