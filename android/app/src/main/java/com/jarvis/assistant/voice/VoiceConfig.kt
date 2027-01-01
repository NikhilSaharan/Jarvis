package com.jarvis.assistant.voice

import android.content.Context

/**
 * Centralized Phase 2 voice capture & VAD configuration (M2, M6).
 * Holds calibrated ambient/band floors and tuned pause/length bounds so soft speech
 * works reliably without cutting sentences mid-pause.
 */
data class VoiceConfig(
    val ambientFloor: Double = DEFAULT_AMBIENT_FLOOR,
    val bandFloor: Double = DEFAULT_BAND_FLOOR,
    val minOnsetRms: Double = MIN_ONSET_RMS,
    val minOnsetBandRms: Double = MIN_ONSET_BAND_RMS,
    val onsetRmsMultiplier: Double = ONSET_RMS_MULTIPLIER,
    val onsetBandMultiplier: Double = ONSET_BAND_MULTIPLIER,
    val onsetFramesRequired: Int = ONSET_FRAMES_REQUIRED,
    val endSilenceMs: Long = END_SILENCE_MS,
    val minUtteranceMs: Long = MIN_UTTERANCE_MS,
    val maxUtteranceMs: Long = MAX_UTTERANCE_MS,
    val maxUtteranceMediaMs: Long = MAX_UTTERANCE_MEDIA_MS,
    val minCapturedActiveMs: Long = MIN_CAPTURED_ACTIVE_MS,
    val minPeakRms: Double = MIN_PEAK_RMS,
    val minPeakBandRms: Double = MIN_PEAK_BAND_RMS
) {
    fun computeOnsetRmsThreshold(currentFloor: Double): Double {
        return maxOf(minOnsetRms, currentFloor * onsetRmsMultiplier)
    }

    fun computeOnsetBandThreshold(currentBandFloor: Double): Double {
        return maxOf(minOnsetBandRms, currentBandFloor * onsetBandMultiplier)
    }

    companion object {
        private const val PREFS_NAME = "jarvis_config"
        private const val KEY_CALIBRATED_AMBIENT_FLOOR = "vad_calibrated_ambient_floor"
        private const val KEY_CALIBRATED_BAND_FLOOR = "vad_calibrated_band_floor"

        // Softer defaults (M2) so normal speech triggers without shouting
        const val DEFAULT_AMBIENT_FLOOR = 100.0
        const val DEFAULT_BAND_FLOOR = 45.0
        const val MIN_ONSET_RMS = 115.0
        const val MIN_ONSET_BAND_RMS = 65.0
        const val ONSET_RMS_MULTIPLIER = 1.55
        const val ONSET_BAND_MULTIPLIER = 1.80
        const val ONSET_FRAMES_REQUIRED = 2 // ~64ms (catches short words like "like"/"pause")

        // M6: Longer pause & clip limits so multi-clause commands aren't truncated
        const val END_SILENCE_MS = 650L
        const val MIN_UTTERANCE_MS = 260L
        const val MAX_UTTERANCE_MS = 9500L
        const val MAX_UTTERANCE_MEDIA_MS = 8000L
        const val MIN_CAPTURED_ACTIVE_MS = 110L
        const val MIN_PEAK_RMS = 130.0
        const val MIN_PEAK_BAND_RMS = 72.0

        /**
         * Computes a robust ambient noise floor (80th percentile) from calibration samples.
         */
        fun calibrateFromSamples(
            rmsSamples: List<Double>,
            bandSamples: List<Double>
        ): Pair<Double, Double> {
            val ambient = percentile(rmsSamples, 0.80, DEFAULT_AMBIENT_FLOOR).coerceIn(55.0, 1200.0)
            val band = percentile(bandSamples, 0.80, DEFAULT_BAND_FLOOR).coerceIn(28.0, 600.0)
            return ambient to band
        }

        private fun percentile(values: List<Double>, p: Double, fallback: Double): Double {
            if (values.isEmpty()) return fallback
            val sorted = values.filter { it.isFinite() && it >= 0.0 }.sorted()
            if (sorted.isEmpty()) return fallback
            val idx = ((sorted.size - 1) * p.coerceIn(0.0, 1.0)).toInt()
            return sorted[idx]
        }

        fun load(context: Context): VoiceConfig {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val ambient = prefs.getFloat(KEY_CALIBRATED_AMBIENT_FLOOR, DEFAULT_AMBIENT_FLOOR.toFloat())
                .toDouble().coerceIn(55.0, 1200.0)
            val band = prefs.getFloat(KEY_CALIBRATED_BAND_FLOOR, DEFAULT_BAND_FLOOR.toFloat())
                .toDouble().coerceIn(28.0, 600.0)
            return VoiceConfig(ambientFloor = ambient, bandFloor = band)
        }

        fun saveCalibration(context: Context, ambientFloor: Double, bandFloor: Double) {
            val safeAmbient = ambientFloor.coerceIn(55.0, 1200.0)
            val safeBand = bandFloor.coerceIn(28.0, 600.0)
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_CALIBRATED_AMBIENT_FLOOR, safeAmbient.toFloat())
                .putFloat(KEY_CALIBRATED_BAND_FLOOR, safeBand.toFloat())
                .apply()
        }
    }
}
