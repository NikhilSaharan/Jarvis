package com.jarvis.assistant.voice

import android.content.Context
import android.content.res.AssetManager
import com.jarvis.assistant.debug.JarvisLogStore
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * 100% Free, On-Device Neural Audio Pipeline powered by k2-fsa/sherpa-onnx (zero external accounts/API keys):
 * 1. **Silero VAD (`silero_vad.onnx`)**: Neural speech probability detector on 512-sample (32ms) chunks.
 * 2. **GTCRN Speech Denoiser (`gtcrn_simple.onnx`)**: Real-time convolutional-recurrent denoiser stripping
 *    traffic, horns, wind, and crowd noise before speaker verification or cloud STT.
 * 3. **KeywordSpotter (`Zipformer KWS`)**: Offline "Jarvis" / "Hey Jarvis" wake-word spotting.
 * 4. **3D-Speaker CAM++ (`SpeakerEmbeddingExtractor`)**: Deep neural speaker embeddings for crowd-proof Voice Lock.
 */
object SherpaOnnxAudioEngine {

    private const val ASSET_DIR = "sherpa"
    private const val GTCRN_ASSET = "$ASSET_DIR/gtcrn_simple.onnx"
    private const val SILERO_ASSET = "$ASSET_DIR/silero_vad.onnx"
    private const val KWS_DIR = "$ASSET_DIR/kws"

    private const val LOCAL_MODELS_DIR = "sherpa_models"
    private const val SPEAKER_MODEL_FILE = "3dspeaker_campplus_en_16k.onnx"
    private const val SPEAKER_MODEL_MARKER = ".ready_3dspeaker_v1"
    private const val SPEAKER_MODEL_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"

    private const val SAMPLE_RATE = 16000

    private val initLock = Any()
    private val vadLock = Any()
    private val denoiserLock = Any()
    private val kwsLock = Any()
    private val speakerLock = Any()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var coreInitialized = false

    @Volatile
    private var vadEngine: Vad? = null

    @Volatile
    private var denoiserEngine: OfflineSpeechDenoiser? = null

    @Volatile
    private var kwsEngine: KeywordSpotter? = null

    @Volatile
    private var speakerEngine: SpeakerEmbeddingExtractor? = null

    @Volatile
    private var speakerDownloadAttempted = false

    fun hasDenoiser(): Boolean = denoiserEngine != null
    fun hasSileroVad(): Boolean = vadEngine != null
    fun hasKeywordSpotter(): Boolean = kwsEngine != null
    fun hasNeuralSpeaker(): Boolean = speakerEngine != null

