package com.jarvis.assistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.gson.JsonParser
import com.jarvis.assistant.debug.JarvisLogStore
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Passive, 100% Zero-AudioFocus continuous speech capture & speaker-verification engine.
 *
 * Key properties:
 * 1. NEVER calls AudioManager.requestAudioFocus() and NEVER launches Android SpeechRecognizer,
 *    so Hotstar, Instagram Reels, YouTube, and music keep playing cleanly without pauses or muting.
 * 2. Requires NO mandatory "Jarvis" wake word — uses adaptive Voice Activity Detection (VAD)
 *    with a 384ms pre-roll ring buffer to capture spoken commands naturally.
 * 3. Runs offline Vosk + SpeakerModel (128-dim x-vectors) ON-DEVICE before triggering Gemini,
 *    ignoring strangers and movie/Reel dialogue when Voice Lock is trained.
 */
class PassiveVoiceCaptureEngine(
    context: Context,
    private val onUtteranceReady: (CapturedUtterance) -> Unit,
    private val onStatusUpdate: (State, String) -> Unit
) {

    enum class State {
        INITIALIZING,
        DOWNLOADING,
        LISTENING,
        PAUSED,
        WAITING_NETWORK,
        WAITING_PERMISSION,
        STOPPED
    }

    data class CapturedUtterance(
        val wavBytes: ByteArray,
        val voskHint: String,
        val verification: VoiceprintManager.VerificationResult,
        val durationMs: Long,
        val isMediaPlaying: Boolean,
        val rawPcm: ByteArray = ByteArray(0),
        val isInActiveCall: Boolean = false
    )

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHUNK_BYTES = 1024 // 32ms @ 16kHz PCM16 mono
        private const val PRE_ROLL_FRAMES = 10 // ~320ms pre-roll so starting consonants never clip
        private const val ONSET_FRAMES_REQUIRED = 3 // ~96ms sustained voice trigger (blocks single spikes/clicks)
        private const val END_SILENCE_MS = 320L
        private const val MIN_UTTERANCE_MS = 260L
        private const val MAX_UTTERANCE_MS = 5500L
        private const val MAX_UTTERANCE_MEDIA_MS = 3400L
        private const val BYTES_PER_MS = 32 // 16000 * 2 / 1000

        /**
         * Computes voice-bandpass (4-tap FIR: 0.25 * (x[n] + x[n-1] - x[n-2] - x[n-3])) RMS.
         * Attenuates <150Hz fan/wind rumble (-28dB), >6kHz mic hiss, and broadband white noise (-6dB),
         * while preserving 1kHz-4.5kHz human speech formants & consonants.
         */
        private fun computeSpeechBandRms(pcmBytes: ByteArray, length: Int): Double {
            val count = length / 2
            if (count <= 3) return 0.0
            fun sampleAt(byteIdx: Int): Double =
                ((pcmBytes[byteIdx + 1].toInt() shl 8) or (pcmBytes[byteIdx].toInt() and 0xFF)).toShort().toDouble()
            var p1 = sampleAt(4)
            var p2 = sampleAt(2)
            var p3 = sampleAt(0)
            var sumSq = 0.0
            var idx = 6
            while (idx + 1 < length) {
                val sample = sampleAt(idx)
                val bp = 0.25 * (sample + p1 - p2 - p3)
                p3 = p2
                p2 = p1
                p1 = sample
                sumSq += bp * bp
                idx += 2
            }
            return kotlin.math.sqrt(sumSq / (count - 3).coerceAtLeast(1))
        }

        private const val ASR_DIR_NAME = "vosk-model-en-in"
        private const val ASR_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
        private const val ASR_MARKER = ".ready_en_in_0_4"

        private const val SPK_DIR_NAME = "vosk-model-spk"
        private const val SPK_URL = "https://alphacephei.com/vosk/models/vosk-model-spk-0.4.zip"
        private const val SPK_MARKER = ".ready_spk_0_4"

        private val sharedHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        fun areModelsDownloaded(context: Context): Boolean {
            val filesDir = context.applicationContext.filesDir
            val asrDir = File(filesDir, ASR_DIR_NAME)
            val spkDir = File(filesDir, SPK_DIR_NAME)
            return isAsrModelValid(asrDir) && isSpkModelValid(spkDir)
        }

        private fun isAsrModelValid(dir: File): Boolean {
            return dir.isDirectory &&
                File(dir, ASR_MARKER).exists() &&
                File(dir, "conf/model.conf").exists() &&
                File(dir, "am/final.mdl").exists()
        }

        private fun isSpkModelValid(dir: File): Boolean {
            return dir.isDirectory &&
                File(dir, SPK_MARKER).exists() &&
                File(dir, "final.ext.raw").exists()
        }

        fun ensureModelsDownloadedSync(
            context: Context,
            isCancelled: () -> Boolean,
            onProgress: (String) -> Unit,
            onActiveCallChange: (Call?) -> Unit = {}
        ): Pair<File, File>? {
            val appCtx = context.applicationContext
            // Clean up legacy en-us model directory from v1.3.1 if present to save phone storage
            try {
                val legacyDir = File(appCtx.filesDir, "vosk-model")
                if (legacyDir.exists()) legacyDir.deleteRecursively()
            } catch (_: Exception) {
            }

            val asrDir = File(appCtx.filesDir, ASR_DIR_NAME)
            if (!isAsrModelValid(asrDir)) {
                val ok = downloadAndInstallZip(
                    cacheDir = appCtx.cacheDir,
                    filesDir = appCtx.filesDir,
                    url = ASR_URL,
                    zipName = "vosk-en-in.zip",
                    targetDir = asrDir,
                    markerName = ASR_MARKER,
                    requiredFiles = listOf("conf/model.conf", "am/final.mdl"),
                    label = "Voice engine",
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    onActiveCallChange = onActiveCallChange
                )
                if (!ok) return null
            }

            val spkDir = File(appCtx.filesDir, SPK_DIR_NAME)
            if (!isSpkModelValid(spkDir)) {
                val ok = downloadAndInstallZip(
                    cacheDir = appCtx.cacheDir,
                    filesDir = appCtx.filesDir,
                    url = SPK_URL,
                    zipName = "vosk-spk.zip",
                    targetDir = spkDir,
                    markerName = SPK_MARKER,
                    requiredFiles = listOf("final.ext.raw"),
                    label = "Voice Lock model",
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    onActiveCallChange = onActiveCallChange
                )
                if (!ok) return null
            }

            return asrDir to spkDir
        }

        private fun downloadAndInstallZip(
            cacheDir: File,
            filesDir: File,
            url: String,
            zipName: String,
            targetDir: File,
            markerName: String,
            requiredFiles: List<String>,
            label: String,
            isCancelled: () -> Boolean,
            onProgress: (String) -> Unit,
            onActiveCallChange: (Call?) -> Unit
        ): Boolean {
            val zipFile = File(cacheDir, zipName)
            val stagingDir = File(filesDir, "${targetDir.name}-staging")
            return try {
                if (zipFile.exists()) zipFile.delete()
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                onProgress("$label download ho raha hai (0%)...")
                JarvisLogStore.log("VOICE_ENGINE", "Downloading $label: $url")

                val request = Request.Builder().url(url).build()
                val call = sharedHttpClient.newCall(request)
                onActiveCallChange(call)

                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("Empty body")
                    val total = body.contentLength()
                    var downloaded = 0L
                    var lastPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(zipFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (isCancelled()) throw IOException("Cancelled")
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct && (pct % 15 == 0 || pct == 100)) {
                                        lastPct = pct
                                        onProgress("$label download ho raha hai ($pct%)...")
                                    }
                                }
                            }
                        }
                    }
                }
                onActiveCallChange(null)

                onProgress("$label extract ho raha hai...")
                unzipSafely(zipFile, stagingDir)

                val resolved = resolveExtractedRoot(stagingDir, requiredFiles)
                for (req in requiredFiles) {
                    if (!File(resolved, req).exists()) {
                        throw IOException("Missing extracted model file: $req")
                    }
                }

                if (targetDir.exists()) targetDir.deleteRecursively()
                if (!resolved.renameTo(targetDir)) {
                    resolved.copyRecursively(targetDir, overwrite = true)
                }
                File(targetDir, markerName).writeText("ready\n")
                JarvisLogStore.log("VOICE_ENGINE", "$label ready at ${targetDir.absolutePath}")
                true
            } catch (e: Exception) {
                JarvisLogStore.log("VOICE_ENGINE_WARN", "$label download error: ${e.message}")
                false
            } finally {
                onActiveCallChange(null)
                try {
                    if (zipFile.exists()) zipFile.delete()
                } catch (_: Exception) {
                }
                try {
                    if (stagingDir.exists()) stagingDir.deleteRecursively()
                } catch (_: Exception) {
                }
            }
        }

        private fun unzipSafely(zipFile: File, destDir: File) {
            val canonicalDest = destDir.canonicalPath
            ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val outFile = File(destDir, entry.name)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(canonicalDest + File.separator) && outCanonical != canonicalDest) {
                        throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val len = zis.read(buf)
                                if (len <= 0) break
                                fos.write(buf, 0, len)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }

        private fun resolveExtractedRoot(stagingDir: File, requiredFiles: List<String>): File {
            if (requiredFiles.all { File(stagingDir, it).exists() }) return stagingDir
            val subDirs = stagingDir.listFiles()?.filter { it.isDirectory }.orEmpty()
            if (subDirs.size == 1) return subDirs[0]
            return stagingDir
        }

        fun createPassiveAudioRecord(bufferSize: Int): AudioRecord? {
            val sources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
            for (src in sources) {
                try {
                    val ar = AudioRecord(
                        src,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                    if (ar.state == AudioRecord.STATE_INITIALIZED) return ar
                    ar.release()
                } catch (_: Exception) {
                }
            }
            return null
        }

        fun parseVoskJson(jsonStr: String?): Triple<String, FloatArray?, Int> {
            if (jsonStr.isNullOrBlank()) return Triple("", null, 0)
            return try {
                val obj = JsonParser.parseString(jsonStr).asJsonObject
                val text = obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val spkFrames = obj.get("spk_frames")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val spkArr = obj.get("spk")?.takeIf { it.isJsonArray }?.asJsonArray
                val spkVec = if (spkArr != null && spkArr.size() > 0) {
                    FloatArray(spkArr.size()) { i -> spkArr.get(i).asFloat }
                } else null
                Triple(text, spkVec, spkFrames)
            } catch (_: Exception) {
                Triple("", null, 0)
            }
        }

        class SpkAccumulator {
            private var sumVec: DoubleArray? = null
            private var totalFrames = 0
            private val texts = mutableListOf<String>()

            fun consume(jsonStr: String?) {
                val (text, spkVec, frames) = parseVoskJson(jsonStr)
                if (text.isNotBlank()) texts.add(text)
                if (spkVec != null && spkVec.isNotEmpty() && frames > 0) {
                    val acc = sumVec ?: DoubleArray(spkVec.size).also { sumVec = it }
                    if (acc.size == spkVec.size) {
                        val w = frames.toDouble()
                        for (i in spkVec.indices) {
                            acc[i] += spkVec[i] * w
                        }
                        totalFrames += frames
                    }
                }
            }

            fun hasFrames(): Int = totalFrames

            fun build(): Triple<String, FloatArray?, Int> {
                val joinedText = texts.joinToString(" ").trim()
                val acc = sumVec
                if (acc == null || totalFrames <= 0) return Triple(joinedText, null, 0)
                val out = FloatArray(acc.size) { i -> (acc[i] / totalFrames.toDouble()).toFloat() }
                return Triple(joinedText, out, totalFrames)
            }
        }

        private fun feedRecognizerChunk(
            recognizer: Recognizer,
            bytes: ByteArray,
            len: Int,
            accumulator: SpkAccumulator
        ): Boolean {
            val hitEndpoint = recognizer.acceptWaveForm(bytes, len)
            if (hitEndpoint) {
                accumulator.consume(recognizer.result)
            }
            return hitEndpoint
        }

        /**
         * Collapses long silent pauses (>96ms) inside an utterance so Vosk doesn't fragment
         * a multi-pause sentence into <50-frame pieces when computing the final x-vector.
         */
        private fun extractDenseSpkFallback(
            recognizer: Recognizer,
            rawPcm: ByteArray,
            noiseFloorHint: Double
        ): Triple<String, FloatArray?, Int> {
            return try {
                recognizer.reset()
                val acc = SpkAccumulator()
                val gateThr = (noiseFloorHint * 1.18).coerceIn(190.0, 420.0)
                var pos = 0
                var quietRun = 0
                val step = CHUNK_BYTES
                var fedAny = false
                while (pos + step <= rawPcm.size) {
                    val slice = rawPcm.copyOfRange(pos, pos + step)
                    val rms = VoiceprintManager.computePcmRms(slice, step)
                    if (rms >= gateThr) {
                        quietRun = 0
                        feedRecognizerChunk(recognizer, slice, step, acc)
                        fedAny = true
                    } else if (quietRun < 2) { // preserve max 64ms pause cushion for phoneme transitions
                        quietRun++
                        feedRecognizerChunk(recognizer, slice, step, acc)
                        fedAny = true
                    }
                    pos += step
                }
                if (pos < rawPcm.size) {
                    val rem = rawPcm.copyOfRange(pos, rawPcm.size)
                    feedRecognizerChunk(recognizer, rem, rem.size, acc)
                    fedAny = true
                }
                if (fedAny) {
                    acc.consume(recognizer.finalResult)
                }
                recognizer.reset()
                acc.build()
            } catch (_: Exception) {
                Triple("", null, 0)
            }
        }

        data class EnrollmentRecording(
            val sample: VoiceprintManager.EnrollmentSample,
            val wavBytes: ByteArray,
            val voskText: String
        )

        /**
         * Records one natural enrollment phrase (~1s..7s) from the device mic and extracts
         * its 128-dim Vosk speaker x-vector, pitch (F0), WAV audio, and phonetic hint.
         */
        fun recordEnrollmentPhrase(
            context: Context,
            isCancelled: () -> Boolean,
            finishRequested: () -> Boolean = { false },
            onProgress: (status: String, levelPct: Int, startedSpeech: Boolean) -> Unit,
            minSpkFrames: Int = 55,
            minSpokenMs: Long = 1800L
        ): Result<EnrollmentRecording> {
            val appCtx = context.applicationContext
            val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val dirs = ensureModelsDownloadedSync(
                context = appCtx,
                isCancelled = isCancelled,
                onProgress = { msg -> onProgress(msg, 0, false) }
            ) ?: return Result.failure(IOException("Offline voice models download nahi ho sake (internet check karein)."))

            SherpaOnnxAudioEngine.initializeCore(appCtx)
            SherpaOnnxAudioEngine.ensureSpeakerModelDownloadedSync(
                context = appCtx,
                isCancelled = isCancelled,
                onProgress = { msg -> onProgress(msg, 0, false) }
            )

            val (asrDir, spkDir) = dirs
            var model: Model? = null
            var spkModel: SpeakerModel? = null
            var recognizer: Recognizer? = null
            var micSession: HeadsetMicRouter.MicSession? = null
            var aec: AcousticEchoCanceler? = null

            return try {
                onProgress("Engine ready ho raha hai...", 0, false)
                model = Model(asrDir.absolutePath)
                spkModel = SpeakerModel(spkDir.absolutePath)
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat()).apply {
                    setSpeakerModel(spkModel)
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val audioBufSize = maxOf(minBuf * 2, 8192)
                var retryAttempt = 0
                while (micSession == null && retryAttempt < 4 && !isCancelled()) {
                    micSession = HeadsetMicRouter.openBestAudioRecord(
                        context = appCtx,
                        audioManager = audioManager,
                        sampleRate = SAMPLE_RATE,
                        bufferSize = audioBufSize,
                        isMediaPlaying = false
                    )
                    if (micSession == null) {
                        retryAttempt++
                        try { Thread.sleep(160L) } catch (_: InterruptedException) {}
                    }
                }
                val activeSession = micSession ?: return Result.failure(
                    IOException("Microphone busy hai, thodi der baad try karein.")
                )
                val activeRecord = activeSession.audioRecord

                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(activeRecord.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Exception) {
                }

                val chunk = ByteArray(CHUNK_BYTES)
                val preRoll = ArrayDeque<ByteArray>()
                val pcmOut = ByteArrayOutputStream()
                val spkAccumulator = SpkAccumulator()
                var startedSpeech = false
                var speechStartMs = 0L
                var lastVoiceMs = 0L
                val loopStartMs = System.currentTimeMillis()
                var noiseFloor = 260.0
                var onsetCount = 0

                activeRecord.startRecording()
                onProgress("Ab bolein (2-4 second)...", 0, false)

                while (!isCancelled()) {
                    val now = System.currentTimeMillis()
                    if (!startedSpeech && (now - loopStartMs) > 10_000L) {
                        return Result.failure(IOException("Koi aawaz nahi sunai di — kripya mic ke paas bolein."))
                    }
                    if (startedSpeech && ((now - speechStartMs) > 7500L || (finishRequested() && (now - speechStartMs) >= 900L))) {
                        break
                    }

                    val read = activeRecord.read(chunk, 0, chunk.size)
                    if (read <= 0) break

                    val rms = VoiceprintManager.computePcmRms(chunk, read)
                    val levelPct = ((rms / 3200.0) * 100.0).toInt().coerceIn(0, 100)

                    if (!startedSpeech) {
                        noiseFloor = (noiseFloor * 0.94 + rms * 0.06).coerceIn(140.0, 540.0)
                        val onsetThr = maxOf(380.0, noiseFloor * 1.85)
                        preRoll.addLast(chunk.copyOf(read))
                        while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()

                        if (rms >= onsetThr) {
                            onsetCount++
                            if (onsetCount >= 3) {
                                startedSpeech = true
                                speechStartMs = now
                                lastVoiceMs = now
                                for (pf in preRoll) {
                                    pcmOut.write(pf)
                                    feedRecognizerChunk(recognizer, pf, pf.size, spkAccumulator)
                                }
                                preRoll.clear()
                                onProgress("Sun raha hoon...", levelPct, true)
                            }
                        } else {
                            onsetCount = 0
                            onProgress("Ab bolein...", levelPct, false)
                        }
                    } else {
                        pcmOut.write(chunk, 0, read)
                        feedRecognizerChunk(recognizer, chunk, read, spkAccumulator)
                        val offsetThr = maxOf(220.0, minOf(noiseFloor * 1.25, 420.0))
                        if (rms >= offsetThr) {
                            lastVoiceMs = now
                        }
                        val secStr = "%.1f".format((now - speechStartMs) / 1000.0)
                        onProgress("Recording (${secStr}s)...", levelPct, true)
                        val spokenSoFar = now - speechStartMs
                        if (spokenSoFar >= minSpokenMs && (now - lastVoiceMs) >= 1350L) {
                            break
                        }
                    }
                }

                if (isCancelled()) return Result.failure(IOException("Cancelled"))

                spkAccumulator.consume(recognizer.finalResult)
                var (voskText, spkVec, spkFrames) = spkAccumulator.build()
                val rawPcm = pcmOut.toByteArray()
                val cleanPcm = VoiceprintManager.trimTrailingSilencePcm(rawPcm)
                val denoisedPcm = SherpaOnnxAudioEngine.denoisePcm16(cleanPcm)
                val evalPcm = if (SherpaOnnxAudioEngine.hasDenoiser() && VoiceprintManager.computePcmRms(denoisedPcm) >= 32.0) {
                    denoisedPcm
                } else {
                    cleanPcm
                }
                val acFeatures = VoiceprintManager.extractAcousticFeatures(evalPcm)
                val neuralVec = SherpaOnnxAudioEngine.extractSpeakerEmbeddingPcm16(evalPcm)

                if ((spkVec == null || spkVec.isEmpty() || spkFrames < minSpkFrames) && acFeatures.voicedFrames < 14) {
                    val (denseText, denseVec, denseFrames) = extractDenseSpkFallback(recognizer, rawPcm, noiseFloor)
                    if (denseVec != null && denseVec.isNotEmpty() && denseFrames > spkFrames) {
                        spkVec = denseVec
                        spkFrames = denseFrames
                        if (voskText.isBlank()) voskText = denseText
                    }
                }

                val hasUsableAcoustic = acFeatures.voicedFrames >= 14 && acFeatures.vector.isNotEmpty()
                val hasUsableVosk = spkVec != null && spkVec.isNotEmpty() && spkFrames >= minSpkFrames
                val hasUsableNeural = neuralVec != null && neuralVec.isNotEmpty()
                if (!hasUsableAcoustic && !hasUsableVosk && !hasUsableNeural) {
                    return Result.failure(
                        IOException("Sample bahut chhota ya unclear tha (voice=${acFeatures.voicedFrames}). Thoda clear 2 sec bolein.")
                    )
                }

                val wav = VoiceprintManager.pcm16ToWav(evalPcm, SAMPLE_RATE)
                Result.success(
                    EnrollmentRecording(
                        sample = VoiceprintManager.EnrollmentSample(
                            spkVector = spkVec ?: FloatArray(0),
                            spkFrames = maxOf(spkFrames, acFeatures.voicedFrames),
                            pitchHz = acFeatures.pitchHz,
                            acousticVector = acFeatures.vector,
                            voicedFrames = acFeatures.voicedFrames,
                            neuralVector = neuralVec
                        ),
                        wavBytes = wav,
                        voskText = voskText
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                try { aec?.release() } catch (_: Exception) {}
                HeadsetMicRouter.closeSession(audioManager, micSession)
                try { recognizer?.close() } catch (_: Exception) {}
                try { spkModel?.close() } catch (_: Exception) {}
                try { model?.close() } catch (_: Exception) {}
            }
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "JarvisPassiveAudioWorker").apply { isDaemon = true }
    }

    @Volatile
    private var desiredListening = false

    @Volatile
    private var captureActive = false

    @Volatile
    private var pausedForExecution = false

    @Volatile
    private var dispatchInFlight = false

    @Volatile
    var forceForwardForChallenge = false

    fun setDispatchInFlight(inFlight: Boolean) {
        dispatchInFlight = inFlight
    }

    @Volatile
    private var released = false

    @Volatile
    private var workerScheduled = false

    @Volatile
    private var activeDownloadCall: Call? = null

    private var voskModel: Model? = null
    private var voskSpkModel: SpeakerModel? = null
    private var voskRecognizer: Recognizer? = null
    private var currentState: State = State.PAUSED
    private var lastAudioInitWarnAtMs = 0L
    private var lastRejectForwardMs = 0L

    fun startListening() {
        if (released) return
        pausedForExecution = false
        desiredListening = true
        scheduleWorkerPump()
    }

    fun pauseForProcessing(reason: String = "paused") {
        pausedForExecution = true
        desiredListening = false
        captureActive = false
        if (!released && currentState != State.STOPPED) {
            notifyState(State.PAUSED, reason)
        }
    }

    fun resumeListening() {
        if (released) return
        pausedForExecution = false
        desiredListening = true
        scheduleWorkerPump()
    }

    fun release() {
        released = true
        desiredListening = false
        captureActive = false
        try {
            activeDownloadCall?.cancel()
        } catch (_: Exception) {
        }
        activeDownloadCall = null
        notifyState(State.STOPPED, "Stopped")
        try {
            workerExecutor.execute { cleanupNativeResources() }
            workerExecutor.shutdown()
        } catch (_: Exception) {
        }
    }

    private fun scheduleWorkerPump() {
        synchronized(this) {
            if (released || workerScheduled) return
            workerScheduled = true
        }
        try {
            workerExecutor.execute {
                try {
                    runWorkerPump()
                } finally {
                    synchronized(this@PassiveVoiceCaptureEngine) {
                        workerScheduled = false
                        if (desiredListening && !pausedForExecution && !released) {
                            mainHandler.postDelayed({
                                if (desiredListening && !pausedForExecution && !released) {
                                    scheduleWorkerPump()
                                }
                            }, 250L)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            synchronized(this) { workerScheduled = false }
        }
    }

    private fun runWorkerPump() {
        while (desiredListening && !pausedForExecution && !released) {
            val hasPerm = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                notifyState(State.WAITING_PERMISSION, "Mic permission chahiye Sir")
                sleepQuietly(3000L)
                continue
            }

            if (!ensureNativeModelsLoaded()) {
                if (!desiredListening || released) break
                notifyState(State.WAITING_NETWORK, "Offline voice engine ke liye internet wait...")
                sleepQuietly(8000L)
                continue
            }

            if (!desiredListening || pausedForExecution || released) break

            val audioMode = try {
                audioManager.mode
            } catch (_: Exception) {
                AudioManager.MODE_NORMAL
            }
            val inActiveCall = audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION
            val canConcurrentInCall = com.jarvis.assistant.JarvisAccessibilityService.isServiceRunning
            if (inActiveCall && !canConcurrentInCall) {
                notifyState(State.PAUSED, "Call chal rahi hai — mic paused")
                sleepQuietly(1200L)
                continue
            }

            if (SpeakerHelper.isAnySpeaking()) {
                sleepQuietly(220L)
                continue
            }

            val hitZeroMute = runContinuousVadLoop()

            if (desiredListening && !pausedForExecution && !released) {
                sleepQuietly(if (inActiveCall && hitZeroMute) 3500L else 1000L)
            }
        }
    }

    private fun ensureNativeModelsLoaded(): Boolean {
        SherpaOnnxAudioEngine.initializeCore(appContext)
        if (voskModel != null && voskRecognizer != null) {
            if (!SherpaOnnxAudioEngine.hasNeuralSpeaker() && VoiceprintManager.isLockActive(appContext)) {
                SherpaOnnxAudioEngine.ensureSpeakerModelDownloadedSync(appContext)
            }
            return true
        }

        notifyState(State.INITIALIZING, "Offline Neural + Voice Lock engine check ho raha hai...")
        val dirs = ensureModelsDownloadedSync(
            context = appContext,
            isCancelled = { !desiredListening || released },
            onProgress = { msg -> notifyState(State.DOWNLOADING, msg) },
            onActiveCallChange = { call -> activeDownloadCall = call }
        ) ?: return false

        SherpaOnnxAudioEngine.ensureSpeakerModelDownloadedSync(
            context = appContext,
            isCancelled = { !desiredListening || released },
            onProgress = { msg -> notifyState(State.DOWNLOADING, msg) }
        )

        val (asrDir, spkDir) = dirs
        return try {
            notifyState(State.INITIALIZING, "Voice + Speaker engine load ho raha hai...")
            val model = Model(asrDir.absolutePath)
            val spkModel = SpeakerModel(spkDir.absolutePath)
            val recognizer = Recognizer(model, SAMPLE_RATE.toFloat()).apply {
                setSpeakerModel(spkModel)
            }
            voskModel = model
            voskSpkModel = spkModel
            voskRecognizer = recognizer
            JarvisLogStore.log(
                "VOICE_ENGINE",
                "Zero-AudioFocus engine loaded (GTCRN=${SherpaOnnxAudioEngine.hasDenoiser()}, SileroVAD=${SherpaOnnxAudioEngine.hasSileroVad()}, KWS=${SherpaOnnxAudioEngine.hasKeywordSpotter()}, 3DSpeaker=${SherpaOnnxAudioEngine.hasNeuralSpeaker()})."
            )
            true
        } catch (e: Exception) {
            JarvisLogStore.log("VOICE_ENGINE_ERR", "Native model load failed: ${e.message}")
            cleanupNativeResources()
            false
        }
    }

    private fun runContinuousVadLoop(): Boolean {
        val recognizer = voskRecognizer ?: return false
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false

        val audioBufSize = maxOf(minBuf * 2, 8192)
        val initialMedia = try {
            audioManager.isMusicActive
        } catch (_: Exception) {
            false
        }
        val micSession = HeadsetMicRouter.openBestAudioRecord(
            context = appContext,
            audioManager = audioManager,
            sampleRate = SAMPLE_RATE,
            bufferSize = audioBufSize,
            isMediaPlaying = initialMedia
        )
        if (micSession == null) {
            val now = System.currentTimeMillis()
            if (now - lastAudioInitWarnAtMs >= 30_000L) {
                lastAudioInitWarnAtMs = now
                JarvisLogStore.log("VOICE_ENGINE_WARN", "AudioRecord busy/awaiting unlock; retrying gently.")
            }
            return false
        }
        val audioRecord = micSession.audioRecord
        JarvisLogStore.log(
            "MIC_ROUTE",
            "Active mic='${micSession.deviceLabel}' route=${micSession.routeKind} unprocessed=${micSession.usesUnprocessedSource} sco=${micSession.scoActivated}"
        )

        var aec: AcousticEchoCanceler? = null
        try {
            if (!micSession.usesUnprocessedSource && AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }

        val chunk = ByteArray(CHUNK_BYTES)
        val preRoll = ArrayDeque<ByteArray>()
        val utterancePcm = ByteArrayOutputStream()
        var spkAccumulator = SpkAccumulator()

        var inSpeech = false
        var onsetFrames = 0
        var lastVoiceMs = 0L
        var activeSpeechMs = 0L
        var continuousActiveMs = 0L
        var lastContinuousPitchCheckMs = 0L
        var wakeSessionUntilMs = 0L
        var lastRouteCheckMs = System.currentTimeMillis()
        var utteranceStartBandFloor = 65.0
        var peakRms = 0.0
        var peakSpeechBandRms = 0.0
        var ambientRmsFloor = 140.0
        var bandFloorRms = 65.0
        var consecutiveZeroFrames = 0
        var exitedDueToZeroMute = false

        try {
            recognizer.reset()
            SherpaOnnxAudioEngine.resetVad()
            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return false
            }

            captureActive = true
            val lockLabel = when {
                VoiceprintManager.isWakeWordOnly(appContext) -> "'Jarvis' Wake-Word + ${micSession.deviceLabel}"
                VoiceprintManager.isLockActive(appContext) -> "Sirf Aapki Awaaz • ${micSession.deviceLabel}"
                else -> "Neural Clean • ${micSession.deviceLabel}"
            }
            notifyState(State.LISTENING, "Sun raha hoon — $lockLabel")

            while (desiredListening && captureActive && !pausedForExecution && !released) {
                val mode = try {
                    audioManager.mode
                } catch (_: Exception) {
                    AudioManager.MODE_NORMAL
                }
                val isInCallNow = mode == AudioManager.MODE_IN_CALL ||
                    (!micSession.scoActivated && mode == AudioManager.MODE_IN_COMMUNICATION)
                if (isInCallNow && !com.jarvis.assistant.JarvisAccessibilityService.isServiceRunning) {
                    break
                }

                val readBytes = audioRecord.read(chunk, 0, chunk.size)
                if (readBytes < 0) break
                if (readBytes == 0) continue

                if (SpeakerHelper.isAnySpeaking() || dispatchInFlight) {
                    if (inSpeech) {
                        inSpeech = false
                        onsetFrames = 0
                        activeSpeechMs = 0L
                        continuousActiveMs = 0L
                        utterancePcm.reset()
                        spkAccumulator = SpkAccumulator()
                        recognizer.reset()
                        SherpaOnnxAudioEngine.resetVad()
                    }
                    preRoll.clear()
                    continue
                }

                val now = System.currentTimeMillis()
                // Periodically re-check if wired/BT earbuds were connected/disconnected or media toggled while idle
                if (!inSpeech && (now - lastRouteCheckMs) >= 2000L) {
                    lastRouteCheckMs = now
                    val mediaNow = try { audioManager.isMusicActive } catch (_: Exception) { false }
                    val externalNow = HeadsetMicRouter.hasConnectedHeadsetInput(appContext, audioManager)
                    val earbudMode = VoiceprintManager.getEarbudMicMode(appContext)
                    val shouldSwitchToHeadset = micSession.routeKind == HeadsetMicRouter.RouteKind.BUILT_IN_MIC &&
                        externalNow &&
                        earbudMode != VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY &&
                        (!mediaNow || earbudMode == VoiceprintManager.EarbudMicMode.ALWAYS_BT_SCO)
                    val shouldDropScoForStereo = micSession.scoActivated &&
                        mediaNow &&
                        earbudMode == VoiceprintManager.EarbudMicMode.SMART_AUTO
                    val shouldStopExternal = micSession.routeKind != HeadsetMicRouter.RouteKind.BUILT_IN_MIC && !externalNow
                    if (shouldSwitchToHeadset || shouldDropScoForStereo || shouldStopExternal) {
                        JarvisLogStore.log("MIC_ROUTE", "Audio hardware/media state changed (ext=$externalNow media=$mediaNow); switching route.")
                        break
                    }
                }

                val rms = VoiceprintManager.computePcmRms(chunk, readBytes)
                val speechRms = computeSpeechBandRms(chunk, readBytes)
                val sileroSpeech = SherpaOnnxAudioEngine.isVadSpeechChunk(chunk, readBytes)

                if (rms < 0.5) {
                    consecutiveZeroFrames++
                    val maxZeros = when {
                        micSession.scoActivated -> 40
                        isInCallNow -> 45
                        else -> 120
                    }
                    if (consecutiveZeroFrames >= maxZeros) {
                        if (!isInCallNow) {
                            JarvisLogStore.log("VOICE_ENGINE_WARN", "Mic stream muted (digital zero on ${micSession.routeKind}); restarting AudioRecord.")
                        }
                        exitedDueToZeroMute = true
                        break
                    }
                } else {
                    consecutiveZeroFrames = 0
                }

                if (!inSpeech) {
                    // Adapt uncapped ambient & voice-band floors dynamically so fan/room hiss never locks VAD
                    ambientRmsFloor = if (rms < ambientRmsFloor * 1.40) {
                        (ambientRmsFloor * 0.86 + rms * 0.14).coerceIn(55.0, 1800.0)
                    } else {
                        (ambientRmsFloor * 0.990 + minOf(rms, ambientRmsFloor * 2.5) * 0.010).coerceIn(55.0, 1800.0)
                    }
                    bandFloorRms = if (speechRms < bandFloorRms * 1.40) {
                        (bandFloorRms * 0.86 + speechRms * 0.14).coerceIn(28.0, 800.0)
                    } else {
                        (bandFloorRms * 0.990 + minOf(speechRms, bandFloorRms * 2.5) * 0.010).coerceIn(28.0, 800.0)
                    }

                    val onsetBandThreshold = maxOf(95.0, bandFloorRms * 2.15)
                    val onsetRmsThreshold = maxOf(165.0, ambientRmsFloor * 1.75)
                    val onsetTriggered = if (sileroSpeech != null) {
                        (sileroSpeech && speechRms >= maxOf(62.0, bandFloorRms * 1.45)) ||
                            (speechRms >= onsetBandThreshold && rms >= onsetRmsThreshold)
                    } else {
                        speechRms >= onsetBandThreshold && rms >= onsetRmsThreshold
                    }

                    preRoll.addLast(chunk.copyOf(readBytes))
                    while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()

                    if (onsetTriggered) {
                        onsetFrames++
                        if (rms > peakRms) peakRms = rms
                        if (speechRms > peakSpeechBandRms) peakSpeechBandRms = speechRms
                        if (onsetFrames >= ONSET_FRAMES_REQUIRED) {
                            inSpeech = true
                            lastVoiceMs = now
                            activeSpeechMs = (onsetFrames * 32L)
                            continuousActiveMs = activeSpeechMs
                            lastContinuousPitchCheckMs = 0L
                            utteranceStartBandFloor = bandFloorRms
                            utterancePcm.reset()
                            spkAccumulator = SpkAccumulator()
                            recognizer.reset()
                            for (pf in preRoll) {
                                utterancePcm.write(pf)
                                feedRecognizerChunk(recognizer, pf, pf.size, spkAccumulator)
                            }
                            preRoll.clear()
                        }
                    } else {
                        onsetFrames = 0
                        peakRms = 0.0
                        peakSpeechBandRms = 0.0
                    }
                    continue
                }

                // Inside active speech utterance
                utterancePcm.write(chunk, 0, readBytes)
                val voskFinal = feedRecognizerChunk(recognizer, chunk, readBytes, spkAccumulator)
                if (rms > peakRms) peakRms = rms
                if (speechRms > peakSpeechBandRms) peakSpeechBandRms = speechRms

                // Hybrid Silero VAD + peak-proportional offset hysteresis ensures speech returns cleanly to silence in 320ms
                val offsetBandThreshold = maxOf(78.0, utteranceStartBandFloor * 1.45, peakSpeechBandRms * 0.24)
                val stillActiveVoice = if (sileroSpeech != null) {
                    (sileroSpeech && speechRms >= maxOf(55.0, bandFloorRms * 1.25)) ||
                        speechRms >= offsetBandThreshold
                } else {
                    speechRms >= offsetBandThreshold
                }
                if (stillActiveVoice) {
                    lastVoiceMs = now
                    val chunkMs = (readBytes / BYTES_PER_MS).toLong()
                    activeSpeechMs += chunkMs
                    continuousActiveMs += chunkMs
                } else {
                    continuousActiveMs = 0L
                }

                // Self-healing bailout: if steady ambient noise keeps offset pinned for >1.4s without vocal pitch,
                // exit immediately and lift noise floors instead of locking until MAX_UTTERANCE_MS (5.5s).
                var stuckNoiseBailout = false
                if (continuousActiveMs >= 1400L && (now - lastContinuousPitchCheckMs) >= 480L) {
                    lastContinuousPitchCheckMs = now
                    val curBytes = utterancePcm.toByteArray()
                    val tailBytes = if (curBytes.size > 19200) {
                        curBytes.copyOfRange(curBytes.size - 19200, curBytes.size)
                    } else {
                        curBytes
                    }
                    if (!VoiceprintManager.hasHumanSpeechActivity(tailBytes) || sileroSpeech == false) {
                        stuckNoiseBailout = true
                        ambientRmsFloor = maxOf(ambientRmsFloor, rms * 0.95).coerceIn(55.0, 1800.0)
                        bandFloorRms = maxOf(bandFloorRms, speechRms * 0.95).coerceIn(28.0, 800.0)
                    }
                }

                val isMediaNow = try {
                    audioManager.isMusicActive
                } catch (_: Exception) {
                    false
                }
                val maxCapMs = if (isMediaNow) MAX_UTTERANCE_MEDIA_MS else MAX_UTTERANCE_MS
                val totalMs = (utterancePcm.size() / BYTES_PER_MS).toLong()
                val silenceMs = now - lastVoiceMs
                val endDetected = stuckNoiseBailout ||
                    (totalMs >= (MIN_UTTERANCE_MS + 110L) && silenceMs >= END_SILENCE_MS) ||
                    (voskFinal && totalMs >= 500L && silenceMs >= 200L) ||
                    totalMs >= maxCapMs

                if (endDetected) {
                    val rawAllPcm = utterancePcm.toByteArray()
                    val rawPcm = VoiceprintManager.trimSilenceEdgesPcm(rawAllPcm)
                    spkAccumulator.consume(recognizer.finalResult)
                    recognizer.reset()
                    SherpaOnnxAudioEngine.resetVad()
                    var (voskText, spkVec, spkFrames) = spkAccumulator.build()
                    spkAccumulator = SpkAccumulator()
                    utterancePcm.reset()
                    inSpeech = false
                    onsetFrames = 0
                    continuousActiveMs = 0L
                    val capturedActiveMs = activeSpeechMs
                    activeSpeechMs = 0L

                    val capturedMs = (rawPcm.size / BYTES_PER_MS).toLong()
                    val isMediaPlaying = try {
                        audioManager.isMusicActive
                    } catch (_: Exception) {
                        false
                    }

                    val clipPeakRms = peakRms
                    val clipPeakBandRms = peakSpeechBandRms
                    peakRms = 0.0
                    peakSpeechBandRms = 0.0
                    val minBandRequired = if (SherpaOnnxAudioEngine.hasSileroVad()) 68.0 else 105.0
                    val minRmsRequired = if (SherpaOnnxAudioEngine.hasSileroVad()) 110.0 else 180.0
                    val hadMeaningfulSignal = capturedMs >= MIN_UTTERANCE_MS &&
                        capturedActiveMs >= 135L &&
                        clipPeakBandRms >= minBandRequired &&
                        clipPeakRms >= minRmsRequired
                    if (!hadMeaningfulSignal) continue

                    // 1. Apply GTCRN deep neural speech enhancement to strip street traffic, horns, wind & noise
                    val denoisedPcm = SherpaOnnxAudioEngine.denoisePcm16(rawPcm)
                    val denoisedRms = VoiceprintManager.computePcmRms(denoisedPcm)
                    val gtcrnDroppedToSilence = SherpaOnnxAudioEngine.hasDenoiser() && denoisedRms < 32.0
                    val evalPcm = if (SherpaOnnxAudioEngine.hasDenoiser() && denoisedRms >= 32.0) denoisedPcm else rawPcm

                    // 2. Pre-dispatch human-voice periodicity check (never bypassed by Vosk noise hallucinations)
                    if (!forceForwardForChallenge && (gtcrnDroppedToSilence || !VoiceprintManager.hasHumanSpeechActivity(evalPcm))) {
                        JarvisLogStore.log(
                            "VOICE_LOCK",
                            "Ignored non-speech ambient buffer dur=${capturedMs}ms peak=${clipPeakRms.toInt()} cleanRms=${denoisedRms.toInt()} vosk='$voskText'"
                        )
                        continue
                    }

                    // 3. Offline Zipformer Wake-Word check ("Jarvis" / "Hey Jarvis") + 12s Follow-Up window
                    val wakeTag = SherpaOnnxAudioEngine.detectWakeWordPcm16(evalPcm)
                        ?: if (voskText.contains("jarvis", ignoreCase = true)) "@VOSK_JARVIS" else null
                    val nowWakeMs = System.currentTimeMillis()
                    if (wakeTag != null) {
                        wakeSessionUntilMs = nowWakeMs + 12_000L
                    }
                    val wakeAllowed = !VoiceprintManager.isWakeWordOnly(appContext) ||
                        forceForwardForChallenge ||
                        wakeTag != null ||
                        nowWakeMs <= wakeSessionUntilMs
                    if (!wakeAllowed) {
                        JarvisLogStore.log(
                            "WAKE_GUARD",
                            "Ignored outside speech without 'Jarvis' wake-word dur=${capturedMs}ms route=${micSession.routeKind} vosk='$voskText'"
                        )
                        continue
                    }

                    // Only re-run slow CPU Vosk pass if both Neural and Acoustic profiles are absent
                    if (!VoiceprintManager.hasAcousticProfile(appContext) &&
                        !VoiceprintManager.hasNeuralProfile(appContext) &&
                        (spkVec == null || spkFrames < 50) && capturedActiveMs >= 480L
                    ) {
                        val (denseText, denseVec, denseFrames) = extractDenseSpkFallback(recognizer, evalPcm, bandFloorRms)
                        if (denseVec != null && denseVec.isNotEmpty() && denseFrames > spkFrames) {
                            spkVec = denseVec
                            spkFrames = denseFrames
                            if (voskText.isBlank()) voskText = denseText
                        }
                    }

                    // 4. Deep Neural 3D-Speaker CAM++ + Acoustic verification on GTCRN-cleaned audio
                    val neuralVec = if (VoiceprintManager.isLockActive(appContext)) {
                        SherpaOnnxAudioEngine.extractSpeakerEmbeddingPcm16(evalPcm)
                    } else null
                    val verification = VoiceprintManager.verifySpeaker(
                        context = appContext,
                        spkVector = spkVec,
                        spkFrames = spkFrames,
                        pcmBytes = evalPcm,
                        isMediaPlaying = isMediaPlaying,
                        neuralVector = neuralVec
                    )

                    val nowDispatchMs = System.currentTimeMillis()
                    val shouldForward = when {
                        forceForwardForChallenge -> true
                        verification.tier == VoiceprintManager.MatchTier.TRUSTED -> true
                        verification.tier == VoiceprintManager.MatchTier.DOUBT -> {
                            !isMediaPlaying || capturedMs >= 550L
                        }
                        else -> {
                            !isMediaPlaying &&
                                capturedMs >= 700L &&
                                (nowDispatchMs - lastRejectForwardMs) >= 8000L &&
                                verification.spkFrames >= 12
                        }
                    }

                    if (!shouldForward) {
                        JarvisLogStore.log(
                            "VOICE_LOCK",
                            "Ignored (${verification.reason}) dur=${capturedMs}ms frames=${verification.spkFrames} pitch=${verification.detectedPitchHz?.toInt() ?: -1}Hz vosk='$voskText'"
                        )
                        continue
                    }

                    if (verification.tier == VoiceprintManager.MatchTier.REJECTED && !forceForwardForChallenge) {
                        lastRejectForwardMs = nowDispatchMs
                    }

                    val sttPcm = VoiceprintManager.normalizeSoftSpeechPcm(evalPcm)
                    val wavBytes = VoiceprintManager.pcm16ToWav(sttPcm, SAMPLE_RATE)
                    JarvisLogStore.log(
                        "VOICE_CAPTURE",
                        "Forward tier=${verification.tier} (${verification.reason}) sim=${"%.2f".format(verification.similarity)} dur=${capturedMs}ms wav=${wavBytes.size / 1024}KB route=${micSession.routeKind} gtcrn=${SherpaOnnxAudioEngine.hasDenoiser()} wake=${wakeTag ?: "direct"} media=$isMediaPlaying inCall=$isInCallNow vosk='$voskText'"
                    )

                    // Gate duplicate dispatches while AudioRecord stays warm in memory (0ms reopen latency!)
                    dispatchInFlight = true
                    val captured = CapturedUtterance(
                        wavBytes = wavBytes,
                        voskHint = voskText,
                        verification = verification,
                        durationMs = capturedMs,
                        isMediaPlaying = isMediaPlaying,
                        rawPcm = evalPcm,
                        isInActiveCall = isInCallNow
                    )
                    onUtteranceReady(captured)
                }
            }
        } catch (e: Exception) {
            JarvisLogStore.log("VOICE_ENGINE_WARN", "Passive capture interrupted: ${e.message}")
        } finally {
            captureActive = false
            if (exitedDueToZeroMute && micSession.scoActivated) {
                HeadsetMicRouter.reportScoFailureCooldown()
            }
            try { aec?.release() } catch (_: Exception) {}
            HeadsetMicRouter.closeSession(audioManager, micSession)
        }
        return exitedDueToZeroMute
    }

    private fun cleanupNativeResources() {
        try { voskRecognizer?.close() } catch (_: Exception) {}
        voskRecognizer = null
        try { voskSpkModel?.close() } catch (_: Exception) {}
        voskSpkModel = null
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
    }

    private fun notifyState(state: State, message: String) {
        currentState = state
        mainHandler.post {
            if (!released) {
                onStatusUpdate(state, message)
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