    /**
     * Loads bundled on-device neural engines (GTCRN, Silero VAD, KWS) synchronously from APK assets,
     * and loads 3D-Speaker CAM++ from local storage if already downloaded. Safe against missing assets/ABIs.
     */
    fun initializeCore(context: Context) {
        val appCtx = context.applicationContext
        if (coreInitialized) {
            if (speakerEngine == null) {
                tryLoadSpeakerExtractor(appCtx)
            }
            return
        }
        synchronized(initLock) {
            if (coreInitialized) return
            val assets = appCtx.assets
            val loadedParts = mutableListOf<String>()

            if (assetExists(assets, GTCRN_ASSET)) {
                try {
                    denoiserEngine = OfflineSpeechDenoiser(
                        assetManager = assets,
                        config = OfflineSpeechDenoiserConfig(
                            model = OfflineSpeechDenoiserModelConfig(
                                gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = GTCRN_ASSET),
                                numThreads = 2,
                                debug = false,
                                provider = "cpu"
                            )
                        )
                    )
                    loadedParts.add("GTCRN")
                } catch (t: Throwable) {
                    JarvisLogStore.log("SHERPA_WARN", "GTCRN load notice: ${t.message}")
                }
            }

            if (assetExists(assets, SILERO_ASSET)) {
                try {
                    vadEngine = Vad(
                        assetManager = assets,
                        config = VadModelConfig(
                            sileroVadModelConfig = SileroVadModelConfig(
                                model = SILERO_ASSET,
                                threshold = 0.40f,
                                minSilenceDuration = 0.28f,
                                minSpeechDuration = 0.20f,
                                windowSize = 512,
                                maxSpeechDuration = 6.0f
                            ),
                            sampleRate = SAMPLE_RATE,
                            numThreads = 1,
                            provider = "cpu",
                            debug = false
                        )
                    )
                    loadedParts.add("SileroVAD")
                } catch (t: Throwable) {
                    JarvisLogStore.log("SHERPA_WARN", "SileroVAD load notice: ${t.message}")
                }
            }

            if (assetExists(assets, "$KWS_DIR/encoder.onnx") &&
                assetExists(assets, "$KWS_DIR/decoder.onnx") &&
                assetExists(assets, "$KWS_DIR/joiner.onnx") &&
                assetExists(assets, "$KWS_DIR/tokens.txt") &&
                assetExists(assets, "$KWS_DIR/keywords.txt")
            ) {
                try {
                    kwsEngine = KeywordSpotter(
                        assetManager = assets,
                        config = KeywordSpotterConfig(
                            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
                            modelConfig = OnlineModelConfig(
                                transducer = OnlineTransducerModelConfig(
                                    encoder = "$KWS_DIR/encoder.onnx",
                                    decoder = "$KWS_DIR/decoder.onnx",
                                    joiner = "$KWS_DIR/joiner.onnx"
                                ),
                                tokens = "$KWS_DIR/tokens.txt",
                                numThreads = 2,
                                debug = false,
                                provider = "cpu",
                                modelType = "zipformer2"
                            ),
                            maxActivePaths = 4,
                            keywordsFile = "$KWS_DIR/keywords.txt",
                            keywordsScore = 1.6f,
                            keywordsThreshold = 0.25f,
                            numTrailingBlanks = 2
                        )
                    )
                    loadedParts.add("KWS")
                } catch (t: Throwable) {
                    JarvisLogStore.log("SHERPA_WARN", "KWS load notice: ${t.message}")
                }
            }

            if (tryLoadSpeakerExtractor(appCtx)) {
                loadedParts.add("3DSpeaker")
            }

            coreInitialized = true
            JarvisLogStore.log(
                "SHERPA_ENGINE",
                if (loadedParts.isEmpty()) "No bundled neural engines found; DSP fallback active."
                else "Loaded on-device neural engines: ${loadedParts.joinToString(" + ")}"
            )
        }
    }

    /**
     * Downloads the 3D-Speaker CAM++ neural embedding model (~29MB) once into app filesDir so
     * Voice Lock works with crowd/traffic-grade accuracy (no external API keys or accounts).
     */
    fun ensureSpeakerModelDownloadedSync(
        context: Context,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): Boolean {
        val appCtx = context.applicationContext
        if (speakerEngine != null || tryLoadSpeakerExtractor(appCtx)) return true
        if (speakerDownloadAttempted) return false
        speakerDownloadAttempted = true

        val dir = File(appCtx.filesDir, LOCAL_MODELS_DIR)
        if (!dir.exists()) dir.mkdirs()
        val destFile = File(dir, SPEAKER_MODEL_FILE)
        val tmpFile = File(dir, "$SPEAKER_MODEL_FILE.part")
        val marker = File(dir, SPEAKER_MODEL_MARKER)

        if (destFile.exists() && marker.exists() && destFile.length() > 5_000_000L) {
            return tryLoadSpeakerExtractor(appCtx)
        }

        return try {
            onProgress("Downloading Neural Voiceprint engine (~29 MB, One-Time)...")
            val req = Request.Builder().url(SPEAKER_MODEL_URL).build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    JarvisLogStore.log("SHERPA_WARN", "3DSpeaker download HTTP ${res.code}")
                    speakerDownloadAttempted = false
                    return false
                }
                val body = res.body ?: return false
                val total = body.contentLength()
                var readTotal = 0L
                var lastPct = -1
                if (tmpFile.exists()) tmpFile.delete()

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            if (isCancelled()) {
                                tmpFile.delete()
                                speakerDownloadAttempted = false
                                return false
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct && pct % 10 == 0) {
                                    lastPct = pct
                                    onProgress("Neural Voiceprint download: $pct%")
                                }
                            }
                        }
                    }
                }
            }
            if (tmpFile.length() < 5_000_000L) {
                tmpFile.delete()
                speakerDownloadAttempted = false
                return false
            }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            marker.writeText("ok")
            tryLoadSpeakerExtractor(appCtx)
        } catch (e: Exception) {
            JarvisLogStore.log("SHERPA_WARN", "3DSpeaker download notice: ${e.message}")
            try { tmpFile.delete() } catch (_: Exception) {}
            speakerDownloadAttempted = false
            false
        }
    }

    private fun tryLoadSpeakerExtractor(appCtx: Context): Boolean {
        if (speakerEngine != null) return true
        val dir = File(appCtx.filesDir, LOCAL_MODELS_DIR)
        val modelFile = File(dir, SPEAKER_MODEL_FILE)
        val marker = File(dir, SPEAKER_MODEL_MARKER)
        if (!modelFile.exists() || !marker.exists() || modelFile.length() < 5_000_000L) return false
        return try {
            speakerEngine = SpeakerEmbeddingExtractor(
                assetManager = null,
                config = SpeakerEmbeddingExtractorConfig(
                    model = modelFile.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                )
            )
            true
        } catch (t: Throwable) {
            JarvisLogStore.log("SHERPA_WARN", "3DSpeaker init notice: ${t.message}")
            false
        }
    }

    /**
     * Evaluates Silero VAD on a 512-sample (1024-byte) 16kHz PCM16 frame.
     * Returns true if Silero detects speech, or `null` if Silero VAD is unavailable.
     */
    fun isVadSpeechChunk(pcmBytes: ByteArray, length: Int): Boolean? {
        val vad = vadEngine ?: return null
        if (length < 1024) return null
        val samples = pcm16ToNormalizedFloats(pcmBytes, 1024)
        return synchronized(vadLock) {
            try {
                vad.acceptWaveform(samples)
                val detected = vad.isSpeechDetected()
                while (!vad.empty()) {
                    vad.pop()
                }
                detected
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun resetVad() {
        val vad = vadEngine ?: return
        synchronized(vadLock) {
            try {
                vad.reset()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Runs GTCRN speech enhancement on PCM16 16kHz audio to remove traffic, horns, wind, and crowd noise.
     * Returns clean PCM16 bytes (or the original buffer if GTCRN is unavailable).
     */
    fun denoisePcm16(pcmBytes: ByteArray): ByteArray {
        val denoiser = denoiserEngine ?: return pcmBytes
        if (pcmBytes.size < 640) return pcmBytes
        val floats = pcm16ToNormalizedFloats(pcmBytes, pcmBytes.size)
        val denoised = synchronized(denoiserLock) {
            try {
                denoiser.run(samples = floats, sampleRate = SAMPLE_RATE)
            } catch (t: Throwable) {
                JarvisLogStore.log("SHERPA_WARN", "GTCRN denoise fallback: ${t.message}")
                null
            }
        } ?: return pcmBytes
        if (denoised.samples.isEmpty()) return pcmBytes
        return normalizedFloatsToPcm16(denoised.samples)
    }

    /**
     * Runs offline Zipformer KWS on clean PCM16 16kHz audio to check for "Jarvis" / "Hey Jarvis".
     * Returns matched keyword tag (e.g., "@JARVIS") or null.
     */
    fun detectWakeWordPcm16(pcmBytes: ByteArray): String? {
        val spotter = kwsEngine ?: return null
        if (pcmBytes.size < 1024) return null
        val floats = pcm16ToNormalizedFloats(pcmBytes, pcmBytes.size)
        return synchronized(kwsLock) {
            var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
            try {
                stream = spotter.createStream("")
                stream.acceptWaveform(samples = floats, sampleRate = SAMPLE_RATE)
                // Flush trailing Zipformer context frames
                stream.acceptWaveform(samples = FloatArray(6400), sampleRate = SAMPLE_RATE)
                stream.inputFinished()
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                }
                val result = spotter.getResult(stream)
                result.keyword.trim().takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            } finally {
                try { stream?.release() } catch (_: Exception) {}
            }
        }
    }

    /**
     * Extracts a 3D-Speaker CAM++ neural speaker embedding from clean PCM16 16kHz speech.
     */
    fun extractSpeakerEmbeddingPcm16(pcmBytes: ByteArray): FloatArray? {
        val ext = speakerEngine ?: return null
        if (pcmBytes.size < 8000) return null // Need >=250ms speech
        val floats = pcm16ToNormalizedFloats(pcmBytes, pcmBytes.size)
        return synchronized(speakerLock) {
            var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
            try {
                stream = ext.createStream()
                stream.acceptWaveform(samples = floats, sampleRate = SAMPLE_RATE)
                stream.inputFinished()
                if (!ext.isReady(stream)) return@synchronized null
                ext.compute(stream)
            } catch (_: Throwable) {
                null
            } finally {
                try { stream?.release() } catch (_: Exception) {}
            }
        }
    }

    fun pcm16ToNormalizedFloats(pcmBytes: ByteArray, length: Int = pcmBytes.size): FloatArray {
        val count = length / 2
        if (count <= 0) return FloatArray(0)
        val out = FloatArray(count)
        val shortBuf = ByteBuffer.wrap(pcmBytes, 0, count * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
        for (i in 0 until count) {
            out[i] = shortBuf.get(i).toFloat() / 32768.0f
        }
        return out
    }

    fun normalizedFloatsToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        val shortBuf = ByteBuffer.wrap(out)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
        for (i in samples.indices) {
            val clamped = (samples[i] * 32767.0f)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            shortBuf.put(i, clamped)
        }
        return out
    }

    private fun assetExists(assets: AssetManager, path: String): Boolean {
        return try {
            assets.open(path).close()
            true
        } catch (_: Exception) {
            false
        }
    }
}
